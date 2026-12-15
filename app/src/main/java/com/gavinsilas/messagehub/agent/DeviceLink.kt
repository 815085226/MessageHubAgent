package com.gavinsilas.messagehub.agent

import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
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

private fun qr(code: String): Bitmap {
    val matrix = QRCodeWriter().encode("https://$REPORT_HOST/agents#code=$code", BarcodeFormat.QR_CODE, 360,360)
    return createBitmap(360,360).apply {
        for (i in 0 until 360) for (j in 0 until 360) this[i,j] = if (matrix[i,j]) 0xff102f32.toInt() else -1
    }
}

@Composable
fun Monitor(agent: Agent, online: Boolean, radioPermission: Boolean, refresh: Int, recording: Boolean) {
    if (!online || !agent.enabled) return
    val scope = rememberCoroutineScope()
    var signal by remember { mutableIntStateOf(0) }
    DisposableEffect(radioPermission) {
        val network = agent.context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { scope.launch { signal++ } }
        }
        network?.registerDefaultNetworkCallback(callback)
        val subs = agent.context.getSystemService(SubscriptionManager::class.java)
        @Suppress("DEPRECATION")
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                if (agent.enabled && agent.paired && (agent.db.recording || agent.sms.active)) {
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
            network?.unregisterNetworkCallback(callback)
            if (radioPermission) subs?.removeOnSubscriptionsChangedListener(listener)
        }
    }
    LaunchedEffect(refresh,signal,recording) {
        delay(350)
        while (isActive && agent.enabled) {
            withContext(Dispatchers.IO) { agent.sync(true) }
            delay(when {
                !agent.paired -> 10000L
                agent.policy.optBoolean("rack") -> 60000L
                else -> 900000L
            })
        }
    }
}

@Composable
fun DeviceLink(agent: Agent, change: () -> Unit) {
    val state by agent.state.collectAsState()
    val automatic by agent.sms.automatic.collectAsState()
    val smsStatus by agent.sms.status.collectAsState()
    val cfg = agent.config
    val scope = rememberCoroutineScope()
    var stats by remember { mutableStateOf(org.json.JSONObject()) }
    val revision by agent.db.revision.collectAsState()
    val queueVersion by agent.queue.changes.collectAsState()
    LaunchedEffect(state,revision,queueVersion) {
        stats = withContext(Dispatchers.IO) {
            agent.queue.stats().put("previews",agent.db.events().sumOf { it.previewBytes })
        }
    }
    Text(if (agent.paired) "${cfg.optString("asset")} · ${cfg.optString("team")}" else "设备认领",
        style = MaterialTheme.typography.titleLarge)
    Text("Message Hub · $REPORT_HOST",style = MaterialTheme.typography.bodySmall)
    if (!agent.paired && agent.enabled && cfg.has("code")) {
        val code = cfg.getString("code")
        Text(code.chunked(4).joinToString(" "), style = MaterialTheme.typography.headlineLarge)
        Image(remember(code) { qr(code).asImageBitmap() }, "配对二维码", Modifier.size(168.dp))
        Text("管理员扫码或输入短码 · 至 ${testTime(cfg.getLong("expires"))}")
    }
    if (agent.paired) {
        val lines = cfg.optJSONArray("lines")
        for (i in 0 until (lines?.length() ?: 0)) {
            val line = lines!!.getJSONObject(i)
            Text("SIM${line.getInt("slot")+1} · 尾号 ${line.getString("tail")} · " +
                if (line.getBoolean("verified")) "已核验" else "待核验")
        }
        Text(if (agent.policy.optBoolean("rack")) "前台值守 · 目标 60 秒" else "普通模式 · 约 15 分钟")
        if (cfg.has("seen")) Text("最后心跳 ${testTime(cfg.getLong("seen"))}")
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("自动同步新增 SMS",modifier = Modifier.weight(1f))
        Switch(checked = automatic, onCheckedChange = { agent.sms.choose(it); change() })
    }
    Text("登记后由管理员认领。认领并授权读取短信后，此开关会将新增普通短信的正文、发件人、时间及订阅信息发送到 $REPORT_HOST。关闭后不上传，重新开启只同步此后收到的短信。RCS、通知和图片仍需人工审核。",
        style = MaterialTheme.typography.bodySmall)
    if (automatic && agent.paired && agent.enabled && !agent.prefs.getBoolean("smsScopeShown",false)) {
        Button(onClick = { agent.enable(true); change() }) { Text("确认同步范围并继续") }
    }
    if (automatic && smsStatus.isNotBlank()) Text(smsStatus,style = MaterialTheme.typography.bodySmall)
    if (state.isNotBlank()) Text(state)
    if (agent.paired) {
        val policy = agent.policy
        val limit = policy.optLong("totalMiB",512)
        val bytes = stats.optLong("bytes")+stats.optLong("previews")
        Text("策略 v${policy.optInt("version")} · " + (if (policy.optBoolean("wifi")) "Wi-Fi 补传" else "联网补传"))
        Text("附件与队列 ${bytes / 1024} KiB / $limit MiB · 保留预览 ${policy.optInt("days",3)} 天",
            style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(progress = { (bytes.toFloat() / (limit * MIB)).coerceIn(0f,1f) },
            modifier = Modifier.fillMaxWidth())
        val hint = capacityHint(bytes,limit*MIB)
        if (hint.isNotBlank()) Text(hint,color = MaterialTheme.colorScheme.error)
        Text("换卡后在后台重新核验。原机重装前请先确认无待传任务。",style = MaterialTheme.typography.bodySmall)
    }
    val oldest = stats.optLong("oldest")
    if (oldest > 0) {
        val hours = (System.currentTimeMillis()-oldest)/3600000
        Text("待传 ${stats.optInt("pending")} 轮 · ${stats.optLong("bytes")} B · 最早 $hours 小时" +
            when { hours >= 72 -> " · 异常"; hours >= 24 -> " · 请恢复同步"; else -> "" })
        Text(agent.prefs.getString("error","").orEmpty())
    }
    if (agent.prefs.contains("lastReport")) Text("最后完成 #${agent.prefs.getLong("lastReport",0)}")
    Row {
        Button(onClick = { agent.enable(!agent.enabled); change() }) {
            Text(if (agent.enabled) "暂停同步" else if (agent.paired) "恢复同步" else "登记并开启同步")
        }
        if (agent.enabled) TextButton(onClick = {
            scope.launch { withContext(Dispatchers.IO) { agent.sync(true) }; change() }
        }) { Text("立即同步") }
    }
}
