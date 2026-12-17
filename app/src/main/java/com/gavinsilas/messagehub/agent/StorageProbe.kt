package com.gavinsilas.messagehub.agent

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject

internal fun timeReason(time: Long, epoch: Long, now: Long) = when {
    time <= 0 -> "noTime"
    time < epoch -> "before"
    time <= now -> null
    time - now <= 5000 -> "aheadSmall"
    else -> "aheadLarge"
}

internal fun Context.storageInfo(): JSONObject {
    val pkg = runCatching { Telephony.Sms.getDefaultSmsPackage(this) }.getOrNull()
    return JSONObject().put("systemBuild",Build.DISPLAY.take(96))
        .put("defaultApp",when (pkg) {
            null -> "unknown"
            "com.google.android.apps.messaging" -> "google"
            else -> "other"
        })
        .put("autoTime",runCatching { Settings.Global.getInt(contentResolver,Settings.Global.AUTO_TIME)==1 }.getOrNull())
        .put("powerSave",getSystemService(PowerManager::class.java)?.isPowerSaveMode)
}

// Compare IDs only on-device. The total query never requests any message body or address.
internal class MmsComparison {
    val inbox = mutableSetOf<Long>()
    var other = 0
    var noSub = 0
    var unread = 0
    var unseen = 0
    var noSentDate = 0
    var noThread = 0
    var noType = 0
    fun counts(scanned: Set<Long>): JSONObject = JSONObject()
        .put("inbox",inbox.size).put("other",other)
        .put("missing",(inbox-scanned).size).put("extra",(scanned-inbox).size)
        .put("noSub",noSub).put("unread",unread).put("unseen",unseen)
        .put("noSentDate",noSentDate).put("noThread",noThread).put("noType",noType)
}

private fun Context.providerCounts(from: Long, through: Long, ids: Set<Long>): JSONObject? {
    val totals = MmsComparison()
    val columns = arrayOf("_id","msg_box","sub_id","read","seen","date_sent","thread_id","m_type","ct_t")
    // Provider dates have second precision. Include only complete rows inside the same authorised window.
    val args = arrayOf(((from+999)/1000).toString(),(through/1000).toString())
    val cursor = contentResolver.query(Telephony.Mms.CONTENT_URI,columns,"date BETWEEN ? AND ?",args,null)
        ?: return null
    cursor.use { c ->
        while (c.moveToNext()) {
            if (c.getInt(1)!=Telephony.Mms.MESSAGE_BOX_INBOX) {
                totals.other++
                continue
            }
            totals.inbox.add(c.getLong(0))
            if (c.isNull(2) || c.getInt(2) !in 0 until Int.MAX_VALUE) totals.noSub++
            if (c.getInt(3)==0) totals.unread++
            if (c.getInt(4)==0) totals.unseen++
            if (c.getLong(5)<=0) totals.noSentDate++
            if (c.getLong(6)<=0) totals.noThread++
            if (c.getInt(7)<=0 || c.getString(8).isNullOrBlank()) totals.noType++
        }
    }
    return totals.counts(ids)
}

internal fun scanSummary(from: Long, through: Long, raw: List<Sample>, rows: List<Sample>): JSONObject {
    var empty=0
    var invalidPart=0
    var badId=0
    for (row in rows) {
        val valid = row.parts.count { it.validMmsImage() }
        invalidPart+=row.parts.size-valid
        if ((row.fields["id"]?.toLongOrNull() ?: 0)<=0) badId++
        else if (row.body.isBlank() && valid==0 && "partsUnavailable" !in row.fields && "otherMedia" !in row.fields) empty++
    }
    return JSONObject().put("start",from).put("end",through)
        .put("future",raw.count { it.time>through }).put("boundary",raw.count { it.time<from })
        .put("empty",empty).put("badId",badId).put("invalidPart",invalidPart)
}

// Only compare the current read-time mapping. Never infer an old SIM from its numeric sub ID.
internal fun storageLines(rows: List<Sample>, sims: List<Sim>): JSONArray {
    val lines = sims.filter { sim ->
        sim.id in 0 until Int.MAX_VALUE && sim.slot in 0..31 &&
            sims.count { it.slot == sim.slot || it.id == sim.id } == 1
    }.sortedBy { it.slot }
    val groups = rows.groupBy { row -> lines.singleOrNull { it.id == row.sub } }
    val result = JSONArray()
    for (sim in lines + listOf(null)) {
        val samples = groups[sim].orEmpty()
        if (sim == null && samples.isEmpty()) continue
        val counts = samples.groupingBy { row ->
            when {
                "partsUnavailable" in row.fields -> "unavailable"
                row.parts.any { it.validMmsImage() } -> "imageRows"
                row.parts.isNotEmpty() || "otherMedia" in row.fields -> "other"
                row.body.isNotBlank() -> "textOnly"
                else -> "empty"
            }
        }.eachCount()
        val line = JSONObject().put("slot",sim?.slot).put("sub",sim?.id).put("rows",samples.size)
            .put("parts",samples.sumOf { row -> row.parts.count { it.validMmsImage() } })
        for (key in listOf("unavailable","imageRows","other","textOnly","empty")) line.put(key,counts[key] ?: 0)
        result.put(line)
    }
    return result
}

internal fun partCounts(rows: Map<Long,Sample>, index: Set<Pair<Long,Long>>): JSONObject {
    val child = rows.flatMap { (mid,row) -> row.parts.filter { it.validMmsImage() }.map { mid to it.id } }.toSet()
    val matched = index.filterTo(mutableSetOf()) { it.first in rows }
    return JSONObject().put("checked",rows.size).put("imageParts",matched.size)
        .put("onlyIndex",(matched-child).size).put("onlyInbox",(child-matched).size)
}

// A single bounded metadata query for the newest authorised inbox rows. IDs stay local.
private fun Context.partIndex(samples: List<Sample>): JSONObject? {
    val rows = samples.take(100).mapNotNull { row ->
        row.fields["id"]?.toLongOrNull()?.takeIf { it > 0 }?.let { it to row }
    }.toMap()
    if (rows.isEmpty()) return partCounts(rows,emptySet())
    val index = mutableSetOf<Pair<Long,Long>>()
    val cursor = contentResolver.query("content://mms/part".toUri(),arrayOf("mid","_id","ct"),
        "mid IN (" + rows.keys.joinToString(",") { "?" } + ")",rows.keys.map { it.toString() }.toTypedArray(),null)
        ?: return null
    cursor.use { c ->
        while (c.moveToNext()) {
            val mid = c.getLong(0)
            if (mid !in rows) return null
            val part = ImagePart(c.getLong(1),c.getString(2).orEmpty(),0)
            if (part.validMmsImage()) index.add(mid to part.id)
        }
    }
    return partCounts(rows,index)
}

internal fun Context.storageScan(from: Long, through: Long, raw: List<Sample>, rows: List<Sample>,
                                 sims: List<Sim>): JSONObject {
    val summary = scanSummary(from,through,raw,rows)
    val ids = rows.mapNotNull { it.fields["id"]?.toLongOrNull() }.toSet()
    val totals = runCatching { providerCounts(from,through,ids) }.getOrNull()
    val profile = JSONObject().put("byLine",storageLines(rows,sims))
        .put("index",runCatching { partIndex(rows) }.getOrNull())
    return summary.put("provider",totals).put("profile",profile)
}

internal fun imageAuthority(authority: String?) = when {
    authority=="mms" -> "mms"
    authority=="com.google.android.apps.messaging" || authority?.startsWith("com.google.android.apps.messaging.")==true -> "google"
    else -> "other"
}

internal fun mmsPartId(path: List<String>) = if (path.size==2 && path.first()=="part")
    path.last().toLongOrNull()?.takeIf { it>0 } else null

internal fun parentClue(id: Long, mid: Long, date: Long, notice: Long, epoch: Long, now: Long,
                        sub: Int?, sims: () -> List<Sim>): JSONObject {
    val result = JSONObject().put("source","mms")
    if (epoch<=0 || date !in epoch..now || kotlin.math.abs(date-notice)>90_000)
        return result.put("state","outside")
    result.put("mid",mid).put("part",id)
    if (sub==null || sub !in 0 until Int.MAX_VALUE) return result.put("state","noSub")
    result.put("sub",sub)
    val active = sims()
    val slot = active.singleOrNull { it.id==sub }?.slot
    if (slot==null || slot !in 0..31 || active.count { it.slot==slot }!=1)
        return result.put("state","ambiguous")
    return result.put("state","matched").put("slot",slot)
}

// Never interpret a private provider's path as a platform MMS ID.
internal fun Context.attachmentProbe(uri: Uri, time: Long, epoch: Long, now: Long, sims: () -> List<Sim>): JSONObject {
    val source = imageAuthority(uri.authority)
    val result = JSONObject().put("source",source)
    if (source!="mms") return result.put("state","external")
    val id = mmsPartId(uri.pathSegments) ?: return result.put("state","unsupported")
    return try {
        val part = "content://mms/part/$id".toUri()
        val mid = contentResolver.query(part,arrayOf("mid","ct"),null,null,null)?.use { c ->
            if (c.count==1 && c.moveToFirst() && c.getString(1)?.startsWith("image/",true)==true)
                c.getLong(0).takeIf { it>0 } else null
        } ?: return result.put("state","missing")
        val cursor = contentResolver.query(Telephony.Mms.CONTENT_URI,
            arrayOf("msg_box","date","sub_id"),"_id=?",arrayOf(mid.toString()),null)
            ?: return result.put("state","error")
        cursor.use { c ->
            if (c.count!=1 || !c.moveToFirst()) return result.put("state","missing")
            if (c.getInt(0)!=Telephony.Mms.MESSAGE_BOX_INBOX) return result.put("state","notInbox")
            parentClue(id,mid,c.getLong(1)*1000,time,epoch,now,c.getString(2)?.toIntOrNull(),sims)
        }
    } catch (_: RuntimeException) {
        result.put("state","error")
    }
}
