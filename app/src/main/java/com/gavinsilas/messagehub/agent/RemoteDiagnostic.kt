package com.gavinsilas.messagehub.agent

import androidx.core.content.edit
import kotlinx.coroutines.*
import org.json.JSONObject

internal const val DIAGNOSTIC_ACTION = "notice-test"

// Only anonymous counters leave the local test. Neither logs nor input text are serialized.
internal fun diagnosticBody(ready: String, id: String?, result: TestResult?, now: Long): JSONObject {
    val payload = JSONObject().put("ready",ready)
    if (id == null) return payload
    val r = result?.takeIf { it.remoteId == id }
    val state = when {
        r == null || ready == "disabled" -> "stopped"
        r.cancelled -> "stopped"
        now >= r.end -> "done"
        else -> "running"
    }
    val counters = JSONObject()
    if (r != null && ready != "disabled") {
        counters.put("callbacks",r.callbacks).put("hits",r.hits).put("checks",r.checks).put("gaps",r.gaps)
        r.counts.forEach { (signal,count) -> counters.put(signal.name,count) }
    }
    return payload.put("id",id).put("state",state).put("counts",counters)
}

internal class RemoteDiagnostic(private val agent: Agent) {
    // Absence means default on. Never overwrite an explicit choice made on an earlier version.
    val allowed get() = agent.prefs.getBoolean("remoteNoticeTest", true)
    private val active get() = agent.management.active && agent.rich.start > 0
    private var watcher: Job? = null
    private var current: String? = null

    fun allow(value: Boolean) {
        agent.prefs.edit { putBoolean("remoteNoticeTest",value) }
        if (!value) stopTest()
        if (value && BuildConfig.STORAGE_TEST) agent.storageTest.start()
        start()
    }

    fun stopTest() = linkTest.stopRemote(System.currentTimeMillis())

    private fun ready(now: Long): String {
        val r = linkTest.result.value
        return when {
            !active || !allowed -> "disabled"
            r != null && r.remoteId == null && r.end > now -> "busy"
            !agent.db.listening.value && current == null -> "listener"
            else -> "ready"
        }
    }

    @Synchronized fun start() {
        if (!active || watcher?.isActive == true) return
        watcher = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && active) {
                try {
                    val now = System.currentTimeMillis()
                    val body = diagnosticBody(ready(now),current,linkTest.result.value,now)
                    val reply = agent.post(DIAGNOSTIC_ACTION,body.toString())
                    val at = System.currentTimeMillis()
                    val id = reply.optString("id").takeIf { it.matches(Regex("[a-f0-9]{32}")) }
                    if (current != id) {
                        stopTest()
                        current = null
                        if (id != null && ready(at)=="ready") {
                            val code = reply.getString("code")
                            val remaining = reply.getLong("remaining")
                            require(testCode(code)==code && remaining in 1..TEST_WINDOW)
                            if (reply.optBoolean("resumed")) {
                                // A previous process acknowledged the task. Never reset its counters.
                                agent.post(DIAGNOSTIC_ACTION,JSONObject().put("ready","ready").put("id",id)
                                    .put("state","interrupted").put("counts",JSONObject()).toString())
                            } else if (linkTest.beginRemote(id,code,at,remaining)) {
                                current = id
                                continue // acknowledge before the operator sends the test message
                            }
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // No change to sync, device credentials or local tests on a diagnostic channel failure.
                }
                delay(if (current == null) 30_000L else 6_000L)
            }
            stopTest()
        }
    }
}
