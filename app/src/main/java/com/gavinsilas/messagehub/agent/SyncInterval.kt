package com.gavinsilas.messagehub.agent

internal const val SYNC_INTERVAL_MS = 5 * 60_000L

internal fun nextSyncDelay(lastStart: Long, now: Long): Long =
    (SYNC_INTERVAL_MS - (now - lastStart).coerceAtLeast(0)).coerceAtLeast(0)
