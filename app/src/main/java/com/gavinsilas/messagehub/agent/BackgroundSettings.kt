package com.gavinsilas.messagehub.agent

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.net.toUri

internal enum class BackgroundPage { Startup, Power }

// Vendor screens are optional and may be private on a different OS release.
internal fun vendorPages(brand: String, page: BackgroundPage): List<String> {
    val maker = brand.lowercase()
    if (page == BackgroundPage.Power) return when (maker) {
        "vivo", "iqoo" -> listOf("com.vivo.abe/com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity")
        else -> emptyList()
    }
    return when (maker) {
        "oppo", "realme", "oneplus" -> listOf(
            "com.coloros.safecenter/com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.oppo.safe/com.oppo.safe.permission.startup.StartupAppListActivity"
        )
        "vivo", "iqoo" -> listOf("com.vivo.permissionmanager/.activity.BgStartUpManagerActivity")
        "xiaomi", "redmi", "poco" -> listOf("com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity")
        "huawei", "honor" -> listOf("com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity")
        else -> emptyList()
    }
}

internal fun Activity.openBackgroundPage(page: BackgroundPage) {
    val app = "package:$packageName".toUri()
    val candidates = (vendorPages(Build.MANUFACTURER, page) + vendorPages(Build.BRAND, page))
        .distinct().map { Intent().setComponent(android.content.ComponentName.unflattenFromString(it)) }
        .toMutableList()
    if (page == BackgroundPage.Power) {
        candidates += Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", app)
    }
    val fallback = candidates.size
    candidates += Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
    candidates += Intent(Settings.ACTION_SETTINGS)
    for ((index, intent) in candidates.withIndex()) {
        try {
            startActivity(intent)
            if (index >= fallback) {
                val hint = if (page == BackgroundPage.Startup) "请在应用管理中查找自启动或启动管理"
                    else "请在电池用量中查看后台活动或后台高耗电"
                Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
            }
            return
        } catch (_: ActivityNotFoundException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
    }
    Toast.makeText(this, "系统未提供可打开的设置页面", Toast.LENGTH_LONG).show()
}
