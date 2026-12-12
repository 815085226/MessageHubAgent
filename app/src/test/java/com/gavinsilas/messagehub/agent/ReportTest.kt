package com.gavinsilas.messagehub.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReportTest {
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
