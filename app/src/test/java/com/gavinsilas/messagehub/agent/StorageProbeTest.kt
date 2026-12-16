package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test

class StorageProbeTest {
    private val active=listOf(Sim(2,0,"Provider","+62812345678"), Sim(1,1,"Other",""))
    @Test fun onlyPlatformPartLinks() {
        assertEquals("mms",imageAuthority("mms"))
        assertEquals("google",imageAuthority("com.google.android.apps.messaging.shared.provider"))
        assertEquals("other",imageAuthority("mms.example"))
        assertEquals("other",imageAuthority("com.google.android.apps.messagingother"))
        assertEquals(44L,mmsPartId(listOf("part","44")))
        assertNull(mmsPartId(listOf("part","0")))
        assertNull(mmsPartId(listOf("id","44")))
        assertNull(mmsPartId(listOf("part","44","5")))
    }

    @Test fun reverseMappingNeverUsesSubAsSlot() {
        val link=parentClue(781,74,1000,1200,999,1999,1) { active }
        assertEquals("matched",link.getString("state"))
        assertEquals(1,link.getInt("slot"))
        assertEquals(74,link.getInt("mid"))
        assertEquals(0,parentClue(781,74,1000,1200,999,1999,2) { active }.getInt("slot"))
        assertEquals("noSub",parentClue(1,1,1000,1100,900,1200,-1) { active }.getString("state"))
        val conflict=parentClue(1,1,1000,1100,900,1200,2) { active+Sim(3,0,"","") }
        assertEquals("ambiguous",conflict.getString("state"))
        assertFalse(conflict.has("slot"))
    }

    @Test fun outsideWindowDoesNotExposeIds() {
        for (date in listOf(100L,100100L,210001L)) {
            val link=parentClue(7,55,date,200000,999,210000,1) { active }
            assertEquals("outside",link.getString("state"))
            assertFalse(link.has("mid"))
        }
    }

    @Test fun separateTimeAnomalies() {
        assertEquals("noTime",timeReason(0,20,100))
        assertEquals("before",timeReason(19,20,100))
        assertNull(timeReason(20,20,100))
        assertNull(timeReason(100,20,100))
        assertEquals("aheadSmall",timeReason(5100,20,100))
        assertEquals("aheadLarge",timeReason(5101,20,100))
    }

    @Test fun selfAndLabelAreOnlyHints() {
        assertEquals(0,selfSlot("tel:62 812-345-678") { active })
        assertNull(selfSlot("https://example.org") { active })
        assertEquals(-1,selfSlot("tel:62812345678") { active+active.first() })
        assertEquals(1,labelSlot("Other · SIM 2") { active })
        assertEquals(0,labelSlot("Provider") { active })
        assertNull(labelSlot("Provider") { active + active.first() })
        assertNull(labelSlot("SIM 1 & SIM 2") { active })
        assertNull(labelSlot("ESIM1") { active })
    }

    @Test fun differencesAreLocalSetsOnly() {
        val comparison=MmsComparison()
        comparison.inbox.addAll(listOf(10001L,10002L))
        comparison.other=5
        val json=comparison.counts(setOf(10001L,10003L,10004L))
        assertEquals(1,json.getInt("missing"))
        assertEquals(2,json.getInt("extra"))
        assertEquals(5,json.getInt("other"))
        assertFalse(json.toString().contains("10001"))
    }

    @Test fun distinguishFilteredRowsAndParts() {
        val empty=Sample("MMS 收件箱",200,"","",1,mapOf("id" to "7"))
        val bad=empty.copy(fields=emptyMap())
        val part=empty.copy(parts=listOf(ImagePart(1,"image/jpeg",0),ImagePart(0,"image/jpeg",0)))
        val rows=listOf(empty,bad,part)
        val summary=scanSummary(101,300,rows+empty.copy(time=100)+empty.copy(time=301),rows)
        for (key in listOf("boundary","future","empty","invalidPart","badId")) assertEquals(1,summary.getInt(key))
    }
}
