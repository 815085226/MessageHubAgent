package com.gavinsilas.messagehub.agent

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.json.JSONObject

internal fun noticePart(media: String) = when (media) {
    "attachment" -> "1"
    "preview" -> "2"
    else -> null
}

internal fun mediaAllowed(epoch: Long, consent: Long, timestamp: Long) =
    epoch > 0 && consent > 0 && timestamp >= maxOf(epoch, consent)

internal fun isImageHint(body: String) = body.trim().lowercase() in setOf(
    "photo","picture","image","sent a photo","sent an image",
    "foto","gambar","mengirim foto","mengirim gambar","图片","照片","相片")

internal fun noticeFilter(sender: String?, time: Long, epoch: Long, now: Long,
                          body: String, image: Boolean): String? = when {
    sender.isNullOrBlank() -> "senderMissing"
    epoch <= 0 || time !in epoch..now -> "outside"
    body.isBlank() && !image -> "empty"
    else -> null
}

// A notification-level preview has no message id. Keep it off ambiguous histories.
internal fun previewIndex(parts: List<Triple<Long,String?,String>>): Int {
    if (parts.size==1) return 0
    if (parts.size!=2 || parts[0].first!=parts[1].first || parts[0].second!=parts[1].second) return -1
    return parts.indices.singleOrNull { isImageHint(parts[it].third) } ?: -1
}

internal fun markExpired(item: JSONObject) {
    item.remove("mime")
    item.put("media","expired")
}

// Only installation-local counters are reported, never URIs, exception text or keys.
class ImageStats(private val agent: Agent) {
    private val prefs = agent.prefs
    val consent get() = prefs.getLong("noticeImagesFrom",0)
    fun authorize() {
        if (consent == 0L) prefs.edit { putLong("noticeImagesFrom", System.currentTimeMillis()) }
    }

    @Synchronized private fun update(change: JSONObject.() -> Unit): JSONObject {
        val counts = JSONObject(prefs.getString("imageStats","{}")!!)
        if (!counts.has("since")) counts.put("since",System.currentTimeMillis())
        counts.change()
        prefs.edit { putString("imageStats",counts.toString()) }
        return counts
    }

    fun add(key: String, amount: Int = 1) {
        update {
            put(key,optLong(key)+amount)
            if (key=="callbacks") put("last",System.currentTimeMillis())
        }
    }
    fun scan(rows: Int, parts: Int, data: JSONObject) {
        update { put("rows",rows); put("parts",parts); put("storageScan",data) }
    }

    private fun JSONObject.timing(): JSONObject = optJSONObject("timeFilter")
        ?: JSONObject().put("since",System.currentTimeMillis()).also { put("timeFilter",it) }

    fun timeRejected(time: Long, epoch: Long, now: Long) {
        val key = timeReason(time,epoch,now) ?: return
        update { timing().apply { put(key,optLong(key)+1) } }
    }
    internal fun record(trace: NoticeTrace, at: Long) {
        update {
            val structure = optJSONObject("structure") ?: emptyStructure(at)
            trace.record(structure,at)
            put("structure",structure)
        }
    }
    fun snapshot() = update {
        if (!has("structure")) put("structure",emptyStructure(System.currentTimeMillis()))
        timing()
    }.apply {
        put("enabled",consent > 0)
        val info=agent.context.storageInfo().put("timing",remove("timeFilter"))
        put("storage",info.put("scan",remove("storageScan")))
    }
    @Synchronized fun reset() { prefs.edit { remove("imageStats") } }
}

// A notification grant may expire before the next sync. Keep only verified image bytes
// in private, non-backed-up storage until acknowledgement or the retention limit.
class NoticeCache(private val agent: Agent) {
    private val root = File(agent.context.noBackupFilesDir,"notice-images").apply { mkdirs() }
    private val stats = agent.images
    fun bytes() = root.listFiles().orEmpty().sumOf { it.length() }
    fun file(epoch: Long, key: String, part: String) = File(root,"$epoch-$key-$part")

    @Synchronized fun prune(clear: Boolean = false) {
        val oldest = System.currentTimeMillis()-agent.policy.optInt("days",3)*86400000L
        val all = root.listFiles().orEmpty().sortedBy { it.lastModified() }
        var total = all.sumOf { it.length() }
        val limit = agent.policy.optInt("previewMiB",50)*MIB
        for (f in all) {
            val size = f.length()
            if ((clear || f.lastModified()<oldest || total>limit || f.name.endsWith(".tmp")) && f.delete()) {
                total -= size
                if (!clear) stats.add("expired")
            }
        }
    }

    private fun save(target: File, input: InputStream): String {
        if (target.isFile) return verifiedType(target)
        val capacity = agent.policy.optInt("totalMiB",512)*MIB -
            agent.queue.stats().optLong("bytes") - agent.db.previewBytes()
        val space = minOf(32*MIB, root.usableSpace - 16*MIB,
            minOf(capacity,agent.policy.optInt("previewMiB",50)*MIB)-bytes())
        val tmp = File(root,target.name+".tmp")
        try {
            tmp.outputStream().use { copyAndHash(input,it,space) }
            val mime = verifiedType(tmp)
            if (!tmp.renameTo(target)) throw IOException("storage")
            return mime
        } finally { tmp.delete() }
    }

    private fun verifiedType(file: File): String {
        val info = BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeFile(file.path,info)
        val mime = info.outMimeType ?: throw IOException("format")
        if (!mime.matches(Regex("image/[a-z0-9.+_-]{1,64}")) || info.outWidth<=0 || info.outHeight<=0)
            throw IOException("format")
        return mime
    }

    @Synchronized fun capture(epoch: Long, item: JSONObject, uri: Uri?, preview: (() -> ByteArray?)?) {
        val time = item.getLong("time")
        if (!mediaAllowed(epoch,stats.consent,time) || epoch!=agent.rich.start) return
        prune()
        val key = item.getString("key")
        var issue = "unreadable"
        if (uri!=null) {
            stats.add("uris")
            try {
                if (uri.scheme!="content") throw IOException("scheme")
                val stream = agent.context.contentResolver.openInputStream(uri) ?: throw IOException("empty")
                val mime = stream.use { save(file(epoch,key,"1"),it) }
                item.put("media","attachment").put("mime",mime)
                stats.add("readable")
                return
            } catch (e: Exception) {
                if (e.message=="large") issue="limited"
                stats.add(if (issue=="limited") "limited" else "denied")
            }
        }
        if (preview!=null) {
            try {
                val jpeg = preview() ?: throw IOException("preview")
                jpeg.inputStream().use { save(file(epoch,key,"2"),it) }
                item.put("media","preview").put("mime","image/jpeg")
                stats.add("previews")
                return
            } catch (e: Exception) {
                if (e.message=="large") { issue="limited"; stats.add("limited") }
            }
        }
        item.put("media",issue)
    }
}
