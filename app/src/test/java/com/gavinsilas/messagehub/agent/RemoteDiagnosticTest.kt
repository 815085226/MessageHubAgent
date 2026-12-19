package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test

class RemoteDiagnosticTest {
    private val id = "a".repeat(32)
    @Test fun onlyCountersNotLogsOrCode() {
        val t = LinkTest()
        assertTrue(t.beginRemote(id,"Test1",100,500))
        assertTrue(t.matches("https://ln.run/Test1",101))
        t.event(101,"private text Test1",callback=true, hit=true,signal=DiagnosticCount.sender,media=true)
        t.event(102,"private",signal=DiagnosticCount.queued)
        val data=diagnosticBody("ready",id,t.result.value,103)
        assertEquals("running",data.getString("state"))
        for (key in listOf("callbacks","hits","sender","media","queued"))
            assertEquals(1,data.getJSONObject("counts").getInt(key))
        assertFalse(data.toString().contains("private"))
        assertFalse(data.toString().contains("Test1"))
        assertEquals("done",diagnosticBody("ready",id,t.result.value,600).getString("state"))
        assertFalse(t.matches("ln.run/Test1",600))
    }

    @Test fun stopAndDisableAreFinal() {
        val t=LinkTest()
        assertFalse(t.beginRemote(id,"Test1",100,TEST_WINDOW+1))
        assertTrue(t.beginRemote(id,"Test1",100,900))
        t.event(101,"hit",callback=true)
        val disabled=diagnosticBody("disabled",id,t.result.value,102)
        assertEquals("stopped",disabled.getString("state"))
        assertEquals(0,disabled.getJSONObject("counts").length())
        t.stopRemote(103)
        assertEquals("stopped",diagnosticBody("ready",id,t.result.value,104).getString("state"))
        assertFalse(t.matches("ln.run/Test1",104))
    }

    @Test fun localAndRemoteAreIsolated() {
        val t=LinkTest()
        t.start("Local",100)
        assertFalse(t.beginRemote(id,"Test1",102,500))
        t.stopRemote(103)
        assertTrue(t.matches("ln.run/Local",104))
        assertFalse(diagnosticBody("busy",null,t.result.value,105).has("counts"))
        t.clear()
        assertTrue(t.beginRemote(id,"Test1",106,500))
        t.start("Local",110)
        assertTrue(t.matches("ln.run/Test1",111))
        assertFalse(t.beginRemote(id,"Other",120,500))
        t.clear()
        assertEquals("stopped",diagnosticBody("ready",id,t.result.value,123).getString("state"))
    }
}
