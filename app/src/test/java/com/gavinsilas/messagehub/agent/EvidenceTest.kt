package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class EvidenceTest {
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
