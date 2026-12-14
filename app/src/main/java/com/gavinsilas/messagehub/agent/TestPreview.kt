package com.gavinsilas.messagehub.agent

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun testTime(time: Long): String = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(time))

@Composable
private fun Choice(label: String, value: String?, options: List<String>, enabled: Boolean, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(enabled = enabled, onClick = { expanded = true }) { Text("$label · ${value ?: "未核实"} ▾") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (option in options) {
                DropdownMenuItem(text = { Text(option) }, onClick = {
                    select(option)
                    expanded = false
                })
            }
        }
    }
}

@Composable
fun TestPreview(round: TestRound, deviceId: String, onClose: () -> Unit, sent: (Long, Int) -> Unit) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf(round.samples.indices.toSet()) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val agent = Agent.get(context)
    var attachments by remember { mutableStateOf(emptySet<Long>()) }
    var sourceHashes by remember { mutableStateOf(emptyMap<Long, String>()) }
    var receivers by remember { mutableStateOf(emptyMap<Int, String>()) }
    var verified by remember { mutableStateOf(emptyMap<Int, String>()) }
    var rcs by remember { mutableStateOf(emptyMap<Int, String>()) }
    var note by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    Dialog(onDismissRequest = { if (!sending) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().padding(14.dp)) {
                Text("原始报告 · ${selected.size} / ${round.samples.size} 条", style = MaterialTheme.typography.titleLarge)
                Text("发送到 $REPORT_HOST，包含 SIM 号码、原文、诊断字段和每条首张可读缩略图。合并通知可能含早前消息，请取消勾选无关记录。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                LazyColumn(Modifier.weight(1f)) {
                    item {
                        Text("${testTime(round.startedAt)} 至 ${testTime(round.through)}")
                        Text("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · ${deviceId.take(12)}")
                        if (!round.checks.readOk) Text("部分读取失败，返回设备页检查权限或重试。")
                        for (sim in round.sims) {
                            Text("SIM${sim.slot + 1} · ${sim.carrier} · SubId ${sim.id} · ${sim.number.ifBlank { "号码未知" }}")
                            Choice("RCS 状态", rcs[sim.id], listOf("未核实", "已连接", "未连接"), !sending) {
                                rcs = rcs + (sim.id to it)
                            }
                        }
                        OutlinedTextField(value = note, enabled = !sending, modifier = Modifier.fillMaxWidth(),
                            label = { Text("选填 · 原应用实收或漏采情况") },
                            placeholder = { Text("如 R05 在 SIM1 收到图片，未弹通知") },
                            onValueChange = { if (it.length <= 500) note = it }, maxLines = 4)
                        Text("原应用核实为选填。每条广播、收件箱和通知快照独立勾选。")
                        if (round.samples.isEmpty()) Text("本轮未发现样本，可以提交空报告记录本次自检。")
                        else TextButton(enabled = !sending, onClick = {
                            selected = if (selected.size == round.samples.size) emptySet() else round.samples.indices.toSet()
                        }) { Text(if (selected.size == round.samples.size) "取消全选" else "全选") }
                    }
                    itemsIndexed(round.samples) { index, sample ->
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = index in selected, enabled = !sending, onCheckedChange = {
                                selected = if (it) selected + index else selected - index
                            })
                            Choice("原应用", verified[index],
                                listOf("未核实", "SMS", "垃圾箱 SMS", "MMS", "RCS 文字", "RCS 图片", "RCS 商业卡片"), !sending) {
                                verified = verified + (index to it)
                            }
                        }
                        OutlinedTextField(value = receivers[index].orEmpty(), singleLine = true,
                            enabled = !sending && index in selected, modifier = Modifier.fillMaxWidth(),
                            label = { Text("实收号码 · 5 至 15 位数字，可留空") },
                            onValueChange = { if (it.matches(Regex("[+]?[0-9]{0,15}"))) receivers = receivers + (index to it) })
                        SampleCard(sample)
                        for (part in sample.parts) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = part.id in attachments, enabled = !sending && index in selected,
                                    onCheckedChange = { attachments = if (it) attachments + part.id else attachments - part.id })
                                Text("另行上传完整接收文件 · 部件 ${part.id}（上限 32 MiB）")
                            }
                            if (part.id in attachments) OutlinedTextField(value = sourceHashes[part.id].orEmpty(),
                                enabled = !sending && index in selected,
                                onValueChange = { if (it.matches(Regex("[a-fA-F0-9]{0,64}"))) sourceHashes = sourceHashes + (part.id to it.lowercase()) },
                                label = { Text("可选 · 发送源文件 A 的 SHA-256") })
                        }
                    }
                }
                if (!agent.paired || !agent.enabled) Text("请先在设备页认领并开启同步")
                else Text("确认后自动重试待传任务，暂停同步可停止后续重试。", style = MaterialTheme.typography.bodySmall)
                if (selected.size > 275) Text("每轮最多提交 275 条，请减少勾选")
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !sending, onClick = onClose) { Text("返回") }
                    Button(modifier = Modifier.weight(1f), enabled = agent.paired && agent.enabled && selected.size <= 275 && !sending && (selected.isNotEmpty() || round.samples.isEmpty()) &&
                            selected.all { receivers[it].isNullOrBlank() || receivers[it]!!.matches(Regex("[+]?[0-9]{5,15}")) },
                        onClick = {
                            val rows = selected
                            val notes = verified
                            val states = rcs
                            val observation = note
                            sending = true
                            error = ""
                            scope.launch {
                                try {
                                    val id = withContext(Dispatchers.IO) {
                                        val body = round.payload(deviceId, "${Build.MANUFACTURER} ${Build.MODEL}",
                                            Build.VERSION.RELEASE, Build.VERSION.SDK_INT, rows, notes, states, observation,
                                            receivers, context::reportPreview)
                                        if (body.toByteArray().size > 8 * 1024 * 1024) throw IOException("HTTP 413")
                                        val files = rows.flatMap { round.samples[it].parts }.map { it.id }
                                            .filter { it in attachments }.associateWith { sourceHashes[it].orEmpty().ifEmpty { "unknown" } }
                                        if (files.values.any { it != "unknown" && it.length != 64 }) throw IOException("source")
                                        agent.queue.submit(body,files)
                                    }
                                    sent(id, rows.size)
                                } catch (e: IOException) {
                                    error = when (e.message) {
                                        "HTTP 413" -> "超过 8 MiB，请减少勾选的样本"
                                        "source" -> "源文件摘要需要 64 位，或留空"
                                        "large" -> "单张附件超过 32 MiB，未加入队列"
                                        "capacity" -> "存储空间不足，未加入队列"
                                        "HTTP 401" -> "设备签名验证失败"
                                        else -> "附件不可读或保存失败，未加入队列，请重试"
                                    }
                                } catch (_: JSONException) {
                                    error = "报告或回执格式异常，请重试"
                                } finally {
                                    sending = false
                                }
                            }
                        }) { Text(if (sending) "发送中…" else "确认发送原始报告（${selected.size}）") }
                }
            }
        }
    }
}
