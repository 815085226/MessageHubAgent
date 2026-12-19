package com.gavinsilas.messagehub.agent

import android.content.ContentResolver
import android.content.ContentUris
import android.database.Cursor
import android.net.Uri
import android.provider.Telephony
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject

// READ_SMS, same activation boundary as RichSync. Never project body, address, file path or bytes.
private val mime = Regex("[A-Za-z0-9.+_-]{1,48}/[A-Za-z0-9.+_-]{1,78}")
private val pkg = Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z0-9_]+)*")
internal fun storageMime(value: String?) =
    value?.substringBefore(';')?.trim()?.takeIf { it.length <= 127 && mime.matches(it) }

internal fun transactionKind(value: String?) = when {
    value.isNullOrBlank() -> "empty"
    value.startsWith("proto:", ignoreCase=true) -> "proto"
    value.startsWith("smsbr-", ignoreCase=true) -> "smsbr"
    value.matches(Regex("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) -> "uuid"
    value.all { it in '0'..'9' } -> "digits"
    value.all { it in "0123456789abcdefABCDEF" } -> "hex"
    else -> "other"
}

internal fun storageSlot(sub: Int?, sims: List<Sim>): Int? {
    val slot = sims.singleOrNull { it.id == sub }?.slot ?: return null
    return slot.takeIf { it in 0..31 && sims.count { sim -> sim.slot == it } == 1 }
}

private fun Cursor.field(key: String): String? =
    getColumnIndex(key).takeIf { it >= 0 }?.let { getString(it) }

private fun Cursor.intField(key: String): Int? = field(key)?.toIntOrNull()

private val required = arrayOf("_id","date","msg_box","sub_id","m_type","ct_t")
private val optional = arrayOf("creator","tr_id","text_only")

private fun ContentResolver.parents(start: Long, end: Long): Cursor {
    val args = arrayOf(((start + 999) / 1000).toString(), (end / 1000).toString())
    fun read(columns: Array<String>) = checkNotNull(query(Telephony.Mms.CONTENT_URI, columns,
        "date BETWEEN ? AND ?",args,"date DESC, _id DESC"))
    // Isolate missing vendor columns rather than dropping all protocol evidence.
    return runCatching { read(required + optional) }.getOrElse {
        val supported = optional.filter { col ->
            runCatching { read(required + col).use { c -> c.getColumnIndex(col) >= 0 } }.getOrDefault(false)
        }
        read(required + supported.toTypedArray())
    }
}

private fun ContentResolver.addressTypes(mid: Long): JSONObject? = runCatching {
    val uri = Uri.withAppendedPath(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, mid),"addr")
    checkNotNull(query(uri,arrayOf("type"),null,null,null)).use { c ->
        val result = JSONObject()
        while (c.moveToNext()) {
            val key = when (c.getInt(0)) {
                137 -> "from"
                151 -> "to"
                130 -> "cc"
                129 -> "bcc"
                else -> "other"
            }
            result.put(key,result.optInt(key)+1)
        }
        result
    }
}.getOrNull()

private fun ContentResolver.readParts(ids: List<Long>, indexed: Boolean): Map<Long,List<JSONObject>> {
    val uri = if (indexed) "content://mms/part".toUri()
        else Uri.withAppendedPath(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI,ids.single()),"part")
    val selection = if (indexed) "mid IN (" + ids.joinToString(",") { "?" } + ")" else null
    val args = if (indexed) ids.map { it.toString() }.toTypedArray() else null
    val columns = arrayOf("_id","ct","seq")
    val parts = mutableMapOf<Long, MutableList<JSONObject>>()
    checkNotNull(query(uri,if (indexed) columns + "mid" else columns,selection,args,null)).use { c ->
        while (c.moveToNext()) {
            val mid = if (indexed) c.getLong(3) else ids.single()
            if (mid !in ids) continue
            val kind = c.getString(1)
            val part = JSONObject().put("id", c.getLong(0)).put("ct",storageMime(kind))
                .put("image",kind?.startsWith("image/",true) == true).put("seq",c.intField("seq"))
            parts.getOrPut(mid) { mutableListOf() }.add(part)
        }
    }
    return parts
}

internal fun ContentResolver.storageRows(start: Long, end: Long, sims: List<Sim>, history: Boolean,
                                         allowed: () -> Boolean): JSONObject {
    require(start > 0 && end >= start)
    val rows = linkedMapOf<Long,JSONObject>()
    val result = JSONObject()
    val boxes = JSONObject()
    var truncated = false
    val limit = if (history) 200 else 24
    parents(start,end).use { c ->
        result.put("columns",JSONArray(optional.filter { c.getColumnIndex(it)>=0 }))
        while (c.moveToNext()) {
            val box = c.intField("msg_box")
            if (box != 1) {
                val name = box?.takeIf { it in 2..6 }?.toString() ?: "other"
                boxes.put(name,boxes.optInt(name)+1)
                continue
            }
            if (rows.size == limit) { truncated = true; break }
            val id = c.getLong(c.getColumnIndexOrThrow("_id"))
            val sub = c.intField("sub_id")?.takeIf { it in 0 until Int.MAX_VALUE }
            val row = JSONObject().put("id",id).put("at",c.getLong(c.getColumnIndexOrThrow("date"))*1000)
                .put("sub",sub).put("slot",storageSlot(sub,sims)).put("box",box)
                .put("type",c.intField("m_type")).put("ct", storageMime(c.field("ct_t")))
                .put("textOnly",c.intField("text_only")?.takeIf { it in 0..1 })
                .put("creator",c.field("creator")?.takeIf { it.length <= 160 && pkg.matches(it) })
            if (c.getColumnIndex("tr_id") >= 0) row.put("transaction",transactionKind(c.field("tr_id")))
            rows[id] = row
        }
    }
    for (batch in rows.keys.chunked(50)) {
        check(allowed())
        val index = runCatching { readParts(batch,true) }.getOrNull()
        for (mid in batch) {
            check(allowed())
            val row = rows.getValue(mid)
            val indexed = index?.get(mid).orEmpty()
            // Independently verify the per-message path on historical scans.
            val children = if (history || index == null)
                runCatching { readParts(listOf(mid),false)[mid].orEmpty() }.getOrNull() else null
            if (index != null) row.put("indexImages",indexed.count { it.getBoolean("image") })
            if (history) {
                row.put("addr",addressTypes(mid))
                if (children != null && index != null) {
                    row.put("indexMismatch",indexed.map { it.getLong("id") }.toSet() !=
                        children.map { it.getLong("id") }.toSet())
                }
            }
            val parts = children ?: if (index != null) indexed else null
            if (parts != null) {
                row.put("images",parts.count { it.getBoolean("image") })
                    .put("parts",JSONArray(parts.take(8))).put("count",parts.size)
                    .put("via",if (children == null) "index" else "row")
            }
        }
    }
    return result.put("from",start).put("at",end).put("boxes",boxes)
        .put("truncated",truncated).put("rows",JSONArray(rows.values))
}
