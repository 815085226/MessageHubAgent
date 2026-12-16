package com.gavinsilas.messagehub.agent

import android.content.Context
import android.content.pm.PackageManager

enum class Probe(val server: String, val token: String) {
    UNCHECKED("未检测", "未检测"),
    OK("连接正常", "有效"),
    UNAUTHORIZED("已连接", "验证失败"),
    UNREACHABLE("连接失败", "无法验证"),
    ERROR("响应异常", "无法验证"),
    UNCONFIGURED("未检测", "未配置")
}

@Suppress("DEPRECATION")
fun Context.hasEnabledApp(name: String) = try {
    packageManager.getApplicationInfo(name, 0).enabled
} catch (_: PackageManager.NameNotFoundException) {
    false
}
