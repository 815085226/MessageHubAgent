package com.gavinsilas.messagehub.agent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.content.edit
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

private const val PART_LOOKBACK = 24 * 60 * 60 * 1000L
private const val MAX_IMAGE = 32 * MIB
private val lineMarker = Regex("""Line check [A-F0-9]{10}\.""")

fun noticeEntry(key: String, time: Long, sender: String?, body: String, start: Long, through: Long): JSONObject? {
    if (start <= 0 || time !in start..through || sender.isNullOrBlank() || body.isBlank()) return null
    val identity = JSONArray(listOf(key,time,sender,body)).toString()
    return JSONObject().put("kind","notice").put("key",sha(identity.toByteArray()))
        .put("time",time).put("sender",sender.take(500)).put("body",body.take(65536))
}

fun markerEntry(s: Sample, sims: List<Sim>): JSONObject? {
    if (s.kind != "SMS 广播" || !lineMarker.matches(s.body) || s.title.isBlank()) return null
    val sub = s.sub ?: return null
    val slot = s.fields["slotIndex"]?.toIntOrNull() ?: return null
    if (slot !in 0..31 || sub !in 0 until Int.MAX_VALUE ||
        sims.singleOrNull { it.id == sub }?.slot != slot || sims.count { it.slot == slot } != 1) return null
    val key = sha(JSONArray(listOf(s.title,s.body,sub,slot,s.fields["smsTimestamp"])).toString().toByteArray())
    return JSONObject().put("kind","marker").put("key",key).put("sender",s.title).put("body",s.body)
        .put("time",s.time).put("sub",sub).put("slot",slot)
}

internal fun ImagePart.validMmsImage() = id > 0 && mime.lowercase().matches(Regex("""image/[a-z0-9.+_-]{1,64}"""))

fun mmsEntry(s: Sample, sims: List<Sim>, start: Long, through: Long): JSONObject? {
    if (s.kind != "MMS 收件箱" || start <= 0 || s.time !in start..through) return null
    val id = s.fields["id"]?.toLongOrNull()?.takeIf { it>0 } ?: return null
    val parts = s.parts.filter { it.validMmsImage() }
    if (s.body.isBlank() && parts.isEmpty()) return null
    val row = JSONObject().put("kind","mms").put("key",id.toString()).put("time",s.time)
        .put("sender",s.title.take(500)).put("body",s.body.take(65536))
        .put("parts", JSONArray(parts.map { p -> JSONObject().put("part",p.id)
            .put("mime",p.mime.lowercase()).put("order",p.order) }))
    s.fields["recipientAddress"]?.let { row.put("recipient",it) }
    if (s.fields["recipientStatus"]?.startsWith("多地址")==true) row.put("multiple",true)
    s.sub?.takeIf { it in 0 until Int.MAX_VALUE }?.let { sub ->
        row.put("sub",sub)
        val slot = sims.singleOrNull { it.id==sub }?.slot
        if (slot != null && slot in 0..31 && sims.count { it.slot==slot }==1) row.put("slot",slot)
    }
    return row
}

// Older servers reject unrecognised fields before ingestion. Preserve keys and media.
internal fun postObservations(items: JSONArray, post: (String) -> JSONObject): JSONObject {
    val payload = JSONObject().put("items",items)
    return try {
        post(payload.toString())
    } catch (e: SyncHttpError) {
        if (e.code != 422) throw e
        var stripped = false
        for (i in 0 until items.length()) {
            if (items.getJSONObject(i).remove("mmsProbe") != null) stripped = true
            if (items.getJSONObject(i).optJSONObject("simProbe")?.remove("structure") != null) stripped = true
        }
        if (stripped) {
            try {
                return post(payload.toString())
            } catch (old: SyncHttpError) {
                if (old.code != 422) throw old
            }
        }
        var changed = false
        for (i in 0 until items.length()) {
            if (items.getJSONObject(i).remove("simProbe") != null) changed = true
        }
        if (!changed) throw e
        post(payload.toString())
    }
}

fun acceptedEvents(items: JSONArray, result: JSONObject): List<String> {
    val keys=result.getJSONArray("accepted")
    val events=result.getJSONArray("events")
    require(result.optBoolean("ok") && items.length()==events.length() && keys.length()==items.length())
    return List(items.length()) { i ->
        require(keys.getString(i)==items.getJSONObject(i).getString("key"))
        events.getString(i).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
    }
}

// Notification text and line checks are ephemeral. Keep only their minimal payload until acknowledged.
// MMS attachments stay in the system provider; stream them in place and never cache a second image.
class RichSync(private val agent: Agent) : SQLiteOpenHelper(agent.context,"observations.db",null,1) {
    private val prefs = agent.prefs
    val confirmed get() = prefs.getBoolean("richScope",false)
    val mode get() = if (!confirmed) "confirm" else agent.sms.mode
    val start: Long get() {
        if (mode != "on") return 0L
        val owner = prefs.getString("richOwner", "").orEmpty()
        if (owner.isNotBlank() && owner != agent.config.optString("asset")) return 0L
        return prefs.getLong("richStart", 0)
    }
    val changes = MutableStateFlow(0)
    val status = MutableStateFlow(prefs.getString("autoError","").orEmpty())

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE pending (k TEXT PRIMARY KEY, epoch INTEGER, payload TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized fun boundary() {
        val owner = prefs.getString("richOwner", "").orEmpty()
        val asset = agent.config.optString("asset")
        val state = scopeState(agent.enabled, prefs.getBoolean("revoked", false),
            confirmed && agent.sms.scopeConfirmed, agent.context.allowed(android.Manifest.permission.READ_SMS),
            owner, asset)
        val before = prefs.getLong("richStart", 0)
        val previous = prefs.getString("richState", null)
        val active = state == "active" || state == "changed"
        val keep = keepEpoch(state, owner)
        val now = System.currentTimeMillis()
        val after = nextEpoch(state, owner, before, now)
        val next = if (active) "active" else state
        if (before == after && next == previous && (!active || asset == owner)) return
        val reason = when {
            state != "active" -> state
            before > 0 && previous == null -> "upgrade"
            before > 0 -> "restored"
            !prefs.contains("richHistory") -> "initial"
            else -> "resume"
        }
        val change = JSONObject().put("at", now).put("reason", reason)
            .put("before", before).put("after", after)
        prefs.edit {
            putString("richState", next)
            if (before > 0 || after > 0)
                putString("richHistory", appendRecent(prefs.getString("richHistory", null), change, 8))
            if (!keep) {
                remove("richOwner"); remove("richStart"); remove("mmsThrough"); remove("mmsSeen")
                remove("autoError"); remove("lastRichSync"); remove("pendingImages")
                remove("noticeRecent"); remove("noticeRecheck"); remove("noticeFollowUp")
            }
            if (active) {
                putString("richOwner", asset)
                putLong("richStart", after)
            }
        }
        if (!keep && before > 0) {
            writableDatabase.delete("pending",null,null)
            agent.noticeCache.prune(clear=true)
            agent.images.reset()
            status.value=""
        }
    }

    @Synchronized internal fun record(epoch: Long, at: Long, trace: NoticeTrace, added: Int, recheck: Boolean) {
        if (epoch <= 0 || epoch != start) return
        if (!recheck) agent.images.record(trace, at)
        val row = trace.event(at, added, recheck)
        prefs.edit { putString("noticeRecent", appendRecent(prefs.getString("noticeRecent", null), row, 24)) }
    }

    @Synchronized internal fun rechecked(epoch: Long, at: Long, found: Int, delayed: Boolean = false) {
        if (epoch <= 0 || epoch != start) return
        val scan = JSONObject().put("at", at).put("found", found)
        prefs.edit { putString(if (delayed) "noticeFollowUp" else "noticeRecheck", scan.toString()) }
    }

    @Synchronized internal fun capture(): JSONObject = JSONObject()
        .put("start", start)
        .put("history", JSONArray(prefs.getString("richHistory", "[]")))
        .put("recent", JSONArray(prefs.getString("noticeRecent", "[]")))
        .put("recheck", prefs.getString("noticeRecheck", null)?.let { JSONObject(it) })
        .put("followUp", prefs.getString("noticeFollowUp", null)?.let { JSONObject(it) })

    @Synchronized fun enqueue(epoch: Long, entries: List<JSONObject>): Int {
        if (epoch<=0 || epoch!=start) return 0
        var added=0
        for (item in entries) {
            if (item.getLong("time") < epoch) continue
            val values=ContentValues().apply {
                put("k",item.getString("key")+item.optString("media")); put("epoch",epoch); put("payload",item.toString())
            }
            val inserted = writableDatabase.insertWithOnConflict("pending",null,values,SQLiteDatabase.CONFLICT_IGNORE)!=-1L
            if (inserted) added++
            val now = System.currentTimeMillis()
            if (linkTest.matches(item.optString("body"),now)) {
                linkTest.event(now,if (inserted) "目标通知已入队" else "目标通知未新增 · 可能重复",
                    signal=if (inserted) DiagnosticCount.queued else DiagnosticCount.duplicate)
            }
        }
        if (added > 0) changes.value++
        agent.sms.wake()
        return added
    }

    fun count() = readableDatabase.rawQuery("SELECT count(*) FROM pending WHERE epoch=?",
        arrayOf(start.toString())).use { it.moveToFirst(); it.getInt(0) } + prefs.getInt("pendingImages",0)

    private fun send(epoch: Long, items: JSONArray): Pair<List<String>,JSONObject> {
        if (epoch!=start) throw IOException("paused")
        val result = postObservations(items) { payload ->
            if (epoch!=start) throw IOException("paused")
            agent.post("observations",payload)
        }
        val accepted = acceptedEvents(items,result)
        val now = System.currentTimeMillis()
        if (linkTest.result.value != null) for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (linkTest.matches(item.optString("body"),now)) {
                val source = if (item.optString("kind")=="mms") "系统 MMS" else "通知"
                linkTest.event(now,"$source · 服务器已确认目标正文",
                    signal=if (item.optString("kind")=="mms") DiagnosticCount.mmsAck else DiagnosticCount.noticeAck)
            }
        }
        return accepted to result
    }

    private fun flush(epoch: Long, failed: (Exception,String) -> Unit) {
        var after=0L
        while (epoch==start) {
            val batch=JSONArray()
            val keys=mutableListOf<String>()
            var bytes=0
            readableDatabase.rawQuery("SELECT rowid,k,payload FROM pending WHERE epoch=? AND rowid>? ORDER BY rowid LIMIT 25",
                arrayOf(epoch.toString(),after.toString())).use { c ->
                while(c.moveToNext()) {
                    val row=c.getString(2)
                    bytes += row.toByteArray().size
                    if (bytes>900000 && batch.length()>0) break
                    after=c.getLong(0)
                    keys.add(c.getString(1))
                    val item=JSONObject(row)
                    val part=noticePart(item.optString("media"))
                    if (part!=null && !agent.noticeCache.file(epoch,item.getString("key"),part).isFile) {
                        markExpired(item)
                    }
                    batch.put(item)
                }
            }
            if (batch.length()==0) return
            val (events,response)=send(epoch,batch)
            for ((i,event) in events.withIndex()) {
                if (epoch!=start) return
                val item=batch.getJSONObject(i)
                val part=noticePart(item.optString("media"))
                if (part!=null) {
                    val cached=agent.noticeCache.file(epoch,item.getString("key"),part)
                    try {
                        val proof=cached.inputStream().use { copyAndHash(it,maxBytes=MAX_IMAGE) }
                        if (epoch!=start) return
                        val known=response.optJSONObject("receipts")?.optJSONObject(event)?.optJSONObject(part)
                        val receipt=known ?: agent.post("file/$event/$part/unknown",proof=proof) { cached.inputStream() }
                        if (!validReceipt(receipt,event,part,proof)) throw IOException("receipt")
                        agent.images.add("delivered")
                        cached.delete()
                    } catch (e: Exception) {
                        agent.images.add("failed")
                        failed(e,"通知图片待重试")
                        if (e.transientSyncFailure()) return
                        continue
                    }
                }
                writableDatabase.delete("pending","k=? AND epoch=?",arrayOf(keys[i],epoch.toString()))
            }
        }
    }

    private fun uploadPart(epoch: Long, event: String, part: ImagePart) {
        fun source()=agent.context.contentResolver.openInputStream(part.uri) ?: throw IOException("unreadable")
        val proof=try {
            source().use { copyAndHash(it,maxBytes=MAX_IMAGE) }
        } catch (e: Exception) {
            agent.images.add("unreadable")
            throw e
        }
        agent.images.add("opened")
        if (epoch!=start) throw IOException("paused")
        try {
            val response=agent.post("file/$event/${part.id}/unknown",proof=proof) { source() }
            if (!validReceipt(response,event,part.id.toString(),proof)) throw IOException("receipt")
            agent.images.add("saved")
        } catch (e: Exception) {
            agent.images.add("uploadErrors")
            throw e
        }
    }

    fun upload(sims: List<Sim>): Boolean {
        val epoch=start
        if (epoch<=0) return false
        if (agent.policy.optBoolean("wifi") && !agent.wifi()) {
            status.value="等待 Wi-Fi"
            return false
        }
        val from=maxOf(epoch,prefs.getLong("mmsThrough",0)-PART_LOOKBACK)
        val through=System.currentTimeMillis()
        val seen=prefs.getStringSet("mmsSeen",emptySet()).orEmpty()
        val recent=mutableSetOf<String>()
        var error=""
        var waiting=0
        var retry=false
        fun failed(e: Exception, message: String) {
            retry = retry || e.transientSyncFailure()
            error = e.syncReason(message)
        }
        try { flush(epoch,::failed) } catch (e: Exception) { failed(e,"通知或核验待重试") }
        try {
            val raw=agent.context.readMms(since=from)
            val rows=raw.filter { it.time in from..through }
            val scan=agent.context.storageScan(from,through,raw,rows,sims)
            if (epoch!=start) return false
            agent.images.scan(rows.size,rows.sumOf { it.parts.size },scan)
            val protocols=agent.context.protocolRows(rows)
            for (s in rows.asReversed()) {
                if (retry) break
                if (epoch!=start) return false
                val item=mmsEntry(s,sims,epoch,through) ?: continue
                protocols[item.getLong("key") to s.time]?.let { item.put("mmsProbe",it) }
                val hash=sha(item.toString().toByteArray())
                if (hash !in seen) {
                    val now = System.currentTimeMillis()
                    if (linkTest.matches(s.body,now)) linkTest.event(now,"系统 MMS 命中 · 图片部件 ${s.parts.size} 个",
                        signal=DiagnosticCount.mms,mmsImage=s.parts.isNotEmpty())
                    try {
                        val (ids,receipt)=send(epoch,JSONArray().put(item))
                        val event=ids.single()
                        val saved=receipt.optJSONObject("saved")?.optJSONArray(event)
                        val done=(0 until (saved?.length() ?: 0)).map { saved!!.getString(it) }.toSet()
                        var incomplete=false
                        for (part in s.parts) {
                            if (!part.validMmsImage()) continue
                            if (part.id.toString() in done) continue
                            try { uploadPart(epoch,event,part) }
                            catch (e: Exception) {
                                waiting++
                                incomplete=true
                                failed(e,if(e.message=="large") "图片超过 32 MiB" else "图片未上传，请保留系统原件")
                                if (retry) break
                            }
                        }
                        if (incomplete) continue
                    } catch (e: Exception) {
                        failed(e,"彩信记录待重试")
                        continue
                    }
                }
                if (s.time>=through-PART_LOOKBACK || error.isNotEmpty()) recent.add(hash)
            }
            synchronized(this) {
                if (epoch!=start) return false
                prefs.edit {
                    if (error.isEmpty()) {
                        putLong("mmsThrough",through)
                        putLong("lastRichSync",through)
                    }
                    putStringSet("mmsSeen",if (error.isEmpty()) recent else seen + recent)
                    putInt("pendingImages",if (retry) maxOf(waiting,prefs.getInt("pendingImages",0)) else waiting)
                }
            }
        } catch (e: Exception) { failed(e,"系统彩信收件箱暂不可读") }
        synchronized(this) {
            if (epoch!=start) return false
            prefs.edit { putString("autoError",error) }
            status.value=error.ifBlank { "上次通知与彩信检查 · ${syncTime(through)}" }
        }
        return retry
    }
}
