package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RichSyncTest {
    private val sims=listOf(Sim(12,0,"X","15550009999"), Sim(14,1,"Y",""))
    private val sms=Sample("SMS 广播",200,"Test","Line check 0123ABCDEF.",14,
        mapOf("slotIndex" to "1","smsTimestamp" to "90"))

    @Test fun onlyLineMarkersWithUniqueLiveSlot() {
        assertNull(markerEntry(sms.copy(body="Hello"),sims))
        assertNull(markerEntry(sms.copy(kind="SMS 收件箱"),sims))
        assertNull(markerEntry(sms.copy(sub=12),sims))
        assertNull(markerEntry(sms.copy(fields=emptyMap()),sims))
        assertNull(markerEntry(sms,sims+sims.last()))
        assertEquals(1,markerEntry(sms,sims)!!.getInt("slot"))
    }

    @Test fun noMergedHistoryOrReplies() {
        assertNull(noticeEntry("channel",99,"sender","old",100,300))
        assertNull(noticeEntry("channel",201,null,"reply",100,300))
        assertNull(noticeEntry("channel",201,"A","text",0,300))
        fun entry(t:Long)=noticeEntry("channel",t,"A","sale",100,300)!!
        assertEquals(entry(200).getString("key"),entry(200).getString("key"))
        assertNotEquals(entry(200).getString("key"),entry(201).getString("key"))
        assertFalse(entry(200).toString().contains("channel"))
    }

    @Test fun mmsWithNoPreviewAndLateFiles() {
        val row=Sample("MMS 收件箱",200,"Sender","",12,mapOf("id" to "7"))
        assertNull(mmsEntry(row,sims,100,300))
        val populated=row.copy(parts=listOf(ImagePart(21,"image/jpeg",0),ImagePart(22,"image/png",1)))
        assertNull(mmsEntry(populated,sims,201,300))
        val result=mmsEntry(populated,sims,100,300)!!
        assertEquals(2,result.getJSONArray("parts").length())
        assertEquals(0,result.getInt("slot"))
        assertFalse(result.toString().contains("15550009999"))
        assertFalse(mmsEntry(populated,emptyList(),100,300)!!.has("slot"))
    }

    @Test fun textWithoutNotificationIsIndependentAcrossRowsAndSims() {
        val text = Sample("MMS 收件箱",200,"Sender","Same text",12,mapOf("id" to "7"))
        val next = text.copy(fields=mapOf("id" to "8"))
        val inputs = listOf(text,next,next.copy(sub=14,fields=mapOf("id" to "9")))
        val rows = inputs.map { mmsEntry(it,sims,100,300)!! }
        assertEquals(listOf("7","8","9"),rows.map { it.getString("key") })
        assertEquals(listOf(0,0,1),rows.map { it.getInt("slot") })
        assertTrue(rows.all { it.getJSONArray("parts").length()==0 && it.getString("body")=="Same text" })
        assertNull(mmsEntry(text,sims,0,300))
        val late = text.copy(parts=listOf(ImagePart(66,"image/jpeg",0)))
        val withImage = mmsEntry(late,sims,100,300)!!
        assertEquals(rows.first().getString("key"),withImage.getString("key"))
        assertNotEquals(rows.first().toString(),withImage.toString())
    }

    @Test fun onlyAcceptCorrelatedReceipts() {
        val key = "a".repeat(64)
        val batch=JSONArray().put(JSONObject().put("key","7"))
        val ack=JSONObject().put("ok",true).put("events",JSONArray().put(key))
        assertTrue(runCatching { acceptedEvents(batch,ack.put("accepted",JSONArray().put("9"))) }.isFailure)
        assertEquals(listOf(key),acceptedEvents(batch,ack.put("accepted",JSONArray().put("7"))))
    }
}
