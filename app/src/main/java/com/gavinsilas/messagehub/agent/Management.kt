package com.gavinsilas.messagehub.agent

import androidx.core.content.edit
import kotlinx.coroutines.*
import org.json.JSONObject

internal enum class RefreshKind(val title: String) {
    sync("立即同步"), inspect("刷新自检和 SIM"), check("检查连接"), update("检查更新")
}

internal data class Refresh(val id: String, val kind: RefreshKind) {
    fun receipt(outcome: String) = JSONObject().put("id", id).put("outcome", outcome)
}

internal fun requestedRefresh(reply: JSONObject, allowed: Boolean): Refresh? {
    if (!allowed || !reply.optBoolean("refreshV1")) return null
    val item = reply.optJSONObject("refresh") ?: return null
    val id = item.optString("id").takeIf { it.matches(Regex("[a-f0-9]{32}")) } ?: return null
    val kind = RefreshKind.entries.singleOrNull { it.name == item.optString("kind") } ?: return null
    return Refresh(id, kind)
}

internal fun shouldScan(prompted: Boolean, kind: RefreshKind?) =
    !prompted || kind == RefreshKind.sync

internal fun refreshOutcome(kind: RefreshKind, beat: JSONObject, retry: Boolean, radioReady: Boolean,
                            connected: Boolean, updateAvailable: Boolean): String = when (kind) {
    RefreshKind.sync -> when {
        beat.optString("smsSync") != "on" || beat.optString("richSync") != "on" -> "limited"
        beat.optBoolean("wifiWait") -> "wifi"
        beat.optString("autoError").isNotEmpty() || beat.optString("error").isNotEmpty() -> "failed"
        retry || beat.optLong("autoPending") > 0 || beat.optLong("pending") > 0 -> "pending"
        else -> "ok"
    }
    RefreshKind.inspect -> if (radioReady && beat.optInt("sims") > 0) "ok" else "missing"
    RefreshKind.check -> if (connected) "ok" else "failed"
    RefreshKind.update -> when (beat.optJSONObject("upgrade")?.optString("state")) {
        "未开启" -> "unavailable"
        "待允许此来源安装", "待系统确认" -> "approval"
        else -> if (updateAvailable) "scheduled" else "latest"
    }
}

// The signal is content-free. Only a new, authenticated heartbeat can return a check.
// No wake lock or background service. Periodic sync also picks up outstanding requests.
internal class Management(private val agent: Agent) {
    private val prefs = agent.prefs
    val allowed get() = prefs.getBoolean("allowRefresh", true)
    val active get() = allowed && agent.enabled && agent.paired
    private var watcher: Job? = null

    fun allow(value: Boolean) {
        prefs.edit { putBoolean("allowRefresh", value) }
        if (value) start() else agent.remoteDiagnostic.stopTest()
    }

    @Synchronized fun start() {
        if (active) agent.remoteDiagnostic.start()
        if (BuildConfig.STORAGE_TEST && active) agent.storageTest.start()
        if (!active || !agent.config.optBoolean("refreshV1") || watcher?.isActive == true) return
        watcher = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && active && agent.config.optBoolean("refreshV1")) {
                try {
                    val signal = agent.post("refresh-wait")
                    if (signal.optBoolean("stop")) break
                    if (signal.optBoolean("ready") && active) agent.sync(false, prompted=true)
                    delay(1000)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(60_000)
                }
            }
        }
    }
}
