package com.gavinsilas.messagehub.agent

import android.Manifest.permission.*
import android.app.NotificationManager
import android.content.ComponentName
import androidx.core.app.NotificationManagerCompat
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.PowerManager
import android.net.Uri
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import org.json.JSONException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    private fun openSettings(action: String) {
        val intent = Intent(action)
        if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) intent.data = "package:$packageName".toUri()
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "请在系统设置中手动检查此项", Toast.LENGTH_LONG).show()
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Dashboard() {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var active by remember { mutableStateOf(db.recording) }
        var sims by remember { mutableStateOf(emptyList<Sim>()) }
        var mmsLimit by remember { mutableIntStateOf(15) }
        var history by remember { mutableStateOf(emptyList<Sample>()) }
        var events by remember { mutableStateOf(emptyList<Sample>()) }
        var errors by remember { mutableStateOf(emptyList<String>()) }
        var confirmClear by remember { mutableStateOf(false) }
        var destination by remember { mutableStateOf<Uri?>(null) }
        var busy by remember { mutableStateOf(true) }
        var checking by remember { mutableStateOf(false) }
        var probe by remember {
            mutableStateOf(if (!agent.paired) Probe.UNCONFIGURED else Probe.UNCHECKED)
        }
        val scope = rememberCoroutineScope()
        var sending by remember { mutableStateOf(false) }
        var testStart by remember { mutableLongStateOf(db.testStart) }
        var preparing by remember { mutableStateOf(false) }
        var preview by remember { mutableStateOf<TestRound?>(null) }
        var testReceipt by rememberSaveable { mutableStateOf("") }
        var receipt by rememberSaveable { mutableStateOf("") }
        val revision by db.revision.collectAsState()
        val connected by db.listening.collectAsState()
        val permissions = remember(refresh) {
            setOf(READ_PHONE_STATE, READ_PHONE_NUMBERS, READ_SMS, RECEIVE_SMS).filter { allowed(it) }
        }
        val linkState = agent.state.collectAsState().value
        key(agent.enabled) { Monitor(agent, screenActive, READ_PHONE_STATE in permissions, refresh, active) }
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
        val whatsapp = remember(refresh) { hasEnabledApp("com.whatsapp") }
        val checks = SelfCheck(
            phoneState = READ_PHONE_STATE in permissions, phoneNumbers = READ_PHONE_NUMBERS in permissions,
            readSms = READ_SMS in permissions, receiveSms = RECEIVE_SMS in permissions,
            notifications = notificationAccess, listener = notificationAccess && connected,
            recording = active, batteryExempt = batteryExempt, googleMessages = messages,
            whatsapp = whatsapp, readOk = errors.isEmpty(), probe = probe
        )
        val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refresh++
        }
        val enrollment = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refresh++
            if (!notificationAccess) openSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
        val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
            destination = it
        }
        LaunchedEffect(refresh) {
            busy = true
            val issues = mutableListOf<String>()
            fun <T> read(label: String, query: () -> List<T>): List<T> = try {
                query()
            } catch (e: RuntimeException) {
                issues += "$label 读取失败 · ${e.javaClass.simpleName}"
                emptyList()
            }
            sims = withContext(Dispatchers.IO) { read("SIM") { readSims() } }
            history = withContext(Dispatchers.IO) {
                if (allowed(READ_SMS)) {
                    (read("短信") { readSms() } + read("彩信") { readMms(mmsLimit) }).map { it.observed(sims, System.currentTimeMillis(), false) }.sortedByDescending { it.time }
                } else emptyList()
            }
            errors = issues
            if (preparing) {
                val latest = withContext(Dispatchers.IO) {
                    val inbox = if (allowed(READ_SMS)) read("短信") { readSms(testStart) } +
                        read("彩信") { readMms(since = testStart) } else emptyList()
                    db.events() + inbox.map { it.observed(sims, System.currentTimeMillis(), false) }
                }
                errors = issues
                val end = System.currentTimeMillis()
                preview = TestRound(testStart, end, sims, testSamples(latest, testStart, end),
                    checks.copy(listener = notificationAccess && connected, readOk = issues.isEmpty()))
                preparing = false
            }
            busy = false
        }
        val reportHistory = remember(history) { history.filter { it.kind == "SMS 收件箱" } +
            history.filter { it.kind == "MMS 收件箱" }.take(15) }
        LaunchedEffect(revision) {
            events = withContext(Dispatchers.IO) { db.events() }
        }
        LaunchedEffect(destination) {
            val uri = destination ?: return@LaunchedEffect
            val samples = events + reportHistory
            val message = try {
                withContext(Dispatchers.IO) {
                    val stream = contentResolver.openOutputStream(uri) ?: throw IOException()
                    stream.bufferedWriter().use { it.write(report(sims, samples, Build.VERSION.SDK_INT, selfCheck = checks, hasImage = { reportPreview(it) != null })) }
                }
                "已导出 ${samples.size} 条诊断样本"
            } catch (_: IOException) {
                "写入失败，请更换保存位置"
            } catch (_: SecurityException) {
                "没有该位置的写入权限"
            }
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            destination = null
        }

        Column(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
            Column(Modifier.fillMaxWidth().background(Ink).padding(horizontal = 20.dp, vertical = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Message Hub Agent", Modifier.weight(1f), color = Color.White,
                        fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("v${BuildConfig.VERSION_NAME}", color = Mint, fontSize = 13.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (active) "本机诊断记录已开启" else "本机诊断记录已关闭",
                        Modifier.weight(1f), color = Mint, fontSize = 14.sp)
                    Switch(checked = active, onCheckedChange = {
                        db.recording = it
                        active = it
                    }, colors = SwitchDefaults.colors(checkedTrackColor = Mint, checkedThumbColor = Ink))
                }
            }
            if (agent.enabled && agent.paired) {
                val smsSummary = when (agent.sms.mode) {
                    "on" -> when {
                        !agent.rich.confirmed -> "SMS 同步已开启 · 通知与图片待授权"
                        !notificationAccess || !connected -> "SMS 与彩信自动同步 · 通知监听未连接"
                        else -> "SMS、Google 信息通知与彩信图片同步至 $REPORT_HOST"
                    }
                    "permission" -> "SMS 同步待授权 · 请在设备页允许读取短信"
                    else -> "SMS 同步待确认 · 请在设备页确认同步范围"
                }
                Text(smsSummary,
                    Modifier.fillMaxWidth().background(Mint).padding(horizontal=16.dp, vertical=6.dp),
                    color = Ink,fontSize=12.sp)
            }
            PrimaryTabRow(selectedTabIndex = tab, containerColor = Color.White) {
                listOf("设备", "短信", "应用通知").forEachIndexed { index, name ->
                    Tab(selected = tab == index, onClick = { tab = index }, text = { Text(name) })
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (tab) {
                0 -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        Panel {
                            val status = when {
                                busy -> "读取中…"
                                !agent.rich.confirmed || !agent.sms.scopeConfirmed -> "待授权接入"
                                !agent.enabled -> "已暂停"
                                !agent.paired -> "待认领"
                                !checks.readSms || !checks.receiveSms || !checks.phoneState -> "缺少短信或电话权限"
                                !checks.listener -> "通知待连接"
                                sims.isEmpty() -> "未读到 SIM"
                                else -> "已就绪"
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Heading("设备自检")
                                Spacer(Modifier.weight(1f))
                                Text("同步 · $status", color = when (status) {
                                    "已就绪" -> Accent
                                    "缺少短信或电话权限" -> Color(0xFFAA4026)
                                    else -> Muted
                                }, fontWeight = FontWeight.Bold)
                            }
                            Text(db.installationId.take(12).chunked(4).joinToString(" "), style = MaterialTheme.typography.headlineMedium)
                            Hint("安装编号前 12 位 · 诊断权限 ${checks.granted}/5")
                            DeviceLink(agent, authorize = {
                                agent.authorizeCollection()
                                refresh++
                                enrollment.launch(arrayOf(READ_SMS, RECEIVE_SMS, READ_PHONE_STATE, READ_PHONE_NUMBERS))
                            }) { refresh++ }
                            HorizontalDivider()
                            LinearProgressIndicator(progress = { checks.granted / 5f }, modifier = Modifier.fillMaxWidth())
                            Hint("本机诊断记录可选，自动同步和号码核验无需开启诊断或提交报告。")
                            CheckRow("通知监听", checks.listener, "已连接",
                                if (notificationAccess) "已授权 · 等待连接" else "未授权")
                            HorizontalDivider()
                            val netColor = when {
                                checking || probe == Probe.UNCHECKED -> Muted
                                probe == Probe.OK -> Accent
                                else -> Color(0xFFAA4026)
                            }
                            Text(if (checking) "正在验证服务器和设备签名…"
                                else "上次检查 · 服务器 ${probe.server} · 设备签名 ${probe.token}", color = netColor)
                            Hint("重新检查会刷新本机数据并验证 $REPORT_HOST，不发送报告。")
                            OutlinedButton(enabled = !busy && !checking && !sending, onClick = {
                                refresh++
                                checking = true
                                scope.launch {
                                    probe = withContext(Dispatchers.IO) { agent.checkServer() }
                                    checking = false
                                }
                            }) { Text(if (checking) "检查中…" else "重新检查") }
                        }
                    }
                    item {
                        Panel {
                            Heading("SMS / RCS 原始测试")
                            Hint("仅在授权测试机使用。按样本时间筛选本轮短信、彩信和 Google 信息，确认后发送号码、正文、诊断字段和可读缩略图。")
                            if (testStart == 0L) {
                                Button(enabled = !sending && !busy, onClick = {
                                    db.recording = true
                                    active = true
                                    testStart = System.currentTimeMillis()
                                    db.testStart = testStart
                                    testReceipt = ""
                                }) { Text(if (active) "开始本轮" else "开启记录并开始本轮") }
                            } else {
                                Hint("本轮开始于 ${testTime(testStart)}。预览会自动刷新收件箱。")
                                if (!active) Hint("实时记录已关闭，可能漏掉广播和通知。")
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Button(enabled = !preparing && !busy && !checking && !sending, onClick = {
                                        preparing = true
                                        refresh++
                                    }) { Text(if (preparing) "正在读取…" else "预览本轮报告") }
                                    TextButton(enabled = !preparing, onClick = {
                                        db.testStart = 0
                                        testStart = 0
                                    }) { Text("取消本轮") }
                                }
                            }
                            Hint("结束或取消本轮后，顶部记录开关保持原状态。")
                            if (testReceipt.isNotEmpty()) Text(testReceipt, color = Accent)
                        }
                    }
                    items(errors) { Text(it, color = Color(0xFFAA4026)) }
                    item {
                        Panel {
                            Heading("诊断权限 · ${checks.granted}/5")
                            Permission("卡槽与订阅", checks.phoneState) { request.launch(arrayOf(READ_PHONE_STATE)) }
                            Permission("本机号码 · 建议", checks.phoneNumbers) { request.launch(arrayOf(READ_PHONE_NUMBERS)) }
                            Permission("读取短信", checks.readSms) { request.launch(arrayOf(READ_SMS)) }
                            Permission("接收短信", checks.receiveSms) { request.launch(arrayOf(RECEIVE_SMS)) }
                            Permission("通知使用权", checks.notifications) {
                                openSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            }
                            if (notificationAccess && !connected) {
                                TextButton(onClick = { openSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }) {
                                    Text("检查通知使用权设置")
                                }
                            }
                            Hint("若系统未弹出授权窗口，请到应用设置检查。Google 信息的消息通知用于自动同步。WhatsApp 通知仅在开启本机诊断时记录。")
                            TextButton(onClick = { openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) }) {
                                Text("打开应用设置")
                            }
                        }
                    }
                    item {
                        Panel {
                            Heading(Build.MANUFACTURER + " · " + Build.MODEL)
                            Hint("Android ${Build.VERSION.RELEASE}  /  API ${Build.VERSION.SDK_INT}")
                            CheckRow("活动 SIM", sims.size >= 2, "${sims.size} 张",
                                when {
                                    busy -> "读取中…"
                                    !checks.phoneState -> "卡槽权限未开"
                                    sims.isEmpty() -> "未读到活动订阅"
                                    else -> "1 张 · 请核实双卡"
                                })
                            sims.forEach { sim ->
                                HorizontalDivider()
                                Heading("SIM ${sim.slot + 1}   ${sim.carrier}")
                                Text("SubId ${sim.id}    " + sim.number.ifBlank {
                                    if (checks.phoneNumbers) "系统未提供号码" else "号码未授权"
                                })
                            }
                            TextButton(onClick = { refresh++ }) { Text("刷新设备和收件箱") }
                            HorizontalDivider()
                            CheckRow("Google 信息", messages, "已安装", "未检测到或未启用")
                            CheckRow("WhatsApp", whatsapp, "已安装", "未检测到或未启用")
                            CheckRow("电池优化 · 建议", batteryExempt, "已豁免", "未豁免")
                            if (!batteryExempt) {
                                TextButton(onClick = { openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) }) {
                                    Text("打开电池优化设置")
                                }
                            }
                            Hint("请在系统及原应用中核实厂商自启动、RCS 状态和两个 WhatsApp 账号，再用测试消息验证。")
                        }
                    }
                    item {
                        Panel {
                            Heading("本机记录 · ${events.size} / 200")
                            val bytes = events.sumOf { it.previewBytes }
                            Hint("可释放预览 $bytes B · 最多 ${agent.policy.optInt("days",3)} 天或 ${agent.policy.optInt("previewMiB",50)} MiB。不会删除系统消息和导出文件。")
                            TextButton(enabled = bytes > 0, onClick = { db.tidy(all = true) }) { Text("仅清理预览") }
                            ManualFile()
                            Hint("保留最近 200 条广播和通知快照，含可读取的图片缩略图。短信和 MMS 收件箱单独读取。")
                            Hint("报告含自检结果、时间、来源、长度和本次报告的标识代号，排除号码、正文、标题、Token 和图片。")
                            if (agent.paired && agent.enabled && linkState.isNotBlank()) {
                                Hint("发送至 $REPORT_HOST · 附带安装编号 ${db.installationId.take(12)}")
                                Button(enabled = !sending && !checking && !busy, onClick = {
                                    sending = true
                                    receipt = ""
                                    val samples = events + reportHistory
                                    val cards = sims
                                    scope.launch {
                                        try {
                                            val id = withContext(Dispatchers.IO) {
                                                agent.post("redacted",report(cards, samples, Build.VERSION.SDK_INT, db.installationId, checks) { reportPreview(it) != null }).getLong("id")
                                            }
                                            receipt = "已发送 ${samples.size} 条样本 · 报告 #$id"
                                        } catch (e: IOException) {
                                            receipt = "发送失败，请重试 · " + (e.message?.takeIf { it.startsWith("HTTP ") } ?: "网络异常")
                                        } catch (_: JSONException) {
                                            receipt = "未收到有效报告编号，请重试"
                                        } finally {
                                            sending = false
                                        }
                                    }
                                }) { Text(if (sending) "发送中…" else "发送脱敏报告（${events.size + reportHistory.size} 条）") }
                                if (receipt.isNotEmpty()) Hint(receipt)
                            }
                            OutlinedButton(enabled = !busy && !checking && destination == null, onClick = {
                                save.launch("MessageHub-${System.currentTimeMillis()}.json")
                            }) { Text("导出脱敏报告") }
                            TextButton(enabled = events.isNotEmpty(), onClick = { confirmClear = true }) {
                                Text("清空本机记录", color = Color(0xFFAA4026))
                            }
                        }
                    }
                }
                1 -> Feed(events.filter { it.kind == "SMS 广播" }, history, false, active, { mmsLimit += 15; refresh++ }) { refresh++ }
                2 -> Feed(events.filterNot { it.kind == "SMS 广播" }, emptyList(), true, active) { refresh++ }
            }
        }
        preview?.let { round ->
            TestPreview(round, db.installationId, onClose = { preview = null }) { id, count ->
                testReceipt = if (id == 0L) "已加入待传队列 · $count 条样本" else "原始报告 #$id · 已发送 $count 条样本"
                db.testStart = 0
                testStart = 0
                preview = null
            }
        }
        if (confirmClear) AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空诊断记录？") },
            text = { Text("删除本机记录的广播、通知和缩略图。系统收件箱保留原样。") },
            confirmButton = { TextButton(onClick = { db.clear(); confirmClear = false }) { Text("清空") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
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
private fun Feed(events: List<Sample>, history: List<Sample>, notifications: Boolean,
                 active: Boolean, more: () -> Unit = {}, refresh: () -> Unit) {
    val options = if (notifications) listOf("全部", "Google 信息", "WhatsApp", "WhatsApp Business")
        else listOf("全部", "SMS 广播", "SMS 收件箱", "MMS 收件箱")
    var filter by rememberSaveable(notifications) { mutableIntStateOf(0) }
    val samples = remember(events, history, filter) {
        (events + history).filter { filter == 0 || it.kind == options[filter] }.sortedByDescending { it.time }
    }
    Column {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEachIndexed { index, option ->
                FilterChip(selected = index == filter, onClick = { filter = index }, label = { Text(option) })
            }
        }
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Hint("${samples.size} 条样本 · " + if (active) "记录中" else "已暂停")
            Spacer(Modifier.weight(1f))
            if (!notifications && options[filter] == "MMS 收件箱") TextButton(onClick = more) { Text("更早彩信") }
            if (!notifications) TextButton(onClick = refresh) { Text("刷新收件箱") }
        }
        val tip = if (notifications)
            "每次通知更新单独记录。Google 信息的通知无法单独确认 RCS，WhatsApp 接收账号待核对。"
        else "报告默认取最近 60 条 SMS 和 15 条 MMS。广播与收件箱分开核对，进垃圾箱情况需在原应用确认。"
        Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { Hint(tip) }
        key(filter) {
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (samples.isEmpty()) item {
                    Panel {
                        Heading("暂无样本")
                        Hint(if (notifications) "在设备页授权通知使用权并开启记录，再发送一条测试消息。"
                            else "在设备页检查短信权限。开启记录后接收测试短信，或刷新读取历史记录。")
                    }
                }
                items(samples, key = { "${it.kind}:${it.eventId ?: it.fields["id"]}" }) { sample -> SampleCard(sample) }
            }
        }
    }
}

@Composable
internal fun SampleCard(sample: Sample) {
    var expanded by remember(sample) { mutableStateOf(false) }
    val time = remember(sample.time) {
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(sample.time))
    }
    Panel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(sample.kind, color = Accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Hint(time)
        }
        Heading(sample.title.ifBlank { "无标题或发件人" })
        if (sample.kind.startsWith("SMS") || sample.kind.startsWith("MMS")) {
            Hint("SubId ${sample.sub ?: "未知"} · ${sample.fields["slotEvidence"] ?: "历史快照缺失"}")
            sample.fields["numberCandidate"]?.let { Hint("系统候选 $it · 未核实") }
            sample.fields["recipientStatus"]?.let { Hint("收件地址 · $it") }
        }
        sample.fields["protocolEvidence"]?.let { Hint("协议 · $it") }
        Text(sample.body.ifBlank { "未取得正文" }, maxLines = if (expanded) Int.MAX_VALUE else 4,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (sample.previewBytes > 0 || sample.image != null) SampleImage(sample)
        for (part in sample.parts) key(part.id) { SampleImage(sample, part) }
        if (expanded) {
            HorizontalDivider()
            SelectionContainer {
                Hint(sample.fields.entries.joinToString("\n") { (name, value) -> "$name  $value" })
            }
        }
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起" else "查看诊断字段")
        }
    }
}
