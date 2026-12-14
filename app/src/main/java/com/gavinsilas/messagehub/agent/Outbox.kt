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

    // Store only the exact selection approved in the dialog. Once committed, only verified receipts release files.
    @Synchronized fun submit(body: String, attachments: Map<Long, String>): Long {
        val task = File(root,"${System.currentTimeMillis()}-${sha(body.toByteArray())}")
        val metadata = JSONObject()
        val samples = JSONObject(body).getJSONArray("samples")
        val bodyBytes = body.toByteArray().size
        val limit = agent.policy.optInt("totalMiB",512)*MIB
        var used = stats().getLong("bytes") + agent.db.events().sumOf { it.previewBytes } + bodyBytes
        if (used >= limit || root.usableSpace < bodyBytes+16*MIB) throw IOException("capacity")
        task.mkdirs()
        try {
            for (i in 0 until samples.length()) {
                val sample = samples.getJSONObject(i)
                if (sample.getString("kind") != "MMS 收件箱") continue
                val fields = sample.getJSONObject("fields")
                for (key in fields.keys().asSequence().filter { it.startsWith("picture") }) {
                    val part = fields.getString(key).substringBefore(" · ").toLong()
                    val original = attachments[part] ?: continue
                    val uri = ImagePart(part,"",0).uri
                    val file = File(task,part.toString())
                    val proof = agent.context.contentResolver.openInputStream(uri)?.use { input ->
                        file.outputStream().use { output ->
                            val hash = java.security.MessageDigest.getInstance("SHA-256")
                            val buf = ByteArray(65536)
                            var size = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                size += n
                                if (size > 32*MIB) throw IOException("large")
                                if (used+size > limit || root.usableSpace < 16*MIB) throw IOException("capacity")
                                hash.update(buf,0,n)
                                output.write(buf,0,n)
                            }
                            output.fd.sync()
                            if (size == 0L) throw IOException("empty")
                            FileProof(size,hash.digest().joinToString("") { "%02x".format(it) })
                        }
                    } ?: throw IOException("empty")
                    used += proof.size
                    metadata.put(part.toString(),JSONObject().put("index",i).put("source",original)
                        .put("size",proof.size).put("sha256",proof.sha256))
                }
            }
            save(File(task,"body"),body)
            save(File(task,"job"),JSONObject().put("parts",metadata).toString())
        } catch (e: Exception) {
            task.deleteRecursively()
            throw IOException(e.message ?: "empty",e)
        }
        return attempt(task)
    }

    private fun attempt(dir: File): Long {
        if (!agent.enabled || !agent.paired) return 0L
        if (agent.policy.optBoolean("wifi") && !agent.wifi()) {
            prefs.edit { putString("error","等待 Wi-Fi") }
            return 0L
        }
        return try {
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
                val proof = FileProof(info.getLong("size"),info.getString("sha256"))
                val source = info.getString("source")
                val copy = File(dir,part)
                val response = agent.post("file/$event/$part/$source",file=copy,checksum=proof.sha256)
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
            val reason = when (e.message) {
                "HTTP 409", "receipt" -> "附件回执冲突"
                "HTTP 507" -> "服务器空间不足"
                "HTTP 413" -> "上传超限"
                else -> "待传 · 请检查连接与设备状态"
            }
            prefs.edit { putString("error",reason) }
            0L
        }
    }

    @Synchronized fun retry() {
        root.listFiles().orEmpty().filter { !File(it,"job").exists() &&
            System.currentTimeMillis()-it.lastModified() > 86400000L }.forEach { it.deleteRecursively() }
        for (dir in jobs().sortedBy { it.name }) if (attempt(dir) == 0L) break
    }
}
