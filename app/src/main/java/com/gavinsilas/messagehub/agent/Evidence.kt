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
