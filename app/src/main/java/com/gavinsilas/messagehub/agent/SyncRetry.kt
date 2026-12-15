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
