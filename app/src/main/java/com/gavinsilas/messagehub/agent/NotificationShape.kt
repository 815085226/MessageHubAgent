package com.gavinsilas.messagehub.agent

import com.gavinsilas.messagehub.agent.NoticeSignal.*
import org.json.JSONObject

// The schema contains only fixed counters. Never encode bundle values or identifiers.
internal enum class NoticeSignal {
    callback, summary, categoryMessage, categoryMissing, categoryOther, hasTitle,
    hasText, bigText, oneLine, multiLine, style, emptyStyle,
    badStyle, nativeStyle, picture, pictureIcon, pictureEmpty, fallback,
    blockedCategory, history, conflict, noSender, oldTime, noBody,
    hint, noMedia, rawUri, badScheme, noConsent, mimeMissing,
    mimeOther, imageUri, noPreviewTarget, attachment, preview, unreadable,
    limited, accepted, exception,
    multiple, replyHistory, groupChat, unparsed, noReplyAction, nonNumeric
}

internal class NoticeTrace {
    // Local test only. Excluded from event() and record().
    var testHit = false
    var storageOrigin: String? = null
    var testCount = DiagnosticCount.parse
    private val counts = mutableMapOf<NoticeSignal, Int>()
    fun mark(signal: NoticeSignal) { counts[signal] = (counts[signal] ?: 0) + 1 }
    private val detail = JSONObject()
    var channel: Int? = null
    var interruption: Boolean? = null
    fun note(key: String) { detail.put(key, detail.optInt(key) + 1) }
    fun event(at: Long, added: Int, recheck: Boolean) = JSONObject()
        .put("at", at).put("added", added).put("recheck", recheck).put("detail", detail)
        .put("signals", JSONObject(counts.mapKeys { it.key.name }))
        .put("channel", channel).put("interruption", interruption)

    fun record(target: JSONObject, at: Long) {
        val total = target.getJSONObject("totals")
        val last = JSONObject()
        for ((signal,value) in counts) {
            last.put(signal.name,value)
            total.put(signal.name,total.optLong(signal.name)+value)
        }
        target.put("last",last).put("at",at)
    }
    operator fun get(signal: NoticeSignal) = counts[signal] ?: 0
}

internal fun emptyStructure(at: Long) = JSONObject().put("since",at)
    .put("totals",JSONObject()).put("last",JSONObject()).put("at",0)

// Only a null value or an empty CharSequence[] can be ignored. Never read reply text.
internal fun blocksReplyHistory(present: Boolean, value: Any?, trace: NoticeTrace): Boolean {
    if (!present) return false
    val state = when {
        value == null -> "nullHistory"
        value !is Array<*> || !value.isArrayOf<CharSequence>() -> "invalidHistory"
        value.isEmpty() -> "emptyHistory"
        else -> "filledHistory"
    }
    trace.note(state)
    return state == "invalidHistory" || state == "filledHistory"
}

internal fun numericTitle(title: String?) =
    title.orEmpty().filterNot { it in " ()-" }.matches(Regex("[+]?[0-9]{6,15}"))

// Keep service/status notices out even if their text happens to be an image label.
private val backgroundCategories = setOf("service", "status", "progress", "sys", "err", "transport", "promo", "call")

// A notification that has no category needs both a reply action and a numeric sender.
// Never substitute the conversation title for the author of a style message.
internal fun singleNoticeText(category: String?, title: String?, text: String, expanded: String,
                              lines: List<String>, replyAction: Boolean, hasHistory: Boolean,
                              trace: NoticeTrace, picture: Boolean = false, ongoing: Boolean = false): String? {
    fun reject(reason: NoticeSignal): String? { trace.mark(reason); return null }
    if (hasHistory || lines.size > 1) return reject(history)
    val missing = category.isNullOrBlank()
    val other = !missing && category != "msg"
    if (missing || other) {
        val numeric = numericTitle(title)
        if (!replyAction) trace.mark(noReplyAction)
        if (!numeric) trace.mark(nonNumeric)
        if (!replyAction || !numeric || ongoing || category in backgroundCategories) return reject(blockedCategory)
    }
    val line = lines.singleOrNull().orEmpty()
    if (text.isNotBlank() && expanded.isNotBlank() && text.trim()!=expanded.trim() &&
        (missing || other || lines.isNotEmpty())) return reject(conflict)
    val body = text.ifBlank { expanded.ifBlank { line } }
    if (line.isNotBlank() && line.trim()!=body.trim()) return reject(conflict)
    if (other) {
        if (!picture && !isImageHint(body)) return reject(blockedCategory)
        trace.note("otherImage")
    }
    return body
}

// A missed callback can be followed by a usable posted message. Do not replay the
// same successfully handled post, or reuse any notification from before consent.
internal class NoticeFollowUp(val epoch: Long, private val triggered: Long) {
    private val handled = mutableMapOf<String, Long>()
    fun accepted(key: String, post: Long) { handled[key] = post }
    fun eligible(key: String, post: Long, now: Long) =
        recentPost(post, epoch, now) && post >= triggered - 2_000 && handled[key] != post
}

internal fun needsFollowUp(trace: NoticeTrace): Boolean {
    if (trace[attachment] > 0 || trace[preview] > 0) return false
    if (trace[accepted] > 0) return trace[hint] > 0 || trace[rawUri] > 0 || trace[picture] > 0 || trace[pictureIcon] > 0
    return trace[summary] > 0 || trace[blockedCategory] > 0 || trace[history] > 0 ||
        trace[noSender] > 0 || trace[exception] > 0 || trace[unreadable] > 0
}

internal fun eligibleNoticeImage(scheme: String?, type: String?, body: String, trace: NoticeTrace): Boolean {
    if (scheme!="content") { trace.mark(badScheme); return false }
    val mime = type.orEmpty().substringBefore(';').trim().lowercase()
    if (mime.isEmpty() || mime=="application/octet-stream") {
        trace.mark(mimeMissing)
        // For an explicit image hint, the private cache verifies image headers before accepting bytes.
        if (!isImageHint(body)) return false
    } else if (!mime.startsWith("image/")) {
        trace.mark(mimeOther)
        return false
    }
    trace.mark(imageUri)
    return true
}

internal fun acceptsNotification(packageName: String?) =
    packageName == "com.google.android.apps.messaging"
