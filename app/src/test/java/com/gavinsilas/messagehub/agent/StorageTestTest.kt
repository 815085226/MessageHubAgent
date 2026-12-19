package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StorageTestTest {
    @Test fun noTransactionValuesOrParameters() {
        assertEquals("proto",transactionKind("proto:private"))
        assertEquals("other",transactionKind("abcdef/x"))
        assertEquals("empty",transactionKind(null))
        assertEquals("image/jpeg",storageMime("image/jpeg; name=private"))
        assertNull(storageMime("https://unrelated"))
        assertNull(storageMime("private body"))
    }

    @Test fun swappedSimAndConflicts() {
        val sim = Sim(2,0,"","")
        assertEquals(0,storageSlot(2,listOf(sim,Sim(1,1,"",""))))
        assertNull(storageSlot(1,listOf(sim)))
        assertNull(storageSlot(2,listOf(sim,Sim(1,0,"",""))))
        assertNull(storageSlot(2,listOf(sim,Sim(2,1,"",""))))
    }

    @Test fun triggerOnlyMediaAndSkipSummary() {
        val t = NoticeTrace()
        assertNull(imageSignal(t))
        t.mark(NoticeSignal.imageUri)
        assertEquals("hint",imageSignal(t))
        t.mark(NoticeSignal.attachment)
        assertEquals("attachment",imageSignal(t))
        t.mark(NoticeSignal.summary)
        assertNull(imageSignal(t))
    }

    @Test fun latePartsUnknownAndDisappearanceAreDifferent() {
        val at = 1800000000000L
        val window = ImageWindow(at,"attachment")
        fun row(id: Int, offset: Long) = JSONObject().put("at",at+offset).put("id",id)
        fun scan(vararg rows: JSONObject) = JSONObject().put("truncated",false).put("rows",JSONArray(rows.toList()))
        val one = row(1,0)
        window.add(at,0,scan(one,row(2,-91000)))
        window.add(at+1200,0,null)
        window.add(at+2100,1,scan(one.put("images",1).put("sub",2),row(3,500)))
        window.add(at+900100,0,scan())
        assertTrue(window.done)
        val samples = window.report().getJSONArray("samples")
        assertEquals(4,samples.length())
        val initial = samples.getJSONObject(0).getJSONArray("rows")
        assertEquals(1,initial.length())
        assertEquals(-1,initial.getJSONObject(0).getInt("images"))
        assertFalse(samples.getJSONObject(1).has("rows"))
        val later = samples.getJSONObject(2).getJSONArray("rows")
        assertEquals(2,later.length())
        assertEquals(2,later.getJSONObject(0).getInt("sub"))
        assertEquals(0,samples.getJSONObject(3).getJSONArray("rows").length())
    }

    @Test fun observerBurstKeepsScheduledSamplesBounded() {
        val w = ImageWindow(1,"preview")
        for (t in 1..2000) w.add(t.toLong(),5,null)
        listOf(3000L,10000L,30000L,60000L,300000L,900000L).forEach { w.add(it+1,0,null) }
        assertTrue(w.done)
        assertTrue(w.report().getJSONArray("samples").length() <= 24)
    }
}
