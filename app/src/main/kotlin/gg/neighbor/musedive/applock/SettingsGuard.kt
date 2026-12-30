// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lightweight Settings / PackageInstaller page detector for [gg.neighbor.musedive.a11y.PilotAccessibilityService].
 * Leaves normal Settings pages (Wi-Fi, Bluetooth, Display, Sound) untouched and only intercepts pages
 * that can uninstall, force-stop, disable Accessibility/overlay, or deactivate Device Admin for MuseDive.
 */
object SettingsGuard {
    private val GUARDED_PACKAGES = setOf(
        "com.android.settings",
        "com.huawei.systemmanager",
        "com.hihonor.systemmanager",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.lool",
        "com.samsung.android.packageinstaller",
        "moe.shizuku.privileged.api",
    )

    private val APP_IDENTIFIERS = listOf("musedive", "gg.neighbor.musedive")
    private val SHIZUKU_IDENTIFIERS = listOf("shizuku", "moe.shizuku.privileged.api")
    private val SHIZUKU_STOP_WORDS = listOf(
        "wireless debugging", "usb debugging", "developer options", "revoke usb",
        "stop shizuku", "stop service", "无线调试", "usb调试", "开发人员选项", "停止服务", "撤销usb",
    )

    private val UNINSTALL_WORDS = listOf("uninstall", "delete app", "卸载")
    private val FORCE_STOP_WORDS = listOf("force stop", "clear data", "clear storage", "强行停止", "清除数据", "停用")
    private val DEVICE_ADMIN_WORDS = listOf("device admin", "admin app", "deactivate", "设备管理", "取消激活")
    private val ACCESSIBILITY_WORDS = listOf("accessibility", "use musedive", "无障碍", "辅助功能", "已安装的服务")
    private val OVERLAY_WORDS = listOf("appear on top", "display over", "draw over", "app launch", "悬浮窗", "应用启动管理")
    private val USAGE_ACCESS_WORDS = listOf("usage access", "usage data access", "permit usage access", "使用情况访问", "有权查看使用情况")
    private val BATTERY_WORDS = listOf("battery optimization", "battery usage", "background restriction", "restrict background", "电池优化", "后台限制", "耗电保护")
    private val DATE_TIME_WORDS = listOf("date & time", "date and time", "set time", "set date", "time zone", "set time automatically", "日期和时间", "设置时间", "设置日期", "时区")

    fun isGuardedHostPackage(packageName: String?): Boolean =
        packageName != null && packageName in GUARDED_PACKAGES

    /**
     * Inspects up to 120 visible nodes in the active Settings/Installer/Shizuku window.
     * Returns a tamper tag (`uninstall`, `force_stop`, `device_admin`, `accessibility_settings`, `overlay_settings`,
     * `usage_access_settings`, `battery_settings`, `date_time`, or `shizuku_tamper`) or null if this page does not threaten MuseDive.
     */
    fun detectTamperTarget(packageName: String?, root: AccessibilityNodeInfo?, eventText: String = ""): String? {
        if (!isGuardedHostPackage(packageName)) return null
        if (packageName == "moe.shizuku.privileged.api") return "shizuku_tamper"
        val collected = StringBuilder(eventText.lowercase())
        if (root != null) {
            val budget = intArrayOf(120)
            collectText(root, collected, budget)
        }
        val text = collected.toString()
        if (text.isBlank()) return null

        val mentionsMuseDive = APP_IDENTIFIERS.any { it in text }
        if (!mentionsMuseDive) {
            if (SHIZUKU_IDENTIFIERS.any { it in text } &&
                (UNINSTALL_WORDS.any { it in text } || FORCE_STOP_WORDS.any { it in text })
            ) {
                return "shizuku_tamper"
            }
            if (SHIZUKU_STOP_WORDS.any { it in text }) {
                return "shizuku_tamper"
            }
            if (DATE_TIME_WORDS.any { it in text }) {
                return "date_time"
            }
            return null
        }

        return when {
            DEVICE_ADMIN_WORDS.any { it in text } -> "device_admin"
            ACCESSIBILITY_WORDS.any { it in text } -> "accessibility_settings"
            USAGE_ACCESS_WORDS.any { it in text } -> "usage_access_settings"
            UNINSTALL_WORDS.any { it in text } -> "uninstall"
            FORCE_STOP_WORDS.any { it in text } -> "force_stop"
            OVERLAY_WORDS.any { it in text } -> "overlay_settings"
            BATTERY_WORDS.any { it in text } -> "battery_settings"
            else -> null
        }
    }

    private fun collectText(node: AccessibilityNodeInfo, out: StringBuilder, budget: IntArray) {
        if (budget[0]-- <= 0 || out.length > 4_000) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let {
            out.append(' ').append(it.lowercase())
        }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let {
            out.append(' ').append(it.lowercase())
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectText(child, out, budget)
        }
    }
}
