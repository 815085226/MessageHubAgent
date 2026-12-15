package com.gavinsilas.messagehub.agent

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NoticeMediaTest {
    @Test fun latestOfConsentAndEpoch() {
        assertFalse(mediaAllowed(0,5,10))
        assertFalse(mediaAllowed(5,0,10))
        assertFalse(mediaAllowed(10,20,19))
        assertFalse(mediaAllowed(20,10,19))
        assertTrue(mediaAllowed(20,10,20))
    }

    @Test fun filterBeforeAccessToMedia() {
        assertEquals("outside",noticeFilter("A",50,100,200,"caption",true))
        assertEquals("outside",noticeFilter("A",201,100,200,"caption",true))
        assertEquals("senderMissing",noticeFilter(null,150,100,200,"reply",true))
        assertEquals("empty",noticeFilter("A",150,100,200," ",false))
        assertNull(noticeFilter("A",150,100,200,"",true))
        assertNull(noticeFilter("A",150,100,200,"caption",false))
    }

    @Test fun localizedHintsAreExact() {
        for (body in listOf(" Foto ","MENGIRIM GAMBAR","Photo","图片")) assertTrue(isImageHint(body))
        assertFalse(isImageHint("Photo album"))
        assertFalse(isImageHint("an unrelated message"))
    }

    @Test fun neverGuessTheMessageOfABigPicture() {
        val main=Triple(150L,"A","Summer")
        val hint=Triple(150L,"A","Foto")
        assertEquals(0,previewIndex(listOf(main)))
        assertEquals(1,previewIndex(listOf(main,hint)))
        assertEquals(-1,previewIndex(listOf(main,main)))
        assertEquals(-1,previewIndex(listOf(main,hint.copy(first=149L))))
        assertEquals(-1,previewIndex(listOf(main,hint.copy(second="B"))))
        assertEquals(-1,previewIndex(listOf(main,hint,hint)))
    }

    @Test fun cacheExpiryDoesNotDropCaptionOrCreateAReceipt() {
        val item=noticeEntry("private",120,"A","Caption",100,140)!!
        val id=item.getString("key")
        item.put("media","attachment").put("mime","image/png")
        assertEquals("1",noticePart("attachment"))
        assertEquals("2",noticePart("preview"))
        markExpired(item)
        assertEquals(id,item.getString("key"))
        assertEquals("Caption",item.getString("body"))
        assertFalse(item.has("mime"))
        assertNull(noticePart(item.getString("media")))
        assertFalse(item.toString().contains("private"))
    }

    @Test fun limitedCopyAndDistinctProofs() {
        val input=ByteArray(257) { it.toByte() }
        val out=ByteArrayOutputStream()
        val proof=copyAndHash(input.inputStream(),out,257)
        assertArrayEquals(input,out.toByteArray())
        assertThrows(IOException::class.java) { copyAndHash(input.inputStream(),out,256) }
        val response=JSONObject().put("sha256",proof.sha256).put("size",proof.size)
            .put("event","first").put("part","1")
        assertTrue(validReceipt(response,"first","1",proof))
        assertFalse(validReceipt(response,"first","2",proof))
        assertFalse(validReceipt(response,"second","1",proof))
    }
}
