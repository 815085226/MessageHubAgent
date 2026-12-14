package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

private val testSources = setOf("SMS 广播", "SMS 收件箱", "MMS 收件箱", "Google 信息")

data class TestRound(
    val startedAt: Long, val through: Long, val sims: List<Sim>, val samples: List<Sample>,
    val checks: SelfCheck
) {
    fun payload(deviceId: String, model: String, android: String, api: Int,
                selected: Set<Int>, verified: Map<Int, String>, rcs: Map<Int, String>, note: String = "",
                receivers: Map<Int, String> = emptyMap(), preview: (Sample) -> ByteArray? = { it.image }): String {
        val rows = JSONArray()
        for ((index, sample) in samples.withIndex()) {
            if (index !in selected) continue
            require(sample.time in startedAt..through && sample.kind in testSources)
            val row = JSONObject().put("kind", sample.kind).put("time", sample.time)
                .put("title", sample.title).put("body", sample.body)
                .put("fields", JSONObject(sample.fields).apply {
                    receivers[index]?.takeIf { it.matches(Regex("[+]?[0-9]{5,15}")) }?.let { put("verifiedReceiver", it) }
                }).put("verified", verified[index] ?: "未核实")
            sample.sub?.let { row.put("subId", it) }
            preview(sample)?.let { row.put("previewJpeg", Base64.getEncoder().encodeToString(it)) }
            rows.put(row)
        }
        val cards = sims.map { sim ->
            JSONObject().put("slotIndex", sim.slot).put("subId", sim.id)
                .put("carrier", sim.carrier).put("number", sim.number)
                .put("rcs", rcs[sim.id] ?: "未核实")
        }
        return JSONObject().put("mode", "sms_rcs").put("version", BuildConfig.VERSION_NAME)
            .put("deviceId", deviceId).put("model", model).put("android", android).put("api", api)
            .put("startedAt", startedAt).put("through", through).put("selfCheck", checks.json())
            .put("note", note.trim()).put("sims", JSONArray(cards)).put("samples", rows).toString()
    }
}

fun testSamples(samples: List<Sample>, start: Long, end: Long) = samples.filter {
    it.kind in testSources && it.time in start..end
}.sortedBy { it.time }
