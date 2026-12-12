package com.gavinsilas.messagehub.agent

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject

enum class Probe(val server: String, val token: String) {
    UNCHECKED("未检测", "未检测"),
    OK("连接正常", "有效"),
    UNAUTHORIZED("已连接", "验证失败"),
    UNREACHABLE("连接失败", "无法验证"),
    ERROR("响应异常", "无法验证"),
    UNCONFIGURED("未检测", "未配置")
}

data class SelfCheck(
    val phoneState: Boolean,
    val phoneNumbers: Boolean,
    val readSms: Boolean,
    val receiveSms: Boolean,
    val notifications: Boolean,
    val listener: Boolean,
    val recording: Boolean,
    val batteryExempt: Boolean,
    val googleMessages: Boolean,
    val whatsapp: Boolean,
    val readOk: Boolean,
    val probe: Probe
) {
    val granted get() = listOf(phoneState, phoneNumbers, readSms, receiveSms, notifications).count { it }

    fun status(sims: List<Sim>): String = when {
        !phoneState || !readSms || !receiveSms || !notifications || !listener ||
            !recording || !readOk || sims.isEmpty() -> "未就绪"
        !phoneNumbers || sims.size == 1 || sims.any { it.number.isBlank() } ||
            !batteryExempt || !googleMessages || !whatsapp -> "待核实"
        else -> "已就绪"
    }

    fun json(): JSONObject = JSONObject()
        .put("phoneState", phoneState).put("phoneNumbers", phoneNumbers)
        .put("readSms", readSms).put("receiveSms", receiveSms)
        .put("notifications", notifications).put("listener", listener)
        .put("recording", recording).put("batteryExempt", batteryExempt)
        .put("googleMessages", googleMessages).put("whatsapp", whatsapp)
        .put("readOk", readOk).put("probe", probe.name.lowercase())
}

@Suppress("DEPRECATION")
fun Context.hasEnabledApp(name: String) = try {
    packageManager.getApplicationInfo(name, 0).enabled
} catch (_: PackageManager.NameNotFoundException) {
    false
}
