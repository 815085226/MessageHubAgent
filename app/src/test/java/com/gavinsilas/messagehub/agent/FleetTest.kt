package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test

class FleetTest {
    @Test fun slotPayloadContainsNoNumberOrCarrier() {
        val a = Sim(11,0,"Example","15550001234")
        val b = Sim(12,1,"Carrier","15550005678")
        assertEquals("""{"0":11,"1":12}""",radioSlots(listOf(b,a)))
        assertNull(radioSlots(listOf(a,a.copy(slot=1))))
        assertNull(radioSlots(listOf(a,b.copy(slot=0))))
        assertNull(radioSlots(listOf(a.copy(id=Int.MAX_VALUE))))
        assertEquals("{}", radioSlots(emptyList()))
    }

    @Test(expected = java.io.IOException::class)
    fun rejectOversizedFile() {
        copyAndHash("abc".byteInputStream(), maxBytes = 2)
    }

    @Test fun storageThresholds() {
        assertTrue(capacityHint(79,100).isEmpty())
        assertTrue(capacityHint(80,100).contains("80%"))
        assertTrue(capacityHint(100,100).contains("上限"))
    }
}
