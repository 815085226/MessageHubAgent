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
        assertEquals(-2,clues("android.subText" to "SIM 1 or SIM 2").getInt("label"))
        val repeated = simClues({ sims + sims.first() },mapOf("recipient" to "62812345678")::get)
        assertEquals(-1,repeated.getInt("recipient"))
    }

    private fun route(meta: JSONObject, scope: String="pair", msg: JSONObject=JSONObject(), active: List<Sim> = sims) =
        noticeRoute(JSONObject().put("message",msg).put("notification",meta),scope,active)

    @Test fun sameCarrierAndReversedSubscription() {
        val active = sims.map { it.copy(carrier="Telkomsel") }
        for (label in listOf("1: Telkomsel","\u200e1：Telkomsel","SIM 1")) {
            val meta = simClues({ active },mapOf("android.subText" to label)::get)
            assertFalse(meta.toString().contains("Telkomsel"))
            val result = route(meta,active=active)
            assertEquals("matched",result.getString("state"))
            assertEquals(0,result.getInt("slot"))
            assertEquals(2,result.getInt("sub"))
        }
    }

    @Test fun ambiguousHistoryAndWeakOrInconsistentLabels() {
        val first = clues("android.subText" to "1: A")
        assertEquals("missing",route(first,"history").getString("state"))
        assertEquals(1,route(first,"history",clues("subId" to 1)).getInt("slot"))
        assertEquals("conflict",route(first,msg=clues("subId" to 1)).getString("state"))
        assertEquals("conflict",route(clues("android.subText" to "1: B")).getString("state"))
        assertEquals("unavailable",route(first,active=sims+sims.first()).getString("state"))
        for (s in listOf("A","on SIM 2 today","1","08123456789","")) {
            assertEquals("missing",route(clues("android.subText" to s)).getString("state"))
        }
        assertEquals("missing",route(clues("android.text" to "1: A")).getString("state"))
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
