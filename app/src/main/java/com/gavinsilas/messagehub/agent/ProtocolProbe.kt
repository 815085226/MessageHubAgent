package com.gavinsilas.messagehub.agent

import android.content.Context
import android.provider.Telephony
import org.json.JSONObject

// Keep raw identifiers and content locations on the phone. Provider metadata
// describes storage, not necessarily the transport used to deliver a message.
internal fun protocolEvidence(value: (String) -> String?): JSONObject = JSONObject().apply {
    for (key in listOf("m_type","v","retr_st")) {
        value(key)?.toIntOrNull()?.takeIf { it in 0..255 }?.let { put(key,it) }
    }
    for (key in listOf("m_id","tr_id","ct_l")) put(key,!value(key).isNullOrBlank())
    put("ct_t",when (value("ct_t")?.substringBefore(';')?.trim()?.lowercase()) {
        "application/vnd.wap.multipart.related","multipart/related" -> "related"
        "application/vnd.wap.multipart.mixed","multipart/mixed" -> "mixed"
        null,"" -> "unset"
        else -> "other"
    })
    value("m_size")?.toLongOrNull()?.takeIf { it >= 0 }?.let { put("m_size",it) }
    value("date_sent")?.toLongOrNull()?.takeIf { it in 1..32503679999L }?.let { put("date_sent",it) }
}

// One optional query, separate from the normal inbox reader for vendor compatibility.
internal fun Context.protocolRows(rows: List<Sample>): Map<Pair<Long,Long>,JSONObject> {
    if (rows.isEmpty()) return emptyMap()
    val columns = arrayOf("_id","date","m_type","v","retr_st","m_id","tr_id","ct_l","ct_t","m_size","date_sent")
    val args = arrayOf((rows.minOf { it.time }/1000).toString(),(rows.maxOf { it.time }/1000).toString())
    return runCatching {
        val cursor = contentResolver.query(Telephony.Mms.Inbox.CONTENT_URI,columns,
            "date BETWEEN ? AND ?",args,null) ?: return emptyMap()
        cursor.use { c ->
            val indices = columns.associateWith { c.getColumnIndexOrThrow(it) }
            buildMap {
                while (c.moveToNext()) {
                    val key = c.getLong(indices.getValue("_id")) to c.getLong(indices.getValue("date"))*1000
                    put(key,protocolEvidence { c.getString(indices.getValue(it)) })
                }
            }
        }
    }.getOrDefault(emptyMap())
}
