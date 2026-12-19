package com.gavinsilas.messagehub.agent

import android.Manifest.permission.*
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.work.*
import java.io.*
import java.net.URL
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
fun signedData(path: String, id: String, time: Long, nonce: String, digest: String) =
    listOf(path, id, time.toString(), nonce, digest).joinToString("\n").toByteArray()

class Agent(val context: Context) {
    val db = Diagnostics.get(context)
    val prefs = context.getSharedPreferences("fleet", Context.MODE_PRIVATE)
    val config get() = JSONObject(prefs.getString("config", "{}")!!)
    val policy get() = config.optJSONObject("policy") ?: JSONObject()
    val paired get() = config.has("asset") && !prefs.getBoolean("revoked", false)
    val enabled get() = prefs.getBoolean("enabled", false)
    internal val remoteDiagnostic by lazy { RemoteDiagnostic(this) }
    internal val storageTest by lazy { StorageTest(this) }
    internal val management by lazy { Management(this) }
    val sms by lazy { SmsSync(this) }
    val images by lazy { ImageStats(this) }
    val noticeCache by lazy { NoticeCache(this) }
    val rich by lazy { RichSync(this) }
    val journal by lazy { RadioJournal(prefs) }
    val queue by lazy { Outbox(this) }
    val state = MutableStateFlow("")
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private val alias = "message-hub-v1"

    // One callback for the live process, including the notification listener.
    // A cold start on a connected network is not evidence of recovery.
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val reconnect = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val callback = object : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null
        private var link = initialLink(connectivity?.activeNetwork != null)

        override fun onLost(network: Network) {
            if (network == current) {
                current = null
                link = Link.DOWN
                if (enabled && paired && reconnect.subscriptionCount.value == 0) enqueueRecovery()
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            current = network
            val before = link
            link = when {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> Link.DOWN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Link.WIFI
                else -> Link.MOBILE
            }
            if (!enabled || !shouldWake(before,link,policy.optBoolean("wifi"))) return
            if (paired && before == Link.DOWN) prefs.edit { putLong("networkBack",System.currentTimeMillis()) }
            if (reconnect.subscriptionCount.value > 0) reconnect.tryEmit(Unit)
            else if (paired) enqueueRecovery()
        }
    }

    // One process-wide clock. WorkManager remains the fallback if the process goes away.
    @Volatile internal var dashboardVisible = false
    @Volatile private var lastFullStart = SystemClock.elapsedRealtime()
    private var ticker: Job? = null

    // Pausing on the UI thread must not wait behind a network sync.
    private val tickerLock = Any()
    private fun updateTicker() = synchronized(tickerLock) {
        if (!enabled) {
            ticker?.cancel()
            ticker = null
            return
        }
        if (ticker?.isActive == true) return
        ticker = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && enabled) {
                delay(nextSyncDelay(lastFullStart, SystemClock.elapsedRealtime()))
                if (!isActive || !enabled) break
                if (!paired || connectivity?.activeNetwork == null) {
                    delay(30_000)
                    continue
                }
                if (sync(dashboardVisible, scheduled = true)) enqueueRecovery(30)
            }
        }
    }

    init {
        runCatching { connectivity?.registerDefaultNetworkCallback(callback) }
        updateTicker()
    }

    internal fun enqueueRecovery(delay: Long = 0, unmetered: Boolean = false) {
        if (!enabled) return
        val network = if (unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
        val name = if (unmetered) "agent-wifi" else "agent-retry"
        val job = OneTimeWorkRequestBuilder<AgentWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS)
            .setInitialDelay(delay,TimeUnit.SECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(name,ExistingWorkPolicy.KEEP,job)
    }

    private fun publicKey(): String {
        if (!keys.containsAlias(alias)) {
            val generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
            generator.generateKeyPair()
        }
        return Base64.getEncoder().encodeToString(keys.getCertificate(alias).publicKey.encoded)
    }

    fun post(action: String, data: String = "{}", proof: FileProof? = null, stream: (() -> InputStream)? = null): JSONObject {
        // Recheck between batches and parts if the active transport changes mid-scan.
        if (action == "sms" || action == "observations" || action == "report" || action.startsWith("file/")) {
            if (!enabled || !paired) throw IOException("paused")
            if (policy.optBoolean("wifi") && !wifi()) throw IOException("wifi")
        }
        val diagnostic = action == DIAGNOSTIC_ACTION || action == STORAGE_ACTION
        if (action == STORAGE_ACTION && !storageTest.enabled) throw IOException("paused")
        if (diagnostic && (!management.active || (policy.optBoolean("wifi") && !wifi()))) throw IOException("paused")
        val host = if (diagnostic) "sms.gavinsilas.top" else REPORT_HOST
        val path = "/api/agent/$action"
        val uid = db.installationId
        val now = System.currentTimeMillis()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val bytes = data.toByteArray()
        val hash = proof?.sha256 ?: sha(bytes)
        val signature = try {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.getKey(alias, null) as PrivateKey)
                update(signedData(path, uid, now, nonce, hash))
                Base64.getEncoder().encodeToString(sign())
            }
        } catch (e: Exception) { throw IOException("设备密钥不可用", e) }
        val http = URL("https://$host$path").openConnection() as HttpsURLConnection
        try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 10000
            http.readTimeout = if (action == "refresh-wait") 65000 else 30000
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("X-Install", uid)
            http.setRequestProperty("X-Nonce", nonce)
            http.setRequestProperty("X-Time", now.toString())
            http.setRequestProperty("X-Signature", signature)
            http.setRequestProperty("X-Sha256", hash)
            http.setRequestProperty("Content-Type", if (stream == null) "application/json" else "application/octet-stream")
            http.setFixedLengthStreamingMode(proof?.size ?: bytes.size.toLong())
            http.outputStream.use { out -> if (stream == null) out.write(bytes) else stream().use { it.copyTo(out) } }
            val code = http.responseCode
            if (code == 403 && !diagnostic) {
                prefs.edit { putBoolean("revoked", true); putBoolean("enabled", false) }
                sms.boundary(); rich.boundary()
                watchInbox()
            }
            if (code != 200) throw SyncHttpError(code)
            return JSONObject(http.inputStream.bufferedReader().use { it.readText() })
        } finally {
            http.disconnect()
        }
    }

    fun authorizeCollection() {
        images.authorize()
        prefs.edit { putBoolean("richScope", true) }
        enable(true)
    }

    fun enable(value: Boolean) {
        prefs.edit {
            putBoolean("enabled", value)
            if (value) {
                putBoolean("smsScopeShown", true)
                remove("autoSms")
            }
        }
        sms.boundary(); rich.boundary()
        updateTicker()
        // Explicit consent may have just expanded from SMS to include MMS.
        watchInbox(ExistingWorkPolicy.REPLACE)
        val work = WorkManager.getInstance(context)
        if (value) {
            val job = PeriodicWorkRequestBuilder<AgentWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            work.enqueueUniquePeriodicWork("agent", ExistingPeriodicWorkPolicy.KEEP, job)
        } else {
            remoteDiagnostic.stopTest()
            work.cancelUniqueWork("agent")
            work.cancelUniqueWork("agent-retry")
            work.cancelUniqueWork("agent-wifi")
            work.cancelUniqueWork("image-recheck-45")
            work.cancelUniqueWork("image-recheck-180")
        }
        state.value = if (value) "正在连接" else "状态同步已暂停"
    }

    fun wifi() = context.getSystemService(ConnectivityManager::class.java)?.run {
        getNetworkCapabilities(activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } ?: false

    private fun register(): Boolean {
        val info = JSONObject().put("pub", publicKey()).put("version", BuildConfig.VERSION_NAME)
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}").put("os", Build.VERSION.RELEASE)
        val result = post("register", info.toString())
        prefs.edit { putString("config", result.toString()); putBoolean("revoked", false) }
        return paired
    }

    fun flushRadio() {
        val version = runCatching { context.packageManager.getPackageInfo("com.google.android.apps.messaging",0).versionName }.getOrNull()
        journal.flush(version.orEmpty()) { post("radio",it.toString()) }
    }

    private fun syncErrors() = syncError(prefs.getString("smsError",""),prefs.getString("autoError",""))

    private fun heartbeat(foreground: Boolean, sims: List<Sim>, receive: Boolean,
                          receipt: ((JSONObject) -> JSONObject)? = null): JSONObject {
        val seq = prefs.getLong("seq", 0) + 1
        if (!prefs.edit().putLong("seq", seq).commit()) throw IOException("无法保存上报序号")
        val access = if (Build.VERSION.SDK_INT >= 27) {
            context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(
                ComponentName(context, MessageListener::class.java)) == true
        } else context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        val beat = queue.stats().put("seq",seq).put("version",BuildConfig.VERSION_NAME)
            .put("build",BuildConfig.VERSION_CODE).put("upgrade",Updater.report(this))
            .put("policy",policy.optInt("version")).put("mode",if (foreground) "foreground" else "background")
            .put("richSync",rich.mode).put("autoPending",rich.count())
            .put("lastRichSync",prefs.getLong("lastRichSync",0)).put("autoError",syncErrors())
            .put("smsSync",sms.mode).put("lastSmsSync",prefs.getLong("smsThrough",0))
            .put("sms",context.allowed(READ_SMS) && context.allowed(RECEIVE_SMS)).put("notifications",access)
            .put("listener",db.listening.value && access).put("recording",false).put("sims",sims.size)
            .put("previews",db.previewBytes()).put("cleared",prefs.getLong("cleared",0))
            .put("synced",prefs.getLong("synced",0)).put("error",prefs.getString("error",""))
        if (config.optBoolean("healthV1")) {
            beat.put("networkBack",prefs.getLong("networkBack",0))
                .put("wifiWait",policy.optBoolean("wifi") && !wifi())
        }
        if (rich.start>0) {
            noticeCache.prune()
            beat.put("images",images.snapshot())
            beat.put("bytes",beat.getLong("bytes")+noticeCache.bytes())
        }
        beat.put("capture",rich.capture().put("google",context.googleHealth(sims)))
        beat.put("refreshMode", when {
            !management.active -> "off"
            receive -> "ready"
            else -> "report"
        })
        if (receipt != null && management.active) beat.put("receipt", receipt(beat))
        val next = try {
            post("beat",beat.toString())
        } catch (e: SyncHttpError) {
            // A rolled-back server rejects unknown fields before processing the sequence.
            if (e.code != 422) throw e
            // Keep the 0.3.7 update channel when only the new counter schema is rejected.
            fun compatibleBeat(): JSONObject? = try {
                post("beat",beat.toString())
            } catch (old: SyncHttpError) {
                if (old.code!=422) throw old
                null
            }
            // A v0.4.5 server still supports management requests and receipts.
            val v46 = if (stripStorageDetails(beat)) compatibleBeat() else null
            v46 ?: (if (stripNoticeDetails(beat)) compatibleBeat() else null) ?: run {
                beat.remove("refreshMode")
                beat.remove("receipt")
                compatibleBeat()
            } ?: run {
                beat.remove("capture")
                compatibleBeat()
            } ?: run {
                if (beat.optJSONObject("images")?.remove("storage") != null) compatibleBeat() else null
            } ?: run {
                beat.remove("networkBack")
                if (beat.remove("wifiWait")!=null) compatibleBeat() else null
            } ?: (if (beat.optJSONObject("images")?.remove("structure") != null)
                compatibleBeat() else null) ?: run {
                beat.remove("build")
                beat.remove("upgrade")
                post("beat",beat.toString())
            }
        }
        val rule = next.getJSONObject("policy")
        require(rule.getInt("days") in 1..30 && rule.getInt("previewMiB") in 1..200 &&
            rule.getInt("totalMiB") in 32..4096 && rule.getInt("previewMiB") <= rule.getInt("totalMiB"))
        prefs.edit { putString("config", next.toString()) }
        runCatching { Updater.schedule(this) }
        val previews = beat.getLong("previews")
        val used = beat.getLong("bytes") + previews
        val pressure = capacityHint(used,rule.getInt("totalMiB")*MIB)
        db.tidy(next.optLong("clearAt") > prefs.getLong("clearRequest",0) || (pressure.isNotEmpty() && previews > 0))
        prefs.edit { putLong("clearRequest",next.optLong("clearAt")) }
        management.start()
        return next
    }

    // Return whether WorkManager should retry this round after a transient failure.
    @Synchronized fun sync(foreground: Boolean, prompted: Boolean = false, scheduled: Boolean = false): Boolean {
        if (!enabled || (prompted && !management.active)) return false
        // Check under the sync lock. Never throttle message wakes, manual actions or requests.
        val now = SystemClock.elapsedRealtime()
        if (scheduled && nextSyncDelay(lastFullStart, now) > 0) return false
        if (!prompted) lastFullStart = now
        var retry = false
        try {
            if (!paired && !register()) {
                state.value = "待管理员认领 · 有效至 ${syncTime(config.getLong("expires"))}"
                return false
            }
            sms.boundary(); rich.boundary(); watchInbox()
            val radio = if (context.allowed(READ_PHONE_STATE)) runCatching { context.readSims() }.getOrNull() else null
            val sims = radio.orEmpty()
            if (sms.active && radio != null) journal.remember(radio,System.currentTimeMillis())
            // Fetch policy before sending any payload. Report the actual cursors after both scans.
            val first = heartbeat(foreground,sims,receive=true)
            var seen = first.getLong("seen")
            val request = requestedRefresh(first, management.active)
            if (!enabled || (prompted && request == null)) return false
            val scan = shouldScan(prompted, request?.kind)
            if (prompted && scan) lastFullStart = now
            val connected = request?.kind == RefreshKind.check && checkServer() == Probe.OK
            if (!enabled || (prompted && !management.active)) return false
            if (scan || request?.kind == RefreshKind.inspect) flushRadio()
            if (scan) {
                if (policy.optBoolean("wifi") && !wifi() && connectivity?.isActiveNetworkMetered == true)
                    enqueueRecovery(unmetered = true)
                val smsRetry = sms.upload(sims)
                val richRetry = rich.upload(sims)
                retry = smsRetry || richRetry
                if (!enabled) return false
                retry = queue.retry() || retry
            }
            if (enabled && (request != null || sms.active || retry)) {
                val receipt = request?.let { task ->
                    { beat: JSONObject ->
                        val result = refreshOutcome(task.kind,beat,retry,radio != null && sms.active,
                            connected,first.has("update"))
                        task.receipt(result)
                    }
                }
                seen = heartbeat(foreground,sims,receive=false,receipt=receipt).getLong("seen")
                if (request != null && management.active) prefs.edit {
                    putString("lastRefresh", request.kind.title + " · " + syncTime(seen))
                }
            }
            if (enabled) state.value = when {
                policy.optBoolean("wifi") && !wifi() -> "心跳成功 · 等待 Wi-Fi 同步"
                else -> syncErrors().ifBlank { "心跳成功 · ${syncTime(seen)}" }
            }
        } catch (e: Exception) {
            retry = retry || e.transientSyncFailure()
            state.value = when {
                prefs.getBoolean("revoked",false) -> "凭据已停用或有冲突，请联系管理员"
                e is SyncHttpError -> "接入失败 · ${e.syncReason("请求失败")}"
                else -> e.syncReason("同步失败 · 检查网络和系统时间")
            }
        }
        if (retry && !scheduled && (foreground || prompted)) enqueueRecovery(30)
        return enabled && retry
    }

    companion object {
        private var instance: Agent? = null
        @Synchronized fun get(context: Context) = instance ?: Agent(context.applicationContext).also { instance = it }
    }
}

class AgentWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val retry = Agent.get(applicationContext).sync(false)
        return if (retrySync(retry,runAttemptCount)) Result.retry() else Result.success()
    }
}
