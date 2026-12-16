package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CaptureHealthTest {
    private val now = 1_797_400_000_000L

    @Test fun secondsMustAgreeWithPostAndPassAuthorization() {
        val seconds = now/1000
        assertEquals(now, entryTime(seconds,now,now))
        assertEquals(seconds, entryTime(seconds,now+120001,now+120001))
        assertEquals(seconds, entryTime(seconds,now-1,now))
        assertEquals(0L, entryTime(0,now,now))
        assertEquals(now+2000, entryTime(now+2000,now,now))
        val time = entryTime(seconds,now+1,now+1)
        assertFalse(mediaAllowed(now-10000,now+1,time))
        assertEquals("outside",noticeFilter("agent",time,now+1,now+1,"photo",true))
    }

    @Test fun neverInferSenderFromConversationOrSelf() {
        assertEquals("+6212345678", entrySender(null,"tel:+62-12345678",null))
        assertEquals("A",entrySender("A","tel:12345678",null))
        assertNull(entrySender("",null,null))
        assertNull(entrySender(null,"tel:12345678?x=1",null))
        assertNull(entrySender(null,"content://private",null))
        assertNull(entrySender("Me","tel:+62-12345678","tel:6212345678"))
    }

    @Test fun scanIsBoundedToAuthorizedRecentMessages() {
        assertFalse(recentPost(now,0,now))
        assertFalse(recentPost(now-1,now,now))
        assertFalse(recentPost(now+1,now,now))
        assertFalse(recentPost(now-RECHECK_MS-1,1,now))
        assertTrue(recentPost(now-RECHECK_MS,1,now))
        val first = noticeEntry("id",now,"sender","body",now,now)!!
        val replay = noticeEntry("id",now,"sender","body",now,now+100)!!
        assertEquals(first.getString("key"),replay.getString("key"))
    }

    @Test fun refreshAndUpgradePreserveStartButLossOfAuthorityClears() {
        fun state(on: Boolean=true, revoked: Boolean=false, consent: Boolean=true,
                  read: Boolean=true, owner: String="A", asset: String="A") =
            scopeState(on,revoked,consent,read,owner,asset)
        assertTrue(keepEpoch(state(owner=""),""))
        assertTrue(keepEpoch(state(),"A"))
        assertTrue(keepEpoch(state(asset=""),"A"))
        assertFalse(keepEpoch(state(asset="",owner=""),""))
        assertEquals("changed",state(asset="B"))
        assertEquals("revoked",state(on=false,revoked=true))
        for (cause in listOf(state(on=false),state(revoked=true),state(consent=false),
            state(read=false,asset=""),state(asset="B"))) assertFalse(keepEpoch(cause,"A"))
    }

    @Test fun historyIsBoundedAndContainsNoMessageFields() {
        var rows: String? = null
        val trace = NoticeTrace()
        trace.mark(NoticeSignal.noSender)
        trace.note("before")
        repeat(35) { rows = appendRecent(rows,trace.event(now+it,0,true),24) }
        val result = JSONArray(rows)
        assertEquals(24,result.length())
        val row = result.getJSONObject(0)
        assertEquals(now+11,row.getLong("at"))
        assertEquals(1,row.getJSONObject("signals").getInt("noSender"))
        assertEquals(1,row.getJSONObject("detail").getInt("before"))
        assertEquals(setOf("at","added","recheck","detail","signals"),row.keys().asSequence().toSet())
        assertEquals(8,JSONArray(appendRecent(rows,JSONObject(),8)).length())
    }

    @Test fun refreshDoesNotAdvanceCursorOrReopenPausedWindow() {
        val before = now-100_000
        assertEquals(before,nextEpoch("active","",before,now))
        assertEquals(before,nextEpoch("active","A",before,now))
        assertEquals(before,nextEpoch("waiting","A",before,now))
        assertEquals(now,nextEpoch("changed","A",before,now))
        for (state in listOf("pause","revoked","permission","consent")) {
            val paused = nextEpoch(state,"A",before,now)
            assertEquals(0L,paused)
            assertEquals(now,nextEpoch("active","A",paused,now))
        }
    }

    @Test fun nativeMediaNeverCrossesEntries() {
        assertTrue(sameEntry(now,"Photo","A",now,"Photo","A"))
        assertFalse(sameEntry(now,"Photo","A",now-1,"Photo","A"))
        assertFalse(sameEntry(now,"Photo","A",now,"Photo","B"))
        assertFalse(sameEntry(now,"Photo","A",now,"hello","A"))
        assertFalse(sameEntry(now,"Photo",null,now,"Photo",null))
        val trace = NoticeTrace().apply { channel=3; interruption=false }
        val event = trace.event(now,0,false)
        assertEquals(3,event.getInt("channel"))
        assertFalse(event.getBoolean("interruption"))
    }
}
