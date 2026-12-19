package com.gavinsilas.messagehub.agent

import android.graphics.Bitmap
import android.telephony.SubscriptionManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*

internal fun syncTime(time: Long): String =
    java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(time))

private fun qr(code: String): Bitmap {
    val matrix = QRCodeWriter().encode("https://$REPORT_HOST/agents#code=$code", BarcodeFormat.QR_CODE, 360,360)
    return createBitmap(360,360).apply {
        for (i in 0 until 360) for (j in 0 until 360) this[i,j] = if (matrix[i,j]) 0xff102f32.toInt() else -1
    }
}

@Composable
fun Monitor(agent: Agent, online: Boolean, radioPermission: Boolean, refresh: Int) {
    if (!online || !agent.enabled) return
    DisposableEffect(agent) {
        agent.dashboardVisible = true
        onDispose { agent.dashboardVisible = false }
    }
    var signal by remember { mutableIntStateOf(0) }
    LaunchedEffect(agent) { agent.reconnect.collect { signal++ } }
    DisposableEffect(radioPermission) {
        val subs = agent.context.getSystemService(SubscriptionManager::class.java)
        @Suppress("DEPRECATION")
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                if (agent.enabled && agent.paired && agent.sms.active) {
                    runCatching { agent.context.readSims() }.getOrNull()?.let {
                        agent.journal.remember(it,System.currentTimeMillis())
                    }
                }
                signal++
            }
        }
        @Suppress("DEPRECATION","MissingPermission")
        if (radioPermission) subs?.addOnSubscriptionsChangedListener(listener)
        onDispose {
            if (radioPermission) subs?.removeOnSubscriptionsChangedListener(listener)
        }
    }
    LaunchedEffect(refresh,signal) {
        delay(350)
        while (isActive && agent.enabled) {
            withContext(Dispatchers.IO) { agent.sync(true) }
            delay(when {
                !agent.paired -> 10000L
                agent.policy.optBoolean("rack") -> 60000L
                else -> break // The process-wide timer handles ordinary paired devices.
            })
        }
    }
}

@Composable
fun DeviceLink(agent: Agent, authorize: () -> Unit, change: () -> Unit) {
    val state by agent.state.collectAsState()
    val smsStatus by agent.sms.status.collectAsState()
    val richStatus by agent.rich.status.collectAsState()
    val cfg = agent.config
    val scope = rememberCoroutineScope()
    var stats by remember { mutableStateOf(org.json.JSONObject()) }
    val revision by agent.db.revision.collectAsState()
    val queueVersion by agent.queue.changes.collectAsState()
    val incoming by agent.rich.changes.collectAsState()
    LaunchedEffect(state,revision,queueVersion,richStatus,agent.enabled,incoming) {
        stats = withContext(Dispatchers.IO) {
            agent.queue.stats().apply { put("bytes",getLong("bytes")+agent.noticeCache.bytes()) }
                .put("previews",agent.db.previewBytes())
                .put("auto",if (agent.rich.start>0) agent.rich.count() else -1)
        }
    }
    Text(if (agent.paired) "${cfg.optString("asset")} · ${cfg.optString("team")}" else "设备认领",
        style = MaterialTheme.typography.titleLarge)
    Text("Message Hub · $REPORT_HOST",style = MaterialTheme.typography.bodySmall)
    if (!agent.paired && agent.enabled && cfg.has("code")) {
        val code = cfg.getString("code")
        Text(code.chunked(4).joinToString(" "), style = MaterialTheme.typography.headlineLarge)
        Image(remember(code) { qr(code).asImageBitmap() }, "配对二维码", Modifier.size(168.dp))
        Text("管理员扫码或输入短码 · 至 ${syncTime(cfg.getLong("expires"))}")
    }
    if (agent.paired) {
        val lines = cfg.optJSONArray("lines")
        for (i in 0 until (lines?.length() ?: 0)) {
            val line = lines!!.getJSONObject(i)
            Text("SIM${line.getInt("slot")+1} · 尾号 ${line.getString("tail")} · " +
                if (line.getBoolean("verified")) "已核验" else "待核验")
        }
        Text(if (agent.policy.optBoolean("rack")) "前台值守 · 目标 60 秒" else "普通模式 · 约 15 分钟")
        if (cfg.has("seen")) Text("最后心跳 ${syncTime(cfg.getLong("seen"))}")
    }
    val needsScope = !agent.rich.confirmed || !agent.sms.scopeConfirmed
    HorizontalDivider()
    Text(if (agent.enabled) "自动同步" else if (needsScope) "同步授权" else "同步已暂停",
        style = MaterialTheme.typography.titleMedium)
    var details by remember { mutableStateOf(false) }
    if (needsScope || agent.images.consent==0L || details) {
        Text("仅限已授权的测试手机。认领后，新增 SMS、核验短信到达信息、Google 信息的消息通知、系统 MMS 正文和可读图片将自动上传至 $REPORT_HOST，包括发件人、接收时间和卡槽信息。可能包含普通彩信和敏感短信。不采集 WhatsApp 通知。",
            style = MaterialTheme.typography.bodySmall)
        Text("联网时上报 Google 信息的版本、公开权限和省电状态，以及无内容的过滤计数和采集起点变化。监听重连仅补查授权范围内近 15 分钟仍可见的 Google 信息通知。",
            style = MaterialTheme.typography.bodySmall)
        Text("可随时暂停同步，恢复后只采集新消息。收件箱变化时自动检查，后台 RCS 分类包含普通彩信。号码不明确时保留为未知。",
            style = MaterialTheme.typography.bodySmall)
        Text("通知图片补充同步会将授权后新增 Google 信息的可读通知附件或大图预览上传至 $REPORT_HOST。失败时在本机私有目录临时保存，确认后删除，超期按后台策略清理。不会上传通知 URI。",
            style = MaterialTheme.typography.bodySmall)
    }
    val pending = stats.optInt("auto",-1)
    if (agent.rich.start>0 && pending >= 0) Text("通知及图片待传 $pending 项")
    if (needsScope) Button(onClick = authorize) { Text("授权并接入（含通知图片）") }
    else if (agent.images.consent==0L) Button(onClick = { agent.images.authorize(); change() }) {
        Text("允许同步通知图片")
    } else {
        TextButton(onClick = { details = !details }) { Text(if (details) "收起同步说明" else "查看同步范围与存储") }
    }
    if (agent.rich.start>0 && richStatus.isNotBlank()) Text(richStatus,style = MaterialTheme.typography.bodySmall)
    if (agent.sms.active && smsStatus.isNotBlank()) Text(smsStatus, style = MaterialTheme.typography.bodySmall)
    if (state.isNotBlank()) Text(state)
    if (agent.paired) {
        val policy = agent.policy
        val limit = policy.optLong("totalMiB",512)
        val bytes = stats.optLong("bytes")+stats.optLong("previews")
        Text("策略 v${policy.optInt("version")} · " + (if (policy.optBoolean("wifi")) "Wi-Fi 补传" else "联网补传"))
        if (details) Text("附件与队列 ${bytes / 1024} KiB / $limit MiB · 保留预览 ${policy.optInt("days",3)} 天",
            style = MaterialTheme.typography.bodySmall)
        if (details) LinearProgressIndicator(progress = { (bytes.toFloat() / (limit * MIB)).coerceIn(0f,1f) },
            modifier = Modifier.fillMaxWidth())
        val hint = capacityHint(bytes,limit*MIB)
        if (hint.isNotBlank()) Text(hint,color = MaterialTheme.colorScheme.error)
        if (details) Text("换卡后在后台重新核验。原机重装前请先确认无待传任务。",style = MaterialTheme.typography.bodySmall)
    }
    if (agent.enabled && agent.paired) {
        var advanced by remember { mutableStateOf(false) }
        val management = if (agent.management.allowed) "已开启" else "已关闭"
        val diagnostic = when {
            !agent.remoteDiagnostic.allowed -> "已关闭"
            !agent.management.allowed || agent.rich.start <= 0 -> "已暂停"
            else -> "已开启"
        }
        Text("后台管理$management · 通知诊断$diagnostic", style = MaterialTheme.typography.bodySmall)
        if (BuildConfig.STORAGE_TEST) Text("TEST · 定向存储诊断随后台通知诊断开关启停。仅回传近 7 天授权范围的系统彩信结构、创建应用、订阅和图片通知变化，不额外发送正文、地址或文件。",style=MaterialTheme.typography.bodySmall)
        TextButton(onClick = { advanced = !advanced }) {
            Text(if (advanced) "收起高级设置" else "高级设置")
        }
        if (advanced) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("允许管理员请求同步和自检", Modifier.weight(1f))
                Switch(checked = agent.management.allowed, onCheckedChange = {
                    agent.management.allow(it)
                    change()
                })
            }
            Text("仅在已授权范围内同步、刷新自检和 SIM、检查连接或检查更新。保持连接会使用少量流量，关闭后仍按原计划自动同步。",
                style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("允许后台通知诊断", Modifier.weight(1f))
                Switch(checked=agent.remoteDiagnostic.allowed, enabled=agent.management.allowed,
                    onCheckedChange={ agent.remoteDiagnostic.allow(it); change() })
            }
            Text("已启用管理和图文同步时默认开启，可随时关闭。管理员可对指定 ln.run 短码发起最多 15 分钟的测试。仅回传状态、命中次数、附件线索和过滤原因等计数，保留在后台历史中。可在下方停止，不上传诊断日志或额外正文。",
                style=MaterialTheme.typography.bodySmall)
        }
        agent.prefs.getString("lastRefresh", null)?.let {
            Text("上次管理请求 · $it", style = MaterialTheme.typography.bodySmall)
        }
    }
    val oldest = stats.optLong("oldest")
    if (oldest > 0) {
        val hours = (System.currentTimeMillis()-oldest)/3600000
        Text("旧版报告待传 ${stats.optInt("pending")} 轮 · ${stats.optLong("bytes")} B · 最早 $hours 小时" +
            when { hours >= 72 -> " · 异常"; hours >= 24 -> " · 请恢复同步"; else -> "" })
        Text(agent.prefs.getString("error","").orEmpty())
    }
    if (agent.enabled && agent.paired) Text("暂停后恢复只采集新消息，未传消息可能丢失。",style = MaterialTheme.typography.bodySmall)
    var confirmPause by remember { mutableStateOf(false) }
    if (confirmPause) AlertDialog(
        onDismissRequest = { confirmPause = false },
        title = { Text("暂停同步？") },
        text = { Text("暂停会清空未传的通知和临时图片。恢复后从新起点采集，暂停期间的消息不会补传。") },
        confirmButton = { TextButton(onClick = {
            confirmPause = false
            agent.enable(false)
            change()
        }) { Text("确认暂停") } },
        dismissButton = { TextButton(onClick = { confirmPause = false }) { Text("取消") } }
    )
    var syncing by remember { mutableStateOf(false) }
    Row {
        if (!needsScope || agent.enabled) Button(onClick = {
            if (agent.enabled && agent.paired) confirmPause = true
            else { agent.enable(!agent.enabled); change() }
        }) {
            Text(if (agent.enabled) "暂停同步" else if (agent.paired) "恢复同步" else "继续登记")
        }
        if (agent.enabled) TextButton(enabled = !syncing, onClick = {
            syncing = true
            scope.launch {
                try { withContext(Dispatchers.IO) { agent.sync(true) } }
                finally { syncing = false }
            }
        }) { Text(if (syncing) "同步中…" else "立即同步") }
    }
}
