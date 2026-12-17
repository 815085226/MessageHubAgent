package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolProbeTest {
    @Test fun onlySafeFields() {
        val raw = mapOf("m_type" to "132","v" to "999","ct_t" to "Multipart/Related; boundary=secret",
            "m_id" to "secret","tr_id" to " ","ct_l" to "https://secret","m_size" to "23","date_sent" to "123")
        val probe = protocolEvidence(raw::get)
        assertFalse(probe.toString().contains("secret"))
        assertTrue(probe.getBoolean("m_id") && probe.getBoolean("ct_l"))
        assertFalse(probe.getBoolean("tr_id") || probe.has("v"))
        assertEquals(132,probe.getInt("m_type"))
        assertEquals("related",probe.getString("ct_t"))
        assertEquals(123L,probe.getLong("date_sent"))
    }
    @Test fun oldServerRetainsMms() {
        val row = JSONObject().put("key","166").put("mmsProbe",JSONObject())
        var calls = 0
        postObservations(JSONArray().put(row)) {
            if (++calls==1) throw SyncHttpError(422)
            assertFalse(it.contains("mmsProbe"))
            assertTrue(it.contains("166"))
            JSONObject()
        }
        assertEquals(2,calls)
    }
}
