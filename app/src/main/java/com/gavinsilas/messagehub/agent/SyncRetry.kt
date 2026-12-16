package com.gavinsilas.messagehub.agent

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal class SyncHttpError(val code: Int) : IOException("HTTP $code")

internal fun Exception.transientSyncFailure(): Boolean = when (this) {
    is SyncHttpError -> code == 408 || code == 429 || code in 500..504
    is SocketTimeoutException, is SocketException, is UnknownHostException, is EOFException -> true
    else -> false
}

// After three retries the ordinary periodic check remains in place.
internal fun retrySync(transient: Boolean, attempt: Int) = transient && attempt < 3

internal fun syncError(sms: String?, rich: String?) =
    listOfNotNull(sms, rich).filter { it.isNotBlank() }.joinToString(" · ").take(100)

internal fun Exception.syncReason(fallback: String): String = when {
    this is SyncHttpError -> when (code) {
        401, 403 -> "设备认证失败，请核对绑定和时间"
        409 -> "记录或回执冲突"
        413 -> "上传超限"
        422 -> "数据校验失败"
        507 -> "服务器空间不足"
        else -> "HTTP $code"
    }
    this is SecurityException -> "权限受限"
    message == "wifi" -> "等待 Wi-Fi"
    message == "paused" -> "同步已暂停"
    message == "receipt" -> "回执不匹配"
    transientSyncFailure() -> "网络暂不可用，等待重试"
    else -> fallback
}

internal enum class Link { UNKNOWN, DOWN, MOBILE, WIFI }

internal fun initialLink(connected: Boolean) = if (connected) Link.UNKNOWN else Link.DOWN

internal fun shouldWake(before: Link, after: Link, wifiOnly: Boolean) =
    before == Link.DOWN && (after == Link.MOBILE || after == Link.WIFI) ||
        wifiOnly && before == Link.MOBILE && after == Link.WIFI
