package com.gavinsilas.messagehub.agent

import android.Manifest.permission.READ_SMS
import android.content.Context
import androidx.core.content.edit
import androidx.work.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

const val SMS_OVERLAP = 120_000L

fun syncStart(activated: Long, through: Long) = maxOf(activated, through - SMS_OVERLAP)

fun smsEntry(message: Sample, sims: List<Sim>, from: Long, through: Long): JSONObject? {
    if (message.kind != "SMS 收件箱" || from <= 0 || message.time !in from..through) return null
    val id = message.fields["id"]?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    val entry = JSONObject().put("row",id).put("time",message.time)
        .put("sender",message.title).put("body",message.body)
    val sub = message.sub?.takeIf { it in 0 until Int.MAX_VALUE } ?: return entry
    entry.put("sub",sub)
    val slot = sims.singleOrNull { it.id == sub }?.slot
    if (slot != null && slot in 0..31 && sims.count { it.slot == slot } == 1) entry.put("slot",slot)
    return entry
}

fun smsReceiptMatches(rows: JSONArray, response: JSONObject): Boolean {
    val ids = response.optJSONArray("accepted") ?: return false
    return response.optBoolean("ok") && ids.length() == rows.length() &&
        (0 until rows.length()).all { ids.optLong(it) == rows.getJSONObject(it).getLong("row") }
}

internal fun smsMode(enabled: Boolean, paired: Boolean, confirmed: Boolean, canRead: Boolean): String = when {
    !enabled || !paired || !confirmed -> "off"
    !canRead -> "permission"
    else -> "on"
}

class SmsSync(private val agent: Agent) {
    private val prefs = agent.prefs
    val status = MutableStateFlow("")
    // A previous opt-out requires confirmation before the first upload after an upgrade.
    val scopeConfirmed get() = prefs.getBoolean("smsScopeShown", false) && prefs.getBoolean("autoSms", true)
    val mode get() = smsMode(agent.enabled, agent.paired, scopeConfirmed, agent.context.allowed(READ_SMS))
    val active get() = mode == "on"

    @Synchronized fun boundary() {
        if (!active) {
            prefs.edit { remove("smsStart"); remove("smsThrough"); remove("smsSeen"); remove("smsError") }
            status.value = ""
        } else if (!prefs.contains("smsStart")) {
            prefs.edit { putLong("smsStart",System.currentTimeMillis()) }
            status.value = "已开启 · 只同步此后收到的普通短信"
        }
    }

    fun wake() {
        if (!active) return
        val job = OneTimeWorkRequestBuilder<SmsWake>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(3,TimeUnit.SECONDS).build()
        WorkManager.getInstance(agent.context).enqueueUniqueWork("new-sms", ExistingWorkPolicy.REPLACE, job)
    }

    // Use the inbox as the retry source. A receipt advances the cursor only after the whole scan succeeds.
    fun upload(sims: List<Sim>): Boolean {
        if (!active) return false
        val activated = prefs.getLong("smsStart",0)
        if (activated <= 0) return false
        if (agent.policy.optBoolean("wifi") && !agent.wifi()) {
            status.value = "等待 Wi-Fi"
            return false
        }
        val start = syncStart(activated,prefs.getLong("smsThrough",0))
        val through = System.currentTimeMillis()
        val previous = prefs.getStringSet("smsSeen",emptySet()).orEmpty()
        val recent = mutableSetOf<String>()
        fun current() = active && activated == prefs.getLong("smsStart",0)
        var batch = JSONArray()
        var bytes = 0
        fun send() {
            if (batch.length() == 0) return
            if (!current()) throw IOException("paused")
            val response = agent.post("sms",JSONObject().put("items",batch).toString())
            if (!smsReceiptMatches(batch,response)) throw IOException("receipt")
            batch = JSONArray()
            bytes = 0
        }
        try {
            for (sample in agent.context.readSms(start).asReversed()) {
                val entry = smsEntry(sample,sims,start,through) ?: continue
                val key = "${entry.getLong("row")}/${sample.time}"
                if (sample.time >= through-SMS_OVERLAP) recent.add(key)
                if (key in previous) continue
                val size = entry.toString().toByteArray().size
                if (batch.length() >= 25 || size + bytes > 900_000) send()
                batch.put(entry)
                bytes += size
            }
            send()
            synchronized(this) {
                if (!current()) return false
                prefs.edit { putLong("smsThrough",through); putStringSet("smsSeen",recent); remove("smsError") }
                status.value = "上次同步检查 · ${testTime(through)}"
            }
            return false
        } catch (e: Exception) {
            synchronized(this) {
                if (!current()) return false
                status.value = "短信同步失败 · 等待重试"
                prefs.edit { putString("smsError",status.value) }
            }
            return e.transientSyncFailure()
        }
    }
}

class SmsWake(context: Context, params: WorkerParameters) : Worker(context,params) {
    override fun doWork(): Result {
        val agent = Agent.get(applicationContext)
        if (!agent.sms.active) return Result.success()
        return if (retrySync(agent.sync(false),runAttemptCount)) Result.retry() else Result.success()
    }
}
