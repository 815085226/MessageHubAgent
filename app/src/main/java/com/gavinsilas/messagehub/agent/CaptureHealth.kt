package com.gavinsilas.messagehub.agent

import android.Manifest.permission
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.telephony.SubscriptionManager
import org.json.JSONArray
import org.json.JSONObject

private const val GOOGLE = "com.google.android.apps.messaging"
internal const val RECHECK_MS = 15 * 60_000L

// Only public OS state for the named app. Missing, unsupported and denied are distinct.
@Suppress("DEPRECATION")
internal fun Context.googleHealth(sims: List<Sim>): JSONObject {
    val out = JSONObject()
    val power = getSystemService(PowerManager::class.java)
    fun unrestricted(pkg: String) = runCatching { power?.isIgnoringBatteryOptimizations(pkg) }.getOrNull()
    out.put("agentExempt", unrestricted(packageName))
    val info = runCatching { packageManager.getPackageInfo(GOOGLE, PackageManager.GET_PERMISSIONS) }
        .getOrNull() ?: return out
    out.put("version", info.versionName?.take(128)).put("exempt", unrestricted(GOOGLE))
    val environment = JSONObject()
        .put("buildCode", if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong())
        .put("updatedAt",info.lastUpdateTime)
    // These are diagnostic defaults only. They never feed noticeRoute or message attribution.
    fun defaultSlot(key: String, id: () -> Int) {
        val sub = runCatching(id).getOrNull() ?: return
        if (sub !in 0 until Int.MAX_VALUE) return
        val slot = sims.singleOrNull { it.id == sub }?.slot ?: return
        if (slot in 0..31 && sims.count { it.slot == slot } == 1) environment.put(key,slot)
    }
    defaultSlot("smsSlot") { SubscriptionManager.getDefaultSmsSubscriptionId() }
    defaultSlot("dataSlot") { SubscriptionManager.getDefaultDataSubscriptionId() }
    defaultSlot("voiceSlot") { SubscriptionManager.getDefaultVoiceSubscriptionId() }
    out.put("environment",environment)
    info.applicationInfo?.let {
        environment.put("installKind",when {
            it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0 -> "updated"
            it.flags and ApplicationInfo.FLAG_SYSTEM != 0 -> "system"
            else -> "user"
        })
        out.put("enabled", it.enabled)
            .put("stopped", it.flags and ApplicationInfo.FLAG_STOPPED != 0)
            .put("suspended", it.flags and ApplicationInfo.FLAG_SUSPENDED != 0)
    }
    fun grant(field: String, name: String, target: JSONObject = out) {
        if (info.requestedPermissions?.contains(name) == true) {
            target.put(field, runCatching {
                packageManager.checkPermission(name, GOOGLE) == PackageManager.PERMISSION_GRANTED
            }.getOrNull())
        }
    }
    if (Build.VERSION.SDK_INT >= 33) grant("post", permission.POST_NOTIFICATIONS)
    grant("read", permission.READ_SMS)
    grant("receive", permission.RECEIVE_SMS)
    grant("mms", permission.RECEIVE_MMS)
    grant("phone", permission.READ_PHONE_STATE)
    grant("readNumbers",permission.READ_PHONE_NUMBERS,environment)
    if (Build.VERSION.SDK_INT >= 33) grant("readImages",permission.READ_MEDIA_IMAGES,environment)
    return out
}

// A transient missing configuration can suspend a known binding, never grant collection.
// Authorization loss takes precedence over that suspension. A different asset starts fresh.
internal fun scopeState(enabled: Boolean, revoked: Boolean, confirmed: Boolean, read: Boolean,
                        owner: String, asset: String): String = when {
    revoked -> "revoked"
    !enabled -> "pause"
    !confirmed -> "consent"
    !read -> "permission"
    asset.isBlank() -> "waiting"
    owner.isNotBlank() && owner != asset -> "changed"
    else -> "active"
}

internal fun keepEpoch(state: String, owner: String) =
    state == "active" || (state == "waiting" && owner.isNotBlank())

internal fun recentPost(at: Long, start: Long, now: Long) =
    start > 0 && at in maxOf(start, now - RECHECK_MS)..now

// A genuine epoch-seconds value must agree with the system post time. Never substitute "now".
internal fun entryTime(raw: Long, posted: Long, now: Long): Long {
    if (raw !in 1_000_000_000L..9_999_999_999L || posted !in 1..now) return raw
    val ms = raw * 1000L
    return if (ms in (posted - 120_000)..posted) ms else raw
}

private fun telNumber(uri: String?) = uri?.takeIf { it.startsWith("tel:", true) }
    ?.drop(4)?.filterNot { it in " ()-" }?.takeIf { it.matches(Regex("""\+?[0-9]{7,15}""")) }

internal fun entrySender(name: String?, uri: String?, self: String?): String? {
    if (self != null && self.isNotBlank() && self == uri) return null
    val number = telNumber(uri)
    if (number != null && number.removePrefix("+") == telNumber(self)?.removePrefix("+")) return null
    return name?.takeIf { it.isNotBlank() } ?: number
}

internal fun appendRecent(previous: String?, item: JSONObject, limit: Int): String {
    val rows = JSONArray(previous ?: "[]")
    while (rows.length() >= limit) rows.remove(0)
    return rows.put(item).toString()
}

internal fun stripStorageDetails(beat: JSONObject): Boolean {
    val environment = beat.optJSONObject("capture")?.optJSONObject("google")?.remove("environment")
    val profile = beat.optJSONObject("images")?.optJSONObject("storage")?.optJSONObject("scan")?.remove("profile")
    return environment != null || profile != null
}

// New counters live only in capture.recent.detail, never in cumulative structure.
internal fun stripNoticeDetails(beat: JSONObject): Boolean {
    val capture = beat.optJSONObject("capture") ?: return false
    var changed = capture.remove("followUp") != null
    val recent = capture.optJSONArray("recent") ?: return changed
    val known = setOf("tel", "seconds", "noTime", "before", "aheadSmall", "aheadLarge",
        "stale", "nativeMedia", "nonMillis", "olderDay", "olderRecent")
    for (index in 0 until recent.length()) {
        val detail = recent.getJSONObject(index).optJSONObject("detail") ?: continue
        for (key in detail.keys().asSequence().toList()) {
            if (key !in known) {
                detail.remove(key)
                changed = true
            }
        }
    }
    return changed
}

internal fun nextEpoch(state: String, owner: String, before: Long, now: Long): Long = when {
    keepEpoch(state, owner) && before > 0 -> before
    state == "active" || state == "changed" -> now
    else -> 0L
}

// Only fill missing fields when Android and AndroidX parsed exactly the same ordered message.
internal fun sameEntry(time: Long, text: String, sender: String?, otherTime: Long,
                       otherText: String, otherSender: String?): Boolean =
    time > 0 && time == otherTime && text == otherText && !sender.isNullOrBlank() && sender == otherSender
