package com.gavinsilas.messagehub.agent

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.provider.Telephony
import androidx.core.net.toUri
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
        else if (row.body.isBlank() && valid==0) empty++
    }
    return JSONObject().put("start",from).put("end",through)
        .put("future",raw.count { it.time>through }).put("boundary",raw.count { it.time<from })
        .put("empty",empty).put("badId",badId).put("invalidPart",invalidPart)
}

internal fun Context.storageScan(from: Long, through: Long, raw: List<Sample>, rows: List<Sample>): JSONObject {
    val summary = scanSummary(from,through,raw,rows)
    val ids = rows.mapNotNull { it.fields["id"]?.toLongOrNull() }.toSet()
    val totals = runCatching { providerCounts(from,through,ids) }.getOrNull()
    return summary.put("provider",totals)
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
