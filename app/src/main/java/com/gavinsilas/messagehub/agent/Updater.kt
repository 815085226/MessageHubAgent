package com.gavinsilas.messagehub.agent

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import androidx.core.net.toUri
import androidx.core.content.edit
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.work.*
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal data class Upgrade(val id: String, val version: String, val code: Int, val digest: String) {
    init {
        require(id.matches(Regex("[a-f0-9]{32}")) && version.matches(Regex("[0-9]+[.][0-9]+[.][0-9]+")))
        require(code > BuildConfig.VERSION_CODE && digest.matches(Regex("[a-f0-9]{64}")))
    }

    fun download(file: File, source: ApkSource) {
        var url = source.url(this)
        repeat(3) {
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 20000
                connection.readTimeout = 60000
                when (val status = connection.responseCode) {
                    301,302,307,308 -> {
                        val next = connection.getHeaderField("Location")
                            ?: throw DownloadFailure("重定向缺少地址",false)
                        url = URL(next)
                        if (!source.permitsRedirect(url)) throw DownloadFailure("重定向被拒绝",false)
                    }
                    200 -> {
                        if (connection.contentType?.startsWith("text/html",true) == true)
                            throw DownloadFailure("未找到安装包",false)
                        connection.inputStream.use { input ->
                            file.outputStream().use { output -> verifyDownload(input,output,digest) }
                        }
                        return
                    }
                    else -> throw SyncHttpError(status)
                }
            } finally { connection.disconnect() }
        }
        throw DownloadFailure("重定向过多",false)
    }

    @Suppress("DEPRECATION")
    fun verify(context: Context, file: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val apk = pm.getPackageArchiveInfo(file.path,flags) ?: error("无法解析 APK")
        check(apk.packageName == context.packageName) { "包名不符" }
        val current = pm.getPackageInfo(context.packageName,flags)
        fun android.content.pm.PackageInfo.buildNumber() =
            if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
        check(apk.versionName == version && apk.buildNumber() == code.toLong() &&
            apk.buildNumber() > current.buildNumber()) { "版本不符或降级" }
        fun android.content.pm.PackageInfo.signer() =
            (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)?.singleOrNull()
        check(current.signer() != null && apk.signer() == current.signer()) { "签名不符" }
    }
}

internal object Updater {
    @Volatile var confirmation: Intent? = null
    fun allowed(a: Agent) = a.prefs.getBoolean("updates",true)
    fun permission(a: Agent) = runCatching { a.context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    fun report(a: Agent): JSONObject {
        val p = a.prefs
        val state = when {
            !allowed(a) -> "未开启"
            !permission(a) -> "待允许此来源安装"
            else -> p.getString("updateState","就绪")
        }
        return JSONObject().put("id",p.getString("updateId","")).put("state",state)
    }

    fun target(a: Agent): Upgrade? {
        if (!a.enabled || !a.paired || !allowed(a) || !permission(a)) return null
        val j = a.config.optJSONObject("update") ?: return null
        return Upgrade(j.getString("id"),j.getString("version"),j.getInt("code"),j.getString("sha"))
    }

    fun state(a: Agent, value: String) {
        a.prefs.edit { putString("updateState",value.take(100)); putLong("updateTime",System.currentTimeMillis()) }
    }

    @Synchronized fun schedule(a: Agent) {
        val task = target(a)
        val p = a.prefs
        val previous = p.getString("updateId","")
        val changed = (task?.id ?: "") != previous
        if (changed) {
            confirmation = null
            val session = p.getInt("session",-1)
            if (session >= 0) runCatching { a.context.packageManager.packageInstaller.abandonSession(session) }
            p.edit { remove("session"); putString("updateId",task?.id ?: "") }
            state(a,"就绪")
        }
        if (task == null) {
            if (changed) WorkManager.getInstance(a.context).cancelUniqueWork("apk-update")
            File(a.context.cacheDir,"upgrade.apk").delete()
            return
        }
        val status = p.getString("updateState","")!!
        val elapsed = System.currentTimeMillis()-p.getLong("updateTime",0)
        if (status.startsWith("失败")) return
        if (status.startsWith("暂时失败") && elapsed in 0L..900000L) return
        if (status == "待系统确认" && confirmation != null) return
        if (status == "安装中" && elapsed in 0L..300000L) return
        WorkManager.getInstance(a.context).enqueueUniqueWork("apk-update",
            if (changed) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<UpdateWorker>()
                .setInputData(workDataOf("task" to task.id))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,1,TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }
}

class UpdateWorker(context: Context, params: WorkerParameters): Worker(context,params) {
    override fun doWork(): Result {
        val a = Agent.get(applicationContext)
        val task = runCatching { Updater.target(a) }.getOrNull() ?: return Result.success()
        if (inputData.getString("task") != task.id) return Result.success()
        val file = File(applicationContext.cacheDir,"upgrade-${task.id}.apk")
        val installer = applicationContext.packageManager.packageInstaller
        var session = -1
        var stage = "准备安装"
        try {
            if (isStopped) return Result.success()
            val previousSession = a.prefs.getInt("session",-1)
            if (previousSession >= 0) {
                a.prefs.edit { remove("session") }
                runCatching { installer.abandonSession(previousSession) }
            }
            stage = "下载"
            downloadWithFallback { source ->
                if (isStopped || Updater.target(a) != task) error("任务已变化")
                Updater.state(a,"${source.label} 下载中 · 第 ${runAttemptCount+1} 次")
                task.download(file,source)
            }
            if (isStopped || Updater.target(a) != task) return Result.success()
            stage = "校验"
            Updater.state(a,"校验中")
            task.verify(applicationContext,file)
            stage = "写入安装会话"
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(applicationContext.packageName)
            if (Build.VERSION.SDK_INT >= 31)
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            session = installer.createSession(params)
            installer.openSession(session).use { handle ->
                handle.openWrite("base.apk",0,file.length()).use { output ->
                    file.inputStream().use { it.copyTo(output) }
                    handle.fsync(output)
                }
                val intent = Intent(applicationContext,InstallResult::class.java).setAction(task.id)
                val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val callback = PendingIntent.getBroadcast(applicationContext,session,intent,mutable or PendingIntent.FLAG_UPDATE_CURRENT)
                // Refresh the signed assignment after potentially lengthy downloads.
                stage = "联网复核"
                val seen = a.config.optLong("seen")
                a.sync(false)
                if (isStopped || Updater.target(a) != task) return Result.success()
                if (a.config.optLong("seen") <= seen) {
                    throw DownloadFailure("任务复核未收到新心跳",true)
                }
                stage = "提交安装"
                check(a.prefs.edit().putInt("session",session).commit())
                Updater.state(a,"安装中")
                if (isStopped || Updater.target(a) != task) return Result.success()
                handle.commit(callback.intentSender)
                session = -1
            }
        } catch (e: Exception) {
            if (!isStopped && a.prefs.getString("updateId","") == task.id) {
                val reason = when (e) {
                    is DownloadFailure -> e.detail
                    is SecurityException -> "安装权限或设备策略受限"
                    else -> e.message?.takeIf { it in listOf("签名不符","版本不符或降级","包名不符","无法解析 APK") }
                        ?: e.javaClass.simpleName
                }
                if (e is DownloadFailure && e.retryable) {
                    val minutes = retryDelayMinutes(runAttemptCount)
                    if (minutes != null) {
                        Updater.state(a,"$stage · $reason · ${minutes} 分钟后重试")
                        return Result.retry()
                    }
                    Updater.state(a,"暂时失败 · $stage · $reason · 15 分钟后随心跳重试")
                } else Updater.state(a,"失败 · $stage · $reason")
            }
        } finally {
            if (session >= 0) runCatching { installer.abandonSession(session) }
            file.delete()
        }
        return Result.success()
    }
}

class InstallResult: BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val a = Agent.get(context)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Updater.state(a,"就绪")
        } else {
            if (intent.action != a.prefs.getString("updateId","") ||
                intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-2) != a.prefs.getInt("session",-1)) return
            Updater.confirmation = null
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,1)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    Updater.confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    Updater.state(a,"待系统确认")
                }
                PackageInstaller.STATUS_SUCCESS -> Updater.state(a,"等待新版本心跳")
                else -> {
                    val reason = installFailure(status,intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                    val prefix = if (status == PackageInstaller.STATUS_FAILURE_TIMEOUT) "暂时失败" else "失败"
                    Updater.state(a,"$prefix · $reason")
                }
            }
        }
        if (a.enabled) WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<AgentWorker>().build())
    }
}

@Composable
internal fun UpdatePanel(a: Agent) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var enabled by remember { mutableStateOf(Updater.allowed(a)) }
    var status by remember { mutableStateOf("") }
    LaunchedEffect(enabled) {
        while (true) {
            status = Updater.report(a).getString("state")
            delay(1500)
        }
    }
    Text("应用更新 · v${BuildConfig.VERSION_NAME} · $status")
    var advanced by remember { mutableStateOf(false) }
    TextButton(onClick = { advanced = !advanced }) {
        val mode = if (enabled) "已开启" else "已关闭"
        Text("自动更新$mode · " + if (advanced) "收起设置" else "更新设置")
    }
    if (advanced) {
        Text("开启后按管理员任务从 GitHub 下载同签名新版，下载失败时切换到自有备用站（可能使用移动数据），系统允许时自动安装。",style=MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick={
            enabled = !enabled
            a.prefs.edit { putBoolean("updates",enabled) }
            if (!enabled) runCatching { Updater.schedule(a) }
            if (a.enabled) WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<AgentWorker>().build())
        }) { Text(if (enabled) "关闭自动更新" else "开启自动更新") }
    }
    if (enabled && !Updater.permission(a)) OutlinedButton(onClick={
        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,"package:${context.packageName}".toUri())) }
            .onFailure { status = "请在系统设置中允许安装未知应用" }
    }) { Text("允许此来源安装") }
    if (enabled && (status.startsWith("失败") || status.startsWith("暂时失败"))) OutlinedButton(onClick={
        Updater.state(a,"就绪")
        WorkManager.getInstance(context).enqueue(OneTimeWorkRequestBuilder<AgentWorker>().build())
    }) { Text("重新检查并安装") }
    if (enabled && status == "待系统确认") Button(onClick={
        Updater.confirmation?.let { runCatching { context.startActivity(it) }.onFailure { Updater.confirmation = null } }
    }) { Text(if (Updater.confirmation == null) "等待下次心跳重新申请" else "打开系统安装确认") }
}
