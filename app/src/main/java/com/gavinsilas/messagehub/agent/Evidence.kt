package com.gavinsilas.messagehub.agent

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

data class ImagePart(val id: Long, val mime: String, val order: Int)
data class FileProof(val size: Long, val sha256: String)

fun copyAndHash(input: InputStream, output: OutputStream? = null, maxBytes: Long = Long.MAX_VALUE): FileProof {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var size = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        if (size + n > maxBytes) throw java.io.IOException("large")
        output?.write(buffer, 0, n)
        hash.update(buffer, 0, n)
        size += n
    }
    require(size > 0) { "文件为空" }
    return FileProof(size, hash.digest().joinToString("") { "%02x".format(it) })
}

fun Sample.observed(sims: List<Sim>, at: Long, live: Boolean): Sample {
    val direct = fields["slotIndex"]?.toIntOrNull()?.takeIf { it >= 0 }
    val line = sims.singleOrNull { it.id == sub && it.id in 0 until Int.MAX_VALUE }
        ?.takeIf { it.slot >= 0 && sims.count { s -> s.slot == it.slot } == 1 }
    val status = when {
        line == null && direct != null -> "广播 SIM${direct + 1} · 订阅待核实"
        line == null -> "无唯一订阅 · 待核实"
        direct != null && line.slot != direct -> "广播与订阅冲突 · 待核实"
        else -> (if (live) "事件时" else "读取时") + " SIM${line.slot + 1} · 号码待核实"
    }
    return copy(fields = fields + buildMap {
        put("observedAt", at.toString())
        put("snapshotType", if (live) "event" else "read")
        put("subscriptions", sims.joinToString(",") { "${it.id}:${it.slot}" })
        put("slotEvidence", status)
        put("protocolEvidence", if (kind.startsWith("SMS")) "SMS" else "待原应用核实")
        if (line != null && (direct == null || direct == line.slot) && line.number.isNotBlank())
            put("numberCandidate", line.number)
    })
}

fun recipientEvidence(to: List<String>, copies: Int): Map<String, String> {
    val address = to.singleOrNull()?.trim()?.removeSuffix("/TYPE=PLMN")
    val single = copies == 0 && address != null && address.matches(Regex("[+]?[0-9]{5,15}"))
    return buildMap {
        put("recipientStatus", when {
            copies > 0 || to.size > 1 -> "多地址或抄送"
            single -> "单地址 · 仅供交叉核对"
            else -> "缺失或占位"
        })
        if (single) put("recipientAddress", address!!)
    }
}

fun expiredPreviews(newestFirst: List<Pair<Long, Long>>, limit: Long): List<Long> {
    var bytes = 0L
    return newestFirst.mapNotNull { (id, size) ->
        bytes += size
        id.takeIf { bytes > limit }
    }
}
