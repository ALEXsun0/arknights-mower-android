package com.aliothmoon.maameow.mower

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

internal object VendorSettings {
    val huaweiOrHonor get() = listOf(Build.MANUFACTURER, Build.BRAND).any {
        it.equals("huawei", true) || it.equals("honor", true)
    }
    val xiaomi get() = Build.MANUFACTURER.equals("xiaomi", true) ||
        Build.BRAND.lowercase() in setOf("xiaomi", "redmi", "poco")

    fun candidates(vendor: String) = when (vendor.lowercase()) {
        "xiaomi", "redmi", "poco" -> listOf(
            "com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity")
        "oppo", "realme", "oneplus" -> listOf(
            "com.oplus.safecenter/com.oplus.safecenter.startupapp.StartupAppListActivity",
            "com.coloros.safecenter/com.coloros.safecenter.startupapp.StartupAppListActivity")
        "vivo", "iqoo" -> listOf(
            "com.vivo.permissionmanager/com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure/com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
        "huawei", "honor" -> listOf(
            "com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.hihonor.systemmanager/com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        else -> emptyList()
    }

    fun open(activity: Activity) {
        for (name in (candidates(Build.MANUFACTURER) + candidates(Build.BRAND)).distinct()) {
            val component = android.content.ComponentName.unflattenFromString(name) ?: continue
            if (runCatching { activity.startActivity(Intent().setComponent(component)) }.isSuccess) return
        }
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.packageName))
        runCatching { activity.startActivity(details) }.onFailure {
            android.widget.Toast.makeText(activity, "请从系统设置打开应用管理", android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
