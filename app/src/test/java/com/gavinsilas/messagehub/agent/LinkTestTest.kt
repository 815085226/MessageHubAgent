package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test

class LinkTestTest {
    @Test fun uniquePath() {
        val t = LinkTest()
        assertEquals("Ab_C-9", testCode(" https://ln.run/Ab_C-9?x=2 "))
        assertNull(testCode("https://other.com/Ab_C-9"))
        assertNull(testCode("abc"))
        t.start("Ab_C-9",100)
        assertTrue(t.matches("图片 https://LN.RUN/Ab_C-9。",100))
        assertFalse(t.matches("ln.run/ab_C-9",100))
        assertFalse(t.matches("ln.run/Ab_C-91",100))
        assertFalse(t.matches("ln.run/Ab_C-9",99))
        assertFalse(t.matches("ln.run/Ab_C-9",100+TEST_WINDOW))
    }

    @Test fun countersAndLifetime() {
        val t = LinkTest()
        t.start("Test",100)
        t.event(100,"",callback=true)
        t.event(101,"filtered",callback=true,hit=true)
        t.event(102,"found",check=true)
        t.event(103,"offline",gap=true)
        val r=t.result.value!!
        assertEquals(listOf(2,1,1,1),listOf(r.callbacks,r.hits,r.checks,r.gaps))
        repeat(40) { t.event(104,"hit") }
        assertEquals(30,t.result.value!!.log.size)
        t.stop(120)
        assertFalse(t.matches("ln.run/Test",119))
        t.clear()
        assertNull(t.result.value)
    }
}
