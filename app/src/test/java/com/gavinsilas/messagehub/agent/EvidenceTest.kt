package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class EvidenceTest {
    private val sims = listOf(Sim(11, 0, "", "1234567"), Sim(12, 1, "", "7654321"))
    private val event = Sample("SMS 广播", 1, "sender", "hello", 11, mapOf("slotIndex" to "0"))

    @Test fun radioEvidenceSeparatesConflictAndTime() {
        val normal = event.observed(sims, 5, true)
        assertEquals("1234567", normal.fields["numberCandidate"])
        assertTrue(normal.fields.getValue("slotEvidence").startsWith("事件时 SIM1"))
        for (id in listOf(null, 12, -1, Int.MAX_VALUE, 50))
            assertNull(event.copy(sub = id).observed(sims, 6, true).fields["numberCandidate"])
        assertNull(event.observed(sims + sims.first(), 5, true).fields["numberCandidate"])
        assertEquals("read", event.observed(sims, 7, false).fields["snapshotType"])
        assertFalse(report(sims, listOf(normal), 35).contains("1234567"))
    }

    @Test fun onlySingleRecipientIsUseful() {
        assertEquals("+1234567", recipientEvidence(listOf("+1234567/TYPE=PLMN"), 0)["recipientAddress"])
        assertNull(recipientEvidence(listOf("insert-address-token"), 0)["recipientAddress"])
        assertNull(recipientEvidence(listOf("+1234567"), 1)["recipientAddress"])
        assertNull(recipientEvidence(listOf("1234567", "7654321"), 0)["recipientAddress"])
    }

    @Test fun byteCopyAndRetention() {
        val output = ByteArrayOutputStream()
        val proof = copyAndHash("abc".byteInputStream(), output)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", proof.sha256)
        assertEquals("abc", output.toString())
        assertEquals(3L, proof.size)
        assertEquals(listOf(2L, 1L), expiredPreviews(listOf(3L to 5L, 2L to 5L, 1L to 1L), 6))
    }
}
