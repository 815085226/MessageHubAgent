package com.gavinsilas.messagehub.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ManagementTest {
    private val key = "c".repeat(32)
    private fun message(kind: String) = JSONObject().put("refreshV1", true)
        .put("refresh", JSONObject().put("id",key).put("kind",kind))

    @Test fun fixedChecksOnlyWhenEnabled() {
        for (kind in RefreshKind.entries) {
            val job = requestedRefresh(message(kind.name), true)!!
            assertEquals(kind, job.kind)
            assertEquals(key, job.receipt("ok").getString("id"))
            assertNull(requestedRefresh(message(kind.name),false))
        }
        assertNull(requestedRefresh(message("enable"),true))
        assertNull(requestedRefresh(JSONObject(),true))
        assertNull(requestedRefresh(message("sync").put("refreshV1",false),true))
        assertNull(requestedRefresh(message("sync").apply { getJSONObject("refresh").put("id","bad") },true))
    }

    @Test fun checksDoNotStartExtraMessageScans() {
        for (kind in RefreshKind.entries) {
            assertEquals(kind == RefreshKind.sync, shouldScan(true,kind))
            assertTrue(shouldScan(false,kind))
        }
        assertFalse(shouldScan(true,null))
        assertTrue(shouldScan(false,null))
    }

    private val beat = JSONObject().put("smsSync","on").put("richSync","on").put("sims",2)
    private fun result(kind: RefreshKind = RefreshKind.sync, retry: Boolean = false) =
        refreshOutcome(kind,beat,retry,true,true,false)

    @Test fun reportSyncLimitsTruthfully() {
        assertEquals("ok",result())
        assertEquals("pending",result(retry=true))
        beat.put("autoPending",2)
        assertEquals("pending",result())
        beat.put("autoError","err")
        assertEquals("failed",result())
        beat.put("wifiWait",true)
        assertEquals("wifi",result())
        beat.put("richSync","permission")
        assertEquals("limited",result())
    }

    @Test fun inspectionDoesNotClaimAnUpdateWasInstalled() {
        assertEquals("latest",result(RefreshKind.update))
        beat.put("upgrade",JSONObject().put("state","待系统确认"))
        assertEquals("approval",result(RefreshKind.update))
        assertEquals("ok",result(RefreshKind.check))
        assertEquals("ok",result(RefreshKind.inspect))
        beat.put("sims",0)
        assertEquals("missing",result(RefreshKind.inspect))
    }
}
