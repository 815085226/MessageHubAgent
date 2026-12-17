package com.gavinsilas.messagehub.agent

import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

// Keep message extras distinct from the shared notification. Only existing numeric
// hints and allowlisted field shapes leave the device. A label is one-based, while a slot index is zero-based.
private val subKeys = listOf("android.telephony.extra.SUBSCRIPTION_INDEX", "subscription",
    "subscription_id", "subscriptionId", "sub_id", "subId", "android.subId")
private val slotKeys = listOf("android.telephony.extra.SLOT_INDEX", "slot", "slotIndex",
    "slot_id", "slotId", "simSlot", "simSlotIndex", "sim_slot")
private val labelKeys = listOf("android.subText", "simLabel", "simName", "sim_label")
private val recipientKeys = listOf("recipient", "recipientAddress", "recipientNumber", "receivingNumber")
private val labelPattern = Regex("""(?<![A-Za-z0-9])SIM[ _-]?([1-9]|[12][0-9]|3[0-2])(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
private val numberedCarrier = Regex("""(?:SIM[ _-]?)?([1-9]|[12][0-9]|3[0-2])\s*[:：·•|]\s*(.+)""", RegexOption.IGNORE_CASE)
private val suffixSim = Regex("""(.+?)\s*\(SIM[ _-]?([1-9]|[12][0-9]|3[0-2])\)""",RegexOption.IGNORE_CASE)
private val directional = Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")
private val exactSim = Regex("""SIM[ _-]?([1-9]|[12][0-9]|3[0-2])""", RegexOption.IGNORE_CASE)
private val phonePattern = Regex("""\+?[0-9]{7,15}""")

private fun digits(value: String) = value.filterNot { it in " -()" }
    .takeIf(phonePattern::matches)?.removePrefix("+")

internal fun selfSlot(uri: String?, sims: () -> List<Sim>): Int? {
    if (uri==null || !uri.startsWith("tel:",ignoreCase=true)) return null
    val number = digits(uri.drop(4)) ?: return -1
    val active = sims()
    val slot = active.singleOrNull { digits(it.number)==number }?.slot
    return slot?.takeIf { it in 0..31 && active.count { sim -> sim.slot==it }==1 } ?: -1
}

internal fun labelSlot(value: String, sims: () -> List<Sim>): Int? {
    val explicit = labelPattern.findAll(value).map { it.groupValues[1].toInt()-1 }.distinct().toList()
    if (explicit.isNotEmpty()) return explicit.singleOrNull()
    if (value.isBlank()) return null
    return sims().singleOrNull { it.carrier.equals(value,true) }?.slot?.takeIf { it in 0..31 }
}

internal fun simClues(sims: () -> List<Sim>, get: (String) -> Any?): JSONObject {
    val fields = JSONObject()
    fun collect(field: String, keys: List<String>, parse: (String) -> Int?) {
        val hits = keys.mapNotNull { key ->
            val raw = get(key) ?: return@mapNotNull null
            val value = when (raw) {
                is Int, is Long, is CharSequence -> raw.toString().trim()
                else -> return@mapNotNull -1
            }
            parse(value) ?: -1
        }.distinct()
        if (hits.isNotEmpty()) fields.put(field, hits.singleOrNull() ?: -2)
    }
    collect("sub",subKeys) { it.toIntOrNull()?.takeIf { id -> id in 0 until Int.MAX_VALUE } }
    collect("slot",slotKeys) { it.toIntOrNull()?.takeIf { slot -> slot in 0..31 } }
    collect("label",labelKeys) {
        if (labelPattern.findAll(it).map { m -> m.groupValues[1] }.distinct().take(2).count()>1) -2
        else labelSlot(it,sims)
    }
    // A bare carrier, a loose SIM mention or a number in message text is never a route.
    collect("numbered",labelKeys) { raw ->
        val value = raw.replace(directional, "").trim()
        exactSim.matchEntire(value)?.let { return@collect it.groupValues[1].toInt()-1 }
        val prefix = numberedCarrier.matchEntire(value)
        val suffix = suffixSim.matchEntire(value)
        if (prefix != null && suffix != null) return@collect -2
        val (number,carrier) = when {
            prefix != null -> prefix.groupValues[1] to prefix.groupValues[2].trim()
            suffix != null -> suffix.groupValues[2] to suffix.groupValues[1].trim()
            else -> return@collect null
        }
        val slot = number.toInt()-1
        if (carrier.isNotBlank() && sims().any { it.slot==slot && it.carrier.trim().equals(carrier,true) }) slot
        else -2
    }
    collect("recipient",recipientKeys) { value ->
        val phone = digits(value) ?: return@collect null
        sims().singleOrNull { digits(it.number)==phone }?.slot?.takeIf { it in 0..31 }
    }
    return fields
}

// Extra aliases below are diagnostic only. No arbitrary Bundle key, label, phone or URI is copied.
private val structureKeys = subKeys + slotKeys + labelKeys + recipientKeys + listOf(
    "android.subscriptionId","sim_id","phoneId","simSlotId","simId","sim_slot_index","android.infoText")

internal fun simStructure(sims: List<Sim>, get: (String) -> Any?): JSONObject {
    val result = JSONObject()
    for (key in structureKeys) {
        val raw = get(key) ?: continue
        val flags = JSONArray()
        when (raw) {
            is Int, is Long -> flags.put("integer")
            is CharSequence -> {
                val text = raw.toString()
                val value = text.replace(directional,"").trim()
                flags.put(when {
                    value.isEmpty() -> "empty"
                    value.all { it.isDigit() } -> "digits"
                    exactSim.matches(value) -> "sim"
                    suffixSim.matches(value) || numberedCarrier.matches(value) -> "numbered"
                    labelPattern.containsMatchIn(value) -> "mentionsSim"
                    sims.any { it.carrier.trim().equals(value,true) } -> "carrier"
                    else -> "text"
                })
                if (directional.containsMatchIn(text)) flags.put("bidi")
                if (value.any { it in ":：" }) flags.put("colon")
                if (value.any { it in "·•|" }) flags.put("divider")
            }
            else -> flags.put("other")
        }
        result.put(key,flags)
    }
    return result
}

@Suppress("DEPRECATION")
internal fun simProbe(message: Bundle?, notification: Bundle, multi: Boolean, sims: () -> List<Sim>): JSONObject {
    val result = JSONObject().put("multi",multi)
    fun read(extras: Bundle?): JSONObject {
        if (extras == null) return JSONObject()
        return try {
            simClues(sims) { extras.get(it) }
        } catch (_: RuntimeException) {
            result.put("error", true)
            JSONObject()
        }
    }
    result.put("message", read(message)).put("notification", read(notification))
    // A vendor extra that cannot be unpacked must not suppress otherwise valid evidence.
    val structure = runCatching {
        val active = sims()
        JSONObject().put("message",simStructure(active) { message?.get(it) })
            .put("notification",simStructure(active) { notification.get(it) })
    }.getOrNull()
    return result.put("structure",structure)
}

// Only notification metadata with a single logical message can describe the whole pair.
// Require an unambiguous active subscription, including when slot and sub IDs are reversed.
internal fun noticeRoute(probe: JSONObject, scope: String, sims: List<Sim>): JSONObject {
    fun result(state: String) = JSONObject().put("scope",scope).put("state",state)
    if (probe.optBoolean("error")) return result("unavailable")
    val slots = mutableSetOf<Int>()
    val subs = mutableSetOf<Int>()
    val fields = mutableListOf(probe.getJSONObject("message"))
    if (scope!="history") fields.add(probe.getJSONObject("notification"))
    var strong = false
    for (field in fields) {
        for (key in listOf("sub","slot","numbered","recipient","label")) {
            if (!field.has(key)) continue
            val value = field.getInt(key)
            if (value == -2) return result("conflict")
            if (value < 0) continue
            if (key=="sub") subs.add(value) else slots.add(value)
            if (key!="label") strong = true
        }
    }
    val part = probe.optJSONObject("attachment")
    if (part?.optString("state")=="matched") {
        slots.add(part.getInt("slot"))
        subs.add(part.getInt("sub"))
        strong = true
    }
    if (scope!="history" && probe.optInt("selfSlot",-1)>=0) {
        slots.add(probe.getInt("selfSlot"))
        strong = true
    }
    if (slots.size>1 || subs.size>1) return result("conflict")
    if (!strong) return result("missing")
    if (sims.isEmpty() || radioSlots(sims)==null) return result("unavailable")
    val sim = sims.singleOrNull { (slots.isEmpty() || it.slot in slots) && (subs.isEmpty() || it.id in subs) }
        ?: return result("conflict")
    return result("matched").put("slot",sim.slot).put("sub",sim.id)
}
