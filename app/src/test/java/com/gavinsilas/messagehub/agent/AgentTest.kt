package com.gavinsilas.messagehub.agent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentTest {
    @Test fun signatureBindsPathInstallTimeAndBytes() {
        val expected = "/api/agent/beat\nabc\n100\nnonce\nhash"
        assertEquals(expected, signedData("/api/agent/beat","abc",100,"nonce","hash").decodeToString())
    }

    @Test fun thumbnailOrPartialReceiptCannotReleaseAFile() {
        val proof = FileProof(10,"1234")
        val reply = JSONObject().put("event","ev").put("part",5).put("size",10).put("sha256","1234")
        assertTrue(validReceipt(reply,"ev","5",proof))
        assertFalse(validReceipt(reply,"ev","6",proof))
        assertFalse(validReceipt(reply,"wrong","5",proof))
        assertFalse(validReceipt(reply,"ev","5",proof.copy(size = 8)))
        assertFalse(validReceipt(reply,"ev","5",proof.copy(sha256 = "4321")))
        assertFalse(validReceipt(JSONObject().put("id",1),"ev","5",proof))
    }
}
