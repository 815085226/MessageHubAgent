package com.gavinsilas.messagehub.agent

import android.database.ContentObserver
import android.net.Uri
import android.provider.Telephony
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

internal const val STORAGE_ACTION = "storage-test"
internal const val HISTORY_MS = 7L * 86400000
private const val WINDOW = 900000L
private val steps = listOf(0L,1000L,3000L,10000L,30000L,60000L,300000L,WINDOW)

internal fun imageSignal(trace: NoticeTrace): String? = when {
    trace[NoticeSignal.summary] > 0 -> null
    trace[NoticeSignal.attachment] > 0 -> "attachment"
    trace[NoticeSignal.preview] > 0 -> "preview"
    trace[NoticeSignal.unreadable] > 0 -> "unreadable"
    trace[NoticeSignal.hint] + trace[NoticeSignal.imageUri] + trace[NoticeSignal.picture] +
        trace[NoticeSignal.pictureIcon] > 0 -> "hint"
    else -> null
}

// A callback window is not a message identity. Keep all nearby candidates, never infer a SIM.
internal class ImageWindow(val at: Long, val signal: String, val origin: String? = null) {
    private val samples = JSONArray()
    private var next = 0
    val done get() = next == steps.size
    fun due(now: Long) = !done && now >= at + steps[next]

    fun add(now: Long, changes: Int, scan: JSONObject?) {
        if (done || now < at) return
        val scheduled = due(now)
        if (!scheduled && (changes == 0 || samples.length() >= 16)) return
        while (due(now)) next++
        val sample = JSONObject().put("ms",now-at).put("changes",changes)
        if (scan != null) {
            val candidates = JSONArray()
            val rows = scan.getJSONArray("rows")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (abs(row.getLong("at") - at) > 90000) continue
                candidates.put(JSONObject().put("id",row.getLong("id"))
                    .put("images",row.optInt("images",-1)).put("sub",row.optInt("sub",-1))
                    .put("slot",row.optInt("slot",-1)))
            }
            sample.put("rows",candidates).put("truncated",scan.getBoolean("truncated"))
        }
        samples.put(sample)
    }

    fun report(): JSONObject = JSONObject().put("at",at).put("signal",signal)
        .put("origin",origin).put("done",done).put("samples",samples)
}

internal class StorageTest(private val agent: Agent) {
    val enabled get() = BuildConfig.STORAGE_TEST && agent.management.active &&
        agent.remoteDiagnostic.allowed && agent.rich.start > 0
    private var job: Job? = null
    private data class Event(val at: Long, val signal: String, val origin: String?)
    @Volatile private var events: Channel<Event>? = null

    fun notifyImage(at: Long, trace: NoticeTrace) {
        val output = events ?: return
        imageSignal(trace)?.let { output.trySend(Event(at,it,trace.storageOrigin)) }
    }

    @Synchronized fun start() {
        if (!enabled || job?.isActive == true) return
        job = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && enabled) {
                val epoch = agent.rich.start
                try {
                    // A signed server grant is required even if this APK was installed manually.
                    val reply = agent.post(STORAGE_ACTION,"{}")
                    if (reply.optBoolean("enabled") && enabled && agent.rich.start == epoch)
                        observe(epoch,reply.getLong("ttl").coerceIn(1,HISTORY_MS))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // This channel has no access to the inbox cursors, outbox or sync retry policy.
                }
                delay(60000)
            }
        }
    }

    private suspend fun observe(epoch: Long, ttl: Long) = coroutineScope {
        val end = System.currentTimeMillis() + ttl
        val valid = { enabled && agent.rich.start == epoch && System.currentTimeMillis() < end }
        val input = Channel<Event>(64)
        val changes = AtomicInteger()
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                changes.incrementAndGet()
            }
        }
        val resolver = agent.context.contentResolver
        val registered = runCatching {
            resolver.registerContentObserver(Telephony.Mms.CONTENT_URI,true,observer)
        }.isSuccess
        events = input
        val history = AtomicReference<String?>()
        val live = AtomicReference<String?>()
        val windows = mutableListOf<ImageWindow>()
        // Do not let slow HTTPS calls delay the time-series samples.
        val delivery = launch {
            while (isActive && valid()) {
                for (pending in listOf(live, history)) {
                    val body = pending.get() ?: continue
                    if (!valid()) break
                    try {
                        val reply = agent.post(STORAGE_ACTION,body)
                        if (!reply.optBoolean("enabled")) return@launch
                        pending.compareAndSet(body,null)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        delay(15000)
                    }
                }
                delay(2000)
            }
        }
        var previousScan = 0L
        var last = 0L
        var dirty = false
        var refreshing: Job? = null
        try {
            while (isActive && delivery.isActive && valid()) {
                val now = System.currentTimeMillis()
                while (true) {
                    val e = input.tryReceive().getOrNull() ?: break
                    if (e.at < epoch || now-e.at > WINDOW) continue
                    if (windows.none { it.at == e.at }) {
                        if (windows.size == 16) windows.removeAt(0)
                        windows.add(ImageWindow(e.at,e.signal,e.origin))
                    }
                }
                val active = windows.filterNot { it.done }
                val changed = changes.get() > 0
                if (changed || active.any { it.due(now) }) dirty = true
                if (active.isEmpty()) changes.set(0)
                else if (active.any { it.due(now) } || (changed && now-last >= 1000)) {
                    val delta = changes.getAndSet(0).coerceIn(0,1000000)
                    val scan = runCatching {
                        resolver.storageRows(maxOf(epoch,active.minOf { it.at }-90000),
                            now,agent.context.snapshot(),false,valid)
                    }.getOrNull()
                    if (!valid()) break
                    last = now
                    active.forEach { it.add(last,delta,scan) }
                    if (active.any { it.done }) dirty = true
                    live.set(JSONObject().put("kind","live").put("at",last)
                        .put("windows",JSONArray(windows.map { it.report() })).toString())
                }
                if (refreshing?.isActive != true && now-previousScan >= (if (dirty) 60000 else 1800000)) {
                    dirty = false
                    previousScan = now
                    refreshing = launch {
                        val data = runCatching {
                            resolver.storageRows(maxOf(epoch,now-HISTORY_MS),now,agent.context.snapshot(),true,valid)
                        }.getOrElse { JSONObject().put("at",now).put("failed",true) }
                        if (valid()) history.set(data.put("kind","history").put("observer",registered).toString())
                    }
                }
                delay(if (active.isEmpty()) 500 else 200)
            }
        } finally {
            events = null
            input.close()
            if (registered) runCatching { resolver.unregisterContentObserver(observer) }
            delivery.cancel()
            refreshing?.cancel()
        }
    }
}
