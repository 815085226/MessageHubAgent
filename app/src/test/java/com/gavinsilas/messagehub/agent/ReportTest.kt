package com.gavinsilas.messagehub.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReportTest {
    @Test fun statusUsesActualReadinessAndKeepsPrivateDataLocal() {
        val check = SelfCheck(true, true, true, true, true, true, true, true, true, true, true, Probe.OK)
        val cards = listOf(Sim(875600, 0, "private", "hiddenA"), Sim(875601, 1, "private", "hiddenB"))
        assertEquals("已就绪", check.status(cards))
        assertEquals("未就绪", check.copy(listener = false).status(cards))
        assertEquals("未就绪", check.copy(receiveSms = false).status(cards))
        assertEquals("未就绪", check.copy(recording = false).status(cards))
        assertEquals("未就绪", check.status(emptyList()))
        assertEquals("待核实", check.status(cards.take(1)))
        assertEquals("待核实", check.status(cards.map { it.copy(number = "") }))
        assertEquals("待核实", check.copy(batteryExempt = false).status(cards))
        assertEquals(4, check.copy(phoneNumbers = false).granted)
        val local = JSONObject(report(cards, emptyList(), 36, selfCheck = check))
        val upload = JSONObject(report(cards, emptyList(), 36, "a".repeat(32), check))
        assertFalse(local.has("deviceId"))
        assertEquals(local.getJSONObject("selfCheck").toString(), upload.getJSONObject("selfCheck").toString())
        assertEquals("ok", upload.getJSONObject("selfCheck").getString("probe"))
        assertFalse(upload.toString().contains("hidden"))
        assertFalse(upload.toString().contains("private"))
        assertFalse(upload.toString().contains("875600"))
    }

    @Test fun onlyUploadsIncludeTheInstallationId() {
        val event = Sample("SMS 广播", 123L, "sender", "sensitive", image = byteArrayOf(1, 2))
        val id = "1234567890abcdef".repeat(2)
        val local = JSONObject(report(emptyList(), listOf(event), 36))
        val upload = JSONObject(report(emptyList(), listOf(event), 36, id))
        assertFalse(local.has("deviceId"))
        assertEquals(id, upload.remove("deviceId"))
        assertEquals(local.toString(), upload.toString())
        assertFalse(upload.toString().contains("sensitive"))
        assertEquals(BuildConfig.VERSION_NAME, upload.getString("version"))
    }

    @Test fun identifiersMatchOnlyByAliasAndPrivateValuesStayLocal() {
        val sims = listOf(Sim(780011, 0, "CarrierPrivate", "+628000000001"))
        val fields = mapOf("channel" to "chat-private", "key" to "sensitive-key",
            "actions" to "personal URL", "imageCount" to "1", "subText" to "+628000000001")
        val event = Sample("WhatsApp", 100L, "Private sender", "Private body", 780011, fields,
            "private image".toByteArray())
        val output = report(sims, listOf(event, event.copy(time = 101L),
            event.copy(fields = mapOf("channel" to "other-channel"), sub = null)), 36)
        for (value in listOf("780011", "CarrierPrivate", "+628000000001", "Private sender",
            "Private body", "private image", "sensitive-key", "personal URL", "chat-private", "other-channel")) {
            assertFalse(output.contains(value))
        }
        val data = JSONObject(output)
        val samples = data.getJSONArray("samples")
        val first = samples.getJSONObject(0)
        assertTrue(first.getBoolean("hasPreview"))
        assertFalse(first.has("image"))
        assertEquals(1, first.getInt("imageCount"))
        assertEquals(data.getJSONArray("sims").getJSONObject(0).getInt("subscriptionAlias"),
            first.getInt("subscriptionAlias"))
        fun channel(index: Int) = samples.getJSONObject(index).getJSONObject("aliases").getInt("channel")
        assertEquals(channel(0), channel(1))
        assertNotEquals(channel(0), channel(2))
        assertFalse(samples.getJSONObject(2).has("subscriptionAlias"))
    }
}
