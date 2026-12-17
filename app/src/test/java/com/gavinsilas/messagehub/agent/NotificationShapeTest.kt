package com.gavinsilas.messagehub.agent

import com.gavinsilas.messagehub.agent.NoticeSignal.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class NotificationShapeTest {
    private val trace = NoticeTrace()
    private fun single(category: String? = "msg", title: String = "Person", body: String = "",
                       expanded: String = "", lines: List<String> = emptyList(),
                       reply: Boolean = false, prior: Boolean = false) =
        singleNoticeText(category,title,body,expanded,lines,reply,prior,trace)

    private fun detail(t: NoticeTrace) = t.event(100, 0, false).getJSONObject("detail")

    @Test fun missingAndNullHistoryAreNotReplies() {
        assertFalse(blocksReplyHistory(false, null, trace))
        assertFalse(blocksReplyHistory(true, null, trace))
        assertFalse(blocksReplyHistory(true, emptyArray<CharSequence>(), trace))
        assertEquals("Caption", single(body="Caption", prior=blocksReplyHistory(true, null, trace)))
        assertEquals(2,detail(trace).getInt("nullHistory"))
        assertEquals(1,detail(trace).getInt("emptyHistory"))
        assertEquals(0,trace[history])
    }

    @Test fun actualAndMalformedRepliesStillBlockFallback() {
        for (value in listOf(arrayOf("outgoing"), arrayOf<CharSequence>(""), 22, "outgoing", arrayOf(1))) {
            val blocked = blocksReplyHistory(true, value, trace)
            assertTrue(blocked)
            assertNull(single(body="Caption",prior=blocked))
        }
        assertEquals(2,detail(trace).getInt("filledHistory"))
        assertEquals(3,detail(trace).getInt("invalidHistory"))
        assertFalse(detail(trace).toString().contains("outgoing"))
    }

    @Test fun otherCategoryRequiresDirectImageAndSender() {
        fun incoming(title: String = "+62 800-000-000", label: String = "Gambar", reply: Boolean = true,
                     picture: Boolean = false, ongoing: Boolean = false, category: String = "social",
                     groupOrHistory: Boolean = false, expanded: String = "") =
            singleNoticeText(category,title,label,expanded,emptyList(),reply,groupOrHistory,trace,picture,ongoing)
        assertEquals("Gambar",incoming())
        assertEquals("Caption",incoming(label="Caption",picture=true))
        assertNull(incoming(title="",label="Checking messages",expanded="Checking messages"))
        assertNull(incoming(title="Service"))
        assertNull(incoming(reply=false))
        assertNull(incoming(label="Caption"))
        assertNull(incoming(groupOrHistory=true,picture=true))
        assertNull(incoming(ongoing=true))
        assertNull(incoming(category="service"))
        assertNull(incoming(category="status"))
        assertNull(incoming(expanded="different"))
        assertEquals(2,detail(trace).getInt("otherImage"))
    }

    @Test fun followUpBoundariesAndAlreadyProcessedPosts() {
        val window = NoticeFollowUp(10_000,11_000)
        assertFalse(window.eligible("a",9_999,23_000))
        assertFalse(window.eligible("a",23_001,23_000))
        assertTrue(window.eligible("a",10_999,23_000))
        window.accepted("a",10_999)
        assertFalse(window.eligible("a",10_999,23_000))
        assertTrue(window.eligible("a",20_000,23_000))
        assertTrue(window.eligible("b",10_999,23_000))
        assertFalse(window.eligible("a",20_000,20_001+RECHECK_MS))
        assertFalse(NoticeFollowUp(100,11_000).eligible("a",8_999,23_000))
    }

    @Test fun filteredCallbackAndMissingPictureGetOneMoreChance() {
        trace.mark(categoryOther)
        trace.mark(history)
        assertTrue(needsFollowUp(trace))
        trace.mark(accepted)
        assertFalse(needsFollowUp(trace))
        trace.mark(hint)
        assertTrue(needsFollowUp(trace))
        trace.mark(attachment)
        assertFalse(needsFollowUp(trace))
    }

    @Test fun originalPilotShapeDoesNotBecomeAnIncomingMessageByRemovingHistory() {
        val prior = blocksReplyHistory(true,null,trace)
        trace.mark(categoryOther)
        assertNull(single("other","","text","text",prior=prior))
        assertEquals(1,trace[blockedCategory])
        assertTrue(needsFollowUp(trace))
        assertEquals(0,trace[accepted])
    }

    @Test fun priorServerRetryKeepsDeviceReceiptAndLegacyTrace() {
        trace.note("entryImage")
        trace.note("nullHistory")
        trace.note("tel")
        val capture = JSONObject().put("recent",org.json.JSONArray().put(trace.event(100,0,false)))
            .put("followUp",JSONObject().put("at",101).put("found",1))
        val beat = JSONObject().put("capture",capture).put("refreshMode","report").put("receipt",JSONObject())
        assertTrue(stripNoticeDetails(beat))
        assertFalse(stripNoticeDetails(beat))
        assertTrue(beat.has("receipt"))
        assertFalse(capture.has("followUp"))
        assertEquals(1,detail(trace).length())
        assertEquals(1,detail(trace).getInt("tel"))
    }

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
