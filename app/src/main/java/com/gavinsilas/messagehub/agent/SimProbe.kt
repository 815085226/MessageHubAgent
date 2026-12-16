package com.gavinsilas.messagehub.agent

import android.os.Bundle
import org.json.JSONObject

// Keep message extras distinct from the shared notification. Only numeric hints
// leave the device. A label is one-based, while a slot index is zero-based.
private val subKeys = listOf("android.telephony.extra.SUBSCRIPTION_INDEX", "subscription",
    "subscription_id", "subscriptionId", "sub_id", "subId", "android.subId")
private val slotKeys = listOf("android.telephony.extra.SLOT_INDEX", "slot", "slotIndex",
    "slot_id", "slotId", "simSlot", "simSlotIndex", "sim_slot")
private val labelKeys = listOf("android.subText", "simLabel", "simName", "sim_label")
private val recipientKeys = listOf("recipient", "recipientAddress", "recipientNumber", "receivingNumber")
private val labelPattern = Regex("""SIM[ _-]?([1-9]|[12][0-9]|3[0-2])""", RegexOption.IGNORE_CASE)
private val phonePattern = Regex("""\+?[0-9]{7,15}""")

private fun digits(value: String) = value.filterNot { it in " -()" }
    .takeIf(phonePattern::matches)?.removePrefix("+")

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
        labelPattern.matchEntire(it)?.groupValues?.get(1)?.toInt()?.minus(1)
    }
    collect("recipient",recipientKeys) { value ->
        val phone = digits(value) ?: return@collect null
        sims().singleOrNull { digits(it.number)==phone }?.slot?.takeIf { it in 0..31 }
    }
    return fields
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
    return result.put("message", read(message)).put("notification", read(notification))
}
