package com.gavinsilas.messagehub.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ComparisonTest {
    private val sims = listOf(Sim(2,0,"Telkomsel",""), Sim(1,1,"Telkomsel",""))
    private val part = ImagePart(5,"image/png",0)
    private val row = Sample("MMS 收件箱",1000,"sender","text",1,mapOf("id" to "17"),listOf(part))

    @Test fun countsBothSlotsAndKeepsUnknownSeparate() {
        val text = row.copy(parts=emptyList(),sub=2)
        val missing = text.copy(body="",fields=mapOf("partsUnavailable" to "1"))
        val other = text.copy(fields=mapOf("otherMedia" to "1"))
        val lines = storageLines(listOf(row,row.copy(sub=null),text,missing,other,text.copy(body="")),sims)
        val first = lines.getJSONObject(0)
        assertEquals(4,first.getInt("rows"))
        for (key in listOf("textOnly","unavailable","other","empty")) assertEquals(1,first.getInt(key))
        assertEquals(1,lines.getJSONObject(1).getInt("imageRows"))
        assertFalse(lines.getJSONObject(2).has("slot"))
        assertEquals(2,storageLines(emptyList(),sims).length())
        assertEquals(0,storageLines(emptyList(),sims).getJSONObject(1).getInt("rows"))
        assertFalse(storageLines(listOf(row),sims+sims.last()).getJSONObject(1).has("slot"))
    }

    @Test fun compareIdsWithinParentAndWindowOnly() {
        val counts = partCounts(mapOf(17L to row,18L to row.copy(parts=emptyList())),
            setOf(18L to 5L,19L to 6L))
        for (key in listOf("onlyInbox","onlyIndex","imageParts")) assertEquals(1,counts.getInt(key))
        assertFalse(counts.toString().contains("sender"))
        assertFalse(mmsEntry(row,sims,500,2000)!!.has("profile"))
    }

    @Test fun allowlistedShapesOnly() {
        val unknown = mapOf("android.text" to "private","bad_key" to 1,"phoneId" to 1,
            "recipientAddress" to "+628123456789","android.subText" to "\u200f1 • Telkomsel")
        val shapes = simStructure(sims,unknown::get)
        assertEquals(3,shapes.length())
        for (s in listOf("Telkomsel","private","bad_key","628","android.text")) assertFalse(shapes.toString().contains(s))
        assertEquals("[\"numbered\",\"bidi\",\"divider\"]",shapes.getJSONArray("android.subText").toString())
        assertEquals(0,simClues({sims},mapOf("phoneId" to 1,"sim_id" to 2)::get).length())
    }

    @Test fun exactCarrierFormsOnly() {
        fun route(label:String): JSONObject {
            val meta = simClues({sims},mapOf("android.subText" to label)::get)
            return noticeRoute(JSONObject().put("message",JSONObject()).put("notification",meta),"pair",sims)
        }
        for (label in listOf("Telkomsel (SIM 2)","SIM 2 · Telkomsel","2 | Telkomsel")) {
            val line = route(label)
            assertEquals(1,line.getInt("slot"))
            assertEquals(1,line.getInt("sub"))
        }
        for (label in listOf("Telkomsel","2","SIM 2 · Other","SIM 2 or SIM 1","1: Telkomsel (SIM 2)"))
            assertFalse(route(label).has("slot"))
    }

    @Test fun rollbackPreservesExistingDiagnosticsAndReceipt() {
        val beat = JSONObject("""{"receipt":{},"capture":{"google":{"post":true,"environment":{}}},
            "images":{"storage":{"scan":{"empty":2,"profile":{}}}}}""")
        assertTrue(stripStorageDetails(beat))
        assertFalse(stripStorageDetails(beat))
        for (s in listOf("post","empty","receipt")) assertTrue(beat.toString().contains(s))
        val entries = JSONArray("""[{"simProbe":{"structure":{},"route":{}},"media":"attachment"}]""")
        var calls=0
        postObservations(entries) { json ->
            if (calls++ == 0) throw SyncHttpError(422)
            assertTrue(json.contains("route") && json.contains("attachment") && !json.contains("structure"))
            JSONObject()
        }
        assertEquals(2,calls)
    }
}
