package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SmsSyncTest {
    private val msg = Sample("SMS 收件箱", 200, "sender", "hello", 11, mapOf("id" to "25","private" to "skip"))
    private val sim = Sim(11,0,"carrier","15550009999")

    @Test fun syncFollowsEnrollmentAndDevicePause() {
        assertEquals("off", smsMode(enabled = true, paired = false, confirmed = true, canRead = true))
        assertEquals("on", smsMode(enabled = true, paired = true, confirmed = true, canRead = true))
        assertEquals("off", smsMode(enabled = false, paired = true, confirmed = true, canRead = true))
    }

    @Test fun missingPermissionOrUnconfirmedScopeStopsUpload() {
        assertEquals("permission", smsMode(enabled = true, paired = true, confirmed = true, canRead = false))
        assertEquals("off", smsMode(enabled = true, paired = true, confirmed = false, canRead = true))
    }

    @Test fun onlyNewInboxRows() {
        assertNull(smsEntry(msg,listOf(sim),0,300))
        assertNull(smsEntry(msg,listOf(sim),201,300))
        assertNull(smsEntry(msg,listOf(sim),100,199))
        for (source in listOf("SMS 广播","MMS 收件箱","WhatsApp","Google 信息"))
            assertNull(smsEntry(msg.copy(kind=source),listOf(sim),100,300))
        val entry = smsEntry(msg,listOf(sim),100,300)!!
        assertEquals(0,entry.getInt("slot"))
        assertFalse(entry.toString().contains("15550009999"))
        assertFalse(entry.toString().contains("skip"))
    }

    @Test fun noSlotGuessOnAmbiguity() {
        assertFalse(smsEntry(msg,listOf(sim,sim.copy(id=12)),100,300)!!.has("slot"))
        assertFalse(smsEntry(msg.copy(sub=null),listOf(sim),100,300)!!.has("slot"))
        assertEquals(100L,syncStart(100,200))
        assertEquals(180000L,syncStart(100,300000))
    }

    @Test fun offlineBatchesResumeAfterPartialFailure() {
        val inbox = (1..30).map { id ->
            smsEntry(msg.copy(time=200L+id,fields=mapOf("id" to id.toString())),listOf(sim),100,300)!!
        }
        val first = JSONArray(inbox.take(25))
        val ack = JSONObject().put("ok",true).put("accepted",JSONArray((1..25).toList()))
        val persisted = acknowledgedKeys(first,ack)
        assertThrows(java.io.IOException::class.java) {
            acknowledgedKeys(JSONArray(inbox.drop(25)),ack)
        }
        val remaining = inbox.filter { "${it.getLong("row")}/${it.getLong("time")}" !in persisted }
        assertEquals((26..30).toList(),remaining.map { it.getInt("row") })
    }

    @Test fun receiptsCoverEveryRow() {
        val entries = JSONArray().put(JSONObject().put("row",25)).put(JSONObject().put("row",26))
        val ack = JSONObject().put("ok",true)
        assertFalse(smsReceiptMatches(entries,ack.put("accepted",JSONArray("[25]"))))
        assertFalse(smsReceiptMatches(entries,ack.put("accepted",JSONArray("[26,25]"))))
        assertTrue(smsReceiptMatches(entries,ack.put("accepted",JSONArray("[25,26]"))))
    }
}
