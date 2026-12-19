package com.gavinsilas.messagehub.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val TEST_WINDOW = 15 * 60_000L

internal fun testCode(input: String): String? = Regex(
    """(?:(?:https?://)?ln\.run/)?([A-Za-z0-9_-]{4,64})/?(?:[?#].*)?"""
).matchEntire(input.trim())?.groupValues?.get(1)

internal enum class DiagnosticCount {
    summary, category, history, conflict, sender, timing, stale, parse, error, media, parsed,
    queued, duplicate, noticeAck, mms, mmsImage, mmsAck
}

internal data class TestResult(
    val start: Long, val end: Long, val callbacks: Int = 0, val hits: Int = 0,
    val checks: Int = 0, val gaps: Int = 0, val log: List<String> = emptyList(),
    val remoteId: String? = null, val cancelled: Boolean = false,
    val counts: Map<DiagnosticCount,Int> = emptyMap()
)

// Local, opt-in and process scoped. Never put test data in the heartbeat or the outbox.
internal class LinkTest {
    private val current = MutableStateFlow<TestResult?>(null)
    val result = current.asStateFlow()
    private var pattern: Regex? = null
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

    @Synchronized fun beginRemote(id: String, code: String, now: Long, remaining: Long): Boolean {
        if (remaining !in 1..TEST_WINDOW || (current.value?.end ?: 0)>now) return false
        begin(TestResult(now,now+remaining,remoteId=id),code)
        return true
    }

    @Synchronized fun stopRemote(now: Long) {
        if (current.value?.remoteId != null) stop(now)
    }

    @Synchronized fun start(code: String, now: Long) {
        if ((current.value?.end ?: 0)>now && current.value?.remoteId != null) return
        begin(TestResult(now,now+TEST_WINDOW),code)
    }

    private fun begin(r: TestResult, code: String) {
        pattern = Regex("""(?<![A-Za-z0-9_.-])(?i:ln\.run)/${Regex.escape(code)}(?![A-Za-z0-9_-])""")
        current.value = r
    }

    @Synchronized fun clear() {
        pattern = null
        current.value = null
    }

    @Synchronized fun stop(now: Long) {
        pattern = null
        current.value = current.value?.let { it.copy(end = minOf(now,it.end),cancelled=it.cancelled || now < it.end) }
    }

    @Synchronized fun matches(text: String?, at: Long): Boolean {
        val r = current.value ?: return false
        if (at >= r.end) pattern = null
        return at in r.start until r.end && text != null && pattern?.containsMatchIn(text) == true
    }

    @Synchronized fun event(at: Long, message: String, callback: Boolean = false,
                            hit: Boolean = false, check: Boolean = false, gap: Boolean = false,
                            signal: DiagnosticCount? = null, media: Boolean = false, mmsImage: Boolean = false) {
        val r = current.value ?: return
        if (pattern == null || at !in r.start until r.end) return
        val line = clock.format(Instant.ofEpochMilli(at)) + "  " + message
        val log = if (message.isEmpty()) r.log else (listOf(line)+r.log).toMutableList().apply {
            if (size > 30) {
                val discard = indexOfLast { it.contains("  未命中") }
                removeAt(if (discard < 0) lastIndex else discard)
            }
        }
        val counts = r.counts.toMutableMap()
        fun add(key: DiagnosticCount) { counts[key] = (counts[key] ?: 0) + 1 }
        signal?.let { add(it) }
        if (media) add(DiagnosticCount.media)
        if (mmsImage) add(DiagnosticCount.mmsImage)
        current.value = r.copy(counts=counts,callbacks=r.callbacks + if (callback) 1 else 0,
            hits=r.hits + if (hit) 1 else 0, checks=r.checks + if (check) 1 else 0,
            gaps=r.gaps + if (gap) 1 else 0,
            log=log)
    }
}

internal val linkTest = LinkTest()
