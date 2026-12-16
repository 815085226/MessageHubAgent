package com.gavinsilas.messagehub.agent

import com.gavinsilas.messagehub.agent.NoticeSignal.*
import org.junit.Assert.*
import org.junit.Test

class NotificationShapeTest {
    private val trace = NoticeTrace()
    private fun single(category: String? = "msg", title: String = "Person", body: String = "",
                       expanded: String = "", lines: List<String> = emptyList(),
                       reply: Boolean = false, prior: Boolean = false) =
        singleNoticeText(category,title,body,expanded,lines,reply,prior,trace)

    @Test fun singleMessageAlternates() {
        assertEquals("Gambar",single(lines=listOf("Gambar")))
        assertEquals("Caption",single(expanded="Caption"))
        assertEquals("Caption",single(body="Caption",lines=listOf(" Caption ")))
        assertEquals("Caption",single(null,"+62 800-000-000","Caption",reply=true))
        assertNull(single(null,"Person","Text",reply=true))
        assertNull(single(null,"123456","Text"))
        assertNull(single("service","123456","Text",reply=true))
        assertEquals(3,trace[blockedCategory])
        assertEquals(1,trace[noReplyAction])
        assertEquals(1,trace[nonNumeric])
        assertNull(single(null,"123456","first","second",reply=true))
        assertEquals(1,trace[conflict])
    }

    @Test fun noSummaryOrConversationFallback() {
        assertNull(single(lines=listOf("first","second")))
        assertNull(single(body="my reply",prior=true))
        assertNull(single(body="caption",lines=listOf("other")))
        assertEquals(2,trace[history])
        assertEquals(1,trace[conflict])
        assertEquals("senderMissing",noticeFilter(null,11,10,12,"reply",true))
        assertEquals("outside",noticeFilter("person",9,10,12,"Text",true))
        assertFalse(mediaAllowed(10,12,11))
    }

    @Test fun mimeAndSchemeBoundaries() {
        assertFalse(eligibleNoticeImage("file","image/jpeg","Gambar",trace))
        assertFalse(eligibleNoticeImage("content","video/mp4","Image",trace))
        assertFalse(eligibleNoticeImage("content",null,"Caption",trace))
        assertTrue(eligibleNoticeImage("content","application/octet-stream","Gambar",trace))
        assertTrue(eligibleNoticeImage("content",null,"Image",trace))
        assertTrue(eligibleNoticeImage("content","IMAGE/PNG; charset=utf-8","Caption",trace))
        assertEquals(1,trace[badScheme])
        assertEquals(3,trace[mimeMissing])
        assertEquals(1,trace[mimeOther])
        assertEquals(3,trace[imageUri])
    }

    @Test fun onlyCountersSurvive() {
        val state = emptyStructure(100)
        trace.mark(callback)
        single(null,"private","secret")
        eligibleNoticeImage("content",null,"secret",trace)
        trace.record(state,110)
        val next = NoticeTrace()
        next.mark(callback)
        next.mark(accepted)
        next.record(state,120)
        assertEquals(100L,state.getLong("since"))
        assertEquals(120L,state.getLong("at"))
        assertEquals(2,state.getJSONObject("totals").getInt("callback"))
        assertEquals(1,state.getJSONObject("totals").getInt("blockedCategory"))
        assertFalse(state.getJSONObject("last").has("blockedCategory"))
        assertEquals(1,state.getJSONObject("last").getInt("accepted"))
        for (key in listOf("private","secret","content")) assertFalse(state.toString().contains(key))
    }
}

class NotificationSourceTest {
    @Test fun onlyGoogleMessagesIsEligible() {
        assertTrue(acceptsNotification("com.google.android.apps.messaging"))
        for (source in listOf(null, "", "com.whatsapp", "com.whatsapp.w4b",
            "com.google.android.apps.messaging.other"))
            assertFalse(acceptsNotification(source))
    }
}
