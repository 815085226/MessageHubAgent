package com.gavinsilas.messagehub.agent

const val REPORT_HOST = "sms-admin.gavinsilas.top"

fun Agent.checkServer(): Probe {
    if (!paired) return Probe.UNCONFIGURED
    return try {
        if (post("check").getBoolean("ok")) Probe.OK else Probe.ERROR
    } catch (e: Exception) {
        if (e.message in setOf("HTTP 401","HTTP 403")) Probe.UNAUTHORIZED else Probe.UNREACHABLE
    }
}
