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

// A notification that has no category needs both a reply action and a numeric sender.
// Never substitute the conversation title for the author of a style message.
internal fun singleNoticeText(category: String?, title: String?, text: String, expanded: String,
                              lines: List<String>, replyAction: Boolean, hasHistory: Boolean,
                              trace: NoticeTrace): String? {
    fun reject(reason: NoticeSignal): String? { trace.mark(reason); return null }
    if (hasHistory || lines.size > 1) return reject(history)
    val missing = category.isNullOrBlank()
    if (missing) {
        val number = title.orEmpty().filterNot { it in " ()-" }
        val numeric = number.matches(Regex("[+]?[0-9]{6,15}"))
        if (!replyAction) trace.mark(noReplyAction)
        if (!numeric) trace.mark(nonNumeric)
        if (!replyAction || !numeric) return reject(blockedCategory)
    } else if (category!="msg") return reject(blockedCategory)
    val line = lines.singleOrNull().orEmpty()
    if (text.isNotBlank() && expanded.isNotBlank() && text.trim()!=expanded.trim() &&
        (missing || lines.isNotEmpty())) return reject(conflict)
    val body = text.ifBlank { expanded.ifBlank { line } }
    if (line.isNotBlank() && line.trim()!=body.trim()) return reject(conflict)
    return body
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
