package com.gavinsilas.messagehub.agent

import android.Manifest.permission.*
import android.app.NotificationManager
import android.content.ComponentName
import androidx.core.app.NotificationManagerCompat
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.PowerManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.core.net.toUri
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Ink = Color(0xFF123B41)
private val Mint = Color(0xFF90F2CD)
private val Muted = Color(0xFF52696C)
private val Paper = Color(0xFFF2F6F5)
private val Accent = Color(0xFF006958)

class MainActivity : ComponentActivity() {
    private var refresh by mutableIntStateOf(0)
    private var screenActive by mutableStateOf(false)
    private val agent by lazy { Agent.get(this) }

    override fun onPause() {
        screenActive = false
        super.onPause()
    }
    private val db by lazy { Diagnostics.get(this) }

    override fun onResume() {
        super.onResume()
        screenActive = true
        db.tidy()
        agent.sms.boundary()
        agent.rich.boundary()
        refresh++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Accent, surface = Color.White,
                onSurface = Ink, secondaryContainer = Color(0xFFCAF3E4))) {
                Dashboard()
            }
        }
    }

    private fun fileSettings() {
        if (Build.VERSION.SDK_INT < 30) return
        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            "package:$packageName".toUri())
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            openSettings(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        } catch (_: SecurityException) {
            Toast.makeText(this, "请在系统设置中打开所有文件访问权限", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSettings(action: String) {
        val intent = Intent(action)
        if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) intent.data = "package:$packageName".toUri()
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "请在系统设置中手动检查此项", Toast.LENGTH_LONG).show()
        }
    }

    @Composable
    private fun Dashboard() {
        val connected by db.listening.collectAsState()
        val permissions = remember(refresh) {
            setOf(READ_PHONE_STATE, READ_PHONE_NUMBERS, READ_SMS, RECEIVE_SMS).filter { allowed(it) }
        }
        val linkState by agent.state.collectAsState()
        key(agent.enabled) { Monitor(agent, screenActive, READ_PHONE_STATE in permissions, refresh) }
        val notificationAccess = remember(refresh) {
            if (Build.VERSION.SDK_INT >= 27) {
                getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(
                    ComponentName(this, MessageListener::class.java)
                ) == true
            } else packageName in NotificationManagerCompat.getEnabledListenerPackages(this)
        }
        val batteryExempt = remember(refresh) {
            getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
        }
        val messages = remember(refresh) { hasEnabledApp("com.google.android.apps.messaging") }
        val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refresh++
        }
        val enrollment = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refresh++
            if (!notificationAccess) openSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
        var sims by remember { mutableStateOf(emptyList<Sim>()) }
        LaunchedEffect(refresh,linkState) {
            sims = withContext(Dispatchers.IO) { this@MainActivity.snapshot() }
        }
        val scope = rememberCoroutineScope()
        var checking by remember { mutableStateOf(false) }
        var probe by remember(agent.paired) { mutableStateOf(Probe.UNCHECKED) }
        val smsReady = READ_SMS in permissions &&
            RECEIVE_SMS in permissions && READ_PHONE_STATE in permissions
        val ready = smsReady && notificationAccess && connected
        var expanded by rememberSaveable { mutableStateOf(false) }

        Column(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().background(Ink).padding(18.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Message Hub", color = Color.White, fontWeight = FontWeight.Bold,
                    fontSize = 21.sp, modifier = Modifier.weight(1f))
                Text("v${BuildConfig.VERSION_NAME}",color = Mint)
            }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Panel {
                    DeviceLink(agent, authorize = {
                        agent.authorizeCollection()
                        refresh++
                        enrollment.launch(arrayOf(READ_SMS, RECEIVE_SMS, READ_PHONE_STATE, READ_PHONE_NUMBERS))
                    }) { refresh++ }
                }
                Panel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Heading("设备与权限")
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "收起" else "查看详情")
                        }
                    }
                    Hint("安装编号  ${db.installationId.take(12).chunked(4).joinToString(" ")}")
                    CheckRow("通知监听", notificationAccess && connected, "已连接",
                        if (notificationAccess) "等待连接" else "未授权")
                    CheckRow("短信与卡槽", smsReady, "已授权", "权限不足")
                    if (Build.VERSION.SDK_INT >= 30) {
                        val files = remember(refresh) { android.os.Environment.isExternalStorageManager() }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("所有文件访问（可选）", Modifier.weight(1f))
                            TextButton(onClick = { fileSettings() }) {
                                Text(if (files) "已授权 · 管理" else "未授权 · 去授权")
                            }
                        }
                        Hint("允许读写共享存储中的文件。通知诊断无需此权限，本版不会扫描或上传共享目录。")
                    }
                    if (!ready || expanded) {
                        HorizontalDivider()
                        Permission("卡槽与订阅", READ_PHONE_STATE in permissions) { request.launch(arrayOf(READ_PHONE_STATE)) }
                        Permission("读取本机号码（可选）", READ_PHONE_NUMBERS in permissions) { request.launch(arrayOf(READ_PHONE_NUMBERS)) }
                        Permission("读取短信", READ_SMS in permissions) { request.launch(arrayOf(READ_SMS)) }
                        Permission("接收短信", RECEIVE_SMS in permissions) { request.launch(arrayOf(RECEIVE_SMS)) }
                        Permission("通知使用权", notificationAccess) {
                            openSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        }
                        if (notificationAccess && !connected) {
                            TextButton(onClick = { openSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }) {
                                Text("检查通知监听设置")
                            }
                        }
                        TextButton(onClick = { openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) }) {
                            Text("打开应用设置")
                        }
                    }
                    if (!messages) Hint("未检测到已启用的 Google 信息，请检查应用设置。")
                    if (READ_PHONE_STATE in permissions && sims.isEmpty()) Hint("未读到活动 SIM 卡。")
                    if (expanded) {
                        Hint("同步诊断包括系统版本、默认短信应用类别、省电与自动时间状态、MMS 记录数量及通知图片来源。仅在本机比对号码和 SIM 标签，上传卡槽和订阅线索供后台推定图文接收号码。不上传原始标签和附件地址。")
                        Hint("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
                        sims.forEach { sim ->
                            Text("SIM ${sim.slot+1} · ${sim.carrier} · " +
                                if (sim.number.isBlank()) "号码未知" else "尾号 ${sim.number.takeLast(4)}")
                        }
                        CheckRow("电池优化", batteryExempt, "已豁免", "可能延迟后台同步")
                        TextButton(onClick = { openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }) {
                            Text("查看电池优化设置")
                        }
                        if (agent.paired) {
                            Hint("服务器 ${probe.server} · 设备签名 ${probe.token}")
                            OutlinedButton(enabled = !checking, onClick = {
                                checking = true
                                scope.launch {
                                    probe = withContext(Dispatchers.IO) { agent.checkServer() }
                                    checking = false
                                    refresh++
                                }
                            }) { Text(if (checking) "检查中…" else "检查连接") }
                        }
                    }
                }
                if (agent.paired) {
                    Panel { LinkTestPanel(connected && notificationAccess && agent.rich.start > 0) }
                    Panel { UpdatePanel(agent) }
                }
            }
        }
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(16.dp), color = Color.White) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content)
    }
}

@Composable
private fun Heading(label: String) {
    Text(label, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = Ink)
}

@Composable
private fun Hint(label: String) {
    Text(label, color = Muted, fontSize = 13.sp, lineHeight = 20.sp)
}

@Composable
private fun CheckRow(label: String, ok: Boolean, yes: String, no: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Text(if (ok) yes else no, color = if (ok) Accent else Color(0xFF99520A))
    }
}

@Composable
private fun Permission(label: String, granted: Boolean, open: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        if (granted) Text("已授权", color = Accent, modifier = Modifier.padding(vertical = 6.dp))
        else TextButton(onClick = open) { Text("未授权 · 去授权", color = Color(0xFFAA4026)) }
    }
}

@Composable
private fun LinkTestPanel(ready: Boolean) {
    Heading("通知采集诊断")
    val result by linkTest.result.collectAsState()
    var input by remember { mutableStateOf("") }
    Hint("仅在本机比对 Google 信息通知和系统 MMS。测试 15 分钟，不额外保存正文、号码或图片。进程结束后结果清空。")
    if (!ready) Hint("请先连接通知监听并开启图文同步。")
    val r = result
    if (r == null) {
        val code = testCode(input)
        OutlinedTextField(input, { input = it.take(256) }, Modifier.fillMaxWidth(),
            label = { Text("ln.run 短链或唯一短码（区分大小写）") }, singleLine = true,
            isError = input.isNotEmpty() && code == null)
        Button(enabled = ready && code != null, onClick = {
            code?.let { linkTest.start(it,System.currentTimeMillis()) }
            input = ""
        }) { Text("开始测试") }
        return
    }
    var now by remember(r.start) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(r.end) {
        while (now < r.end) {
            kotlinx.coroutines.delay(1000)
            now = System.currentTimeMillis()
        }
        if (linkTest.result.value?.start == r.start) linkTest.stop(now)
    }
    val seconds = (r.end - now + 999) / 1000
    Text(if (seconds > 0) "测试中 · 剩余 ${seconds/60} 分 ${seconds%60} 秒" else "测试已结束")
    Text("Google 信息回调 ${r.callbacks} 次 · 命中 ${r.hits} 次 · 补查命中 ${r.checks} 次")
    if (r.gaps > 0) Hint("监听曾断开，可能漏掉通知。")
    if (r.hits == 0 && r.checks == 0) Hint(if (r.callbacks == 0)
        "尚未观察到 Google 信息回调。" else "收到过通知，但可见内容未命中短码。可能是其他通知或内容被隐藏。")
    Row {
        if (seconds > 0) TextButton(onClick = { now = System.currentTimeMillis(); linkTest.stop(now) }) { Text("停止测试") }
        TextButton(onClick = { linkTest.clear() }) { Text("清空并重测") }
    }
    r.log.forEach { Hint(it) }
}
