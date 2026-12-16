package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SimProbeTest {
    private val sims = listOf(Sim(2,0,"A","+62812345678"),Sim(1,1,"B",""))
    private fun clues(vararg entries: Pair<String,Any>) = simClues({ sims },mapOf(*entries)::get)

    @Test fun reverseSubscriptionAndSlotAreIndependent() {
        val data = clues("android.telephony.extra.SUBSCRIPTION_INDEX" to 1L,
            "android.telephony.extra.SLOT_INDEX" to 1, "android.subText" to "SIM 2")
        assertEquals(1,data.getInt("sub"))
        assertEquals(1,data.getInt("slot"))
        assertEquals(1,data.getInt("label"))
        assertFalse(data.has("recipient"))
    }

    @Test fun explicitOnlyNoSenderBodyOrRawRecipient() {
        assertEquals(0,clues("android.text" to "SIM1", "sender" to "62812345678").length())
        val data = clues("recipientAddress" to "62 812-345-678", "simName" to "Private label")
        assertEquals(0,data.getInt("recipient"))
        assertEquals(-1,data.getInt("label"))
        assertFalse(data.toString().contains("812"))
        assertFalse(data.toString().contains("Private"))
        assertEquals(-1,clues("recipient" to "812345678").getInt("recipient"))
    }

    @Test fun conflictingAndInvalidFieldsStayUnresolved() {
        assertEquals(-2,clues("subId" to 1,"subscription" to "2").getInt("sub"))
        assertEquals(-1,clues("slot" to 32).getInt("slot"))
        assertEquals(-1,clues("sub_id" to Int.MAX_VALUE).getInt("sub"))
        assertEquals(-1,clues("android.subText" to "SIM 1 or SIM 2").getInt("label"))
        val repeated = simClues({ sims + sims.first() },mapOf("recipient" to "62812345678")::get)
        assertEquals(-1,repeated.getInt("recipient"))
    }

    @Test fun legacyRetryOnlyOnUnsupportedProbe() {
        val entries = JSONArray().put(JSONObject().put("key","a").put("media","preview").put("simProbe",JSONObject()))
        var attempts = 0
        postObservations(entries) { body ->
            val row = JSONObject(body).getJSONArray("items").getJSONObject(0)
            assertEquals("a",row.getString("key"))
            assertEquals("preview",row.getString("media"))
            if (attempts++ == 0) {
                assertTrue(row.has("simProbe"))
                throw SyncHttpError(422)
            }
            assertFalse(row.has("simProbe"))
            JSONObject()
        }
        assertEquals(2,attempts)
        assertThrows(SyncHttpError::class.java) { postObservations(entries) { attempts++; throw SyncHttpError(422) } }
        assertEquals(3,attempts)
    }
}
