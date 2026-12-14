package com.gavinsilas.messagehub.agent

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject

fun radioSlots(sims: List<Sim>): String? {
    if (sims.any { it.slot !in 0..31 || it.id !in 0 until Int.MAX_VALUE } ||
        sims.distinctBy { it.slot }.size != sims.size || sims.distinctBy { it.id }.size != sims.size) return null
    val slots = JSONObject()
    for (s in sims.sortedBy { it.slot }) slots.put(s.slot.toString(),s.id)
    return slots.toString()
}

// Keep changes while offline, including A -> B -> A. No phone numbers or message text.
class RadioJournal(private val prefs: SharedPreferences) {
    private fun pending() = JSONArray(prefs.getString("radioChanges","[]")!!)
    @Synchronized fun remember(sims: List<Sim>, observed: Long) {
        val slots = radioSlots(sims) ?: return
        val queue = pending()
        val last = queue.optJSONObject(queue.length()-1)
        if (observed <= maxOf(last?.optLong("observed") ?: 0L, prefs.getLong("radioAt",0))) return
        if (last?.optJSONObject("slots")?.toString() == slots) return
        queue.put(JSONObject().put("slots",JSONObject(slots)).put("observed",observed))
        prefs.edit { putString("radioChanges",queue.toString()) }
    }

    @Synchronized private fun first() = pending().optJSONObject(0)
    @Synchronized private fun acknowledge(observed: Long) {
        val queue = pending()
        if (queue.optJSONObject(0)?.optLong("observed") != observed) return
        queue.remove(0)
        prefs.edit { putString("radioChanges",queue.toString()); putLong("radioAt",observed) }
    }

    private val sending = Any()
    fun flush(version: String, post: (JSONObject) -> Unit): Unit = synchronized(sending) {
        while (true) {
            val item = first() ?: return
            post(item.put("messagesVersion",version))
            acknowledge(item.getLong("observed"))
        }
    }
}

fun capacityHint(bytes: Long, limit: Long): String = when {
    bytes >= limit -> "已达容量上限 · 暂停新增副本"
    bytes * 5 >= limit * 4 -> "占用已达 80% · 优先恢复待传"
    else -> ""
}
