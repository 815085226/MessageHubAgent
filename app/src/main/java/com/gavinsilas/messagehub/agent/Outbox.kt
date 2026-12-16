package com.gavinsilas.messagehub.agent

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import androidx.core.content.edit
import org.json.JSONObject

const val MIB = 1024L*1024

fun validReceipt(receipt: JSONObject, event: String, part: String, proof: FileProof) =
    receipt.optString("event") == event && receipt.optString("part") == part &&
    receipt.optLong("size") == proof.size && receipt.optString("sha256") == proof.sha256

class Outbox(private val agent: Agent) {
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val root = File(agent.context.noBackupFilesDir,"reviewed").apply { mkdirs() }
    private val prefs = agent.prefs
    private fun jobs() = root.listFiles().orEmpty().filter { it.isDirectory && File(it,"job").exists() }

    fun stats(): JSONObject {
        val pending = jobs()
        return JSONObject().put("pending",pending.size).put("bytes",root.walk().filter { it.isFile }.sumOf { it.length() })
            .put("oldest",pending.minOfOrNull { it.name.substringBefore('-').toLong() } ?: 0)
    }

    private fun save(file: File, value: String) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(value.toByteArray())
            atomic.finishWrite(output)
        } catch (e: IOException) {
            atomic.failWrite(output)
            throw e
        }
    }

    private fun source(part: String) = agent.context.contentResolver
        .openInputStream(ImagePart(part.toLong(),"",0).uri) ?: throw IOException("empty")

    private fun proof(info: JSONObject) = FileProof(info.getLong("size"),info.getString("sha256"))

    // Online requests stream the system file. On failure pin the reviewed bytes for an offline retry.
    private fun retain(dir: File) {
        val job = JSONObject(AtomicFile(File(dir,"job")).readFully().decodeToString())
        val parts = job.getJSONObject("parts")
        var free = agent.policy.optInt("totalMiB",512)*MIB - stats().getLong("bytes") -
            agent.db.previewBytes()
        for (part in parts.keys()) {
            val file = File(dir,part)
            if (file.exists()) continue
            val expected = proof(parts.getJSONObject(part))
            if (expected.size > free || root.usableSpace < expected.size + 16*MIB) throw IOException("capacity")
            val tmp = File(dir,"$part.tmp")
            try {
                val actual = source(part).use { input -> tmp.outputStream().use { output ->
                    copyAndHash(input,output,expected.size).also { output.fd.sync() }
                } }
                if (actual != expected || !tmp.renameTo(file)) throw IOException("changed")
                free -= expected.size
            } finally {
                tmp.delete()
            }
        }
    }

    // Drain only reports already approved before v0.4.0.
    private var transient = false

    private fun attempt(dir: File): Long {
        transient = false
        val result = send(dir)
        if (result == 0L && dir.exists()) {
            try {
                retain(dir)
            } catch (e: Exception) {
                prefs.edit { putString("error", if (e.message == "capacity") "空间不足 · 仅记录待传来源" else "附件不可读或已变更 · 未缓存") }
            }
        }
        changes.value++
        return result
    }

    private fun send(dir: File): Long {
        if (!agent.enabled || !agent.paired) return 0L
        if (agent.policy.optBoolean("wifi") && !agent.wifi()) {
            prefs.edit { putString("error","等待 Wi-Fi") }
            return 0L
        }
        return try {
            agent.flushRadio()
            val file = File(dir,"job")
            val job = JSONObject(AtomicFile(file).readFully().decodeToString())
            val receipt = job.optJSONObject("receipt") ?: agent.post("report",File(dir,"body").readText()).also {
                job.put("receipt",it)
                save(file,job.toString())
            }
            val parts = job.getJSONObject("parts")
            for (part in parts.keys().asSequence().toList()) {
                val info = parts.getJSONObject(part)
                val event = receipt.getJSONArray("events").getString(info.getInt("index"))
                val proof = proof(info)
                val original = info.getString("source")
                val copy = File(dir,part)
                if (!agent.enabled) return 0L
                if (!copy.exists() && source(part).use { copyAndHash(it,maxBytes=32*MIB) } != proof)
                    throw IOException("receipt")
                val response = agent.post("file/$event/$part/$original",proof=proof) {
                    if (copy.exists()) copy.inputStream() else source(part)
                }
                if (!validReceipt(response,event,part,proof)) throw IOException("receipt")
                parts.remove(part)
                save(file, job.toString())
                copy.delete()
            }
            val id = receipt.getLong("id")
            prefs.edit(commit=true) {
                putLong("synced",System.currentTimeMillis())
                putLong("lastReport",id)
                putString("error","")
            }
            dir.deleteRecursively()
            id
        } catch (e: Exception) {
            transient = e.transientSyncFailure()
            val reason = e.syncReason("待传 · 请检查连接与设备状态")
            prefs.edit { putString("error",reason) }
            0L
        }
    }

    @Synchronized fun retry(): Boolean {
        root.listFiles().orEmpty().filter { !File(it,"job").exists() &&
            System.currentTimeMillis()-it.lastModified() > 86400000L }.forEach { it.deleteRecursively() }
        for (dir in jobs().sortedBy { it.name }) if (attempt(dir) == 0L) return transient
        return false
    }
}
