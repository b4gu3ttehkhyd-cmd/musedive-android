// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import gg.neighbor.musedive.core.command.LauncherApp

/** Launcher apps (visible through the manifest's `<queries>`, without QUERY_ALL_PACKAGES) and the Home app. */
class AppLauncher(private val context: Context) {
    fun apps(): List<LauncherApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { LauncherApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.packageName to it.label }
    }

    /** Started from the accessibility service, which may open activities from the background. */
    fun launch(app: LauncherApp): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(app.packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun componentName(app: LauncherApp): String? =
        context.packageManager.getLaunchIntentForPackage(app.packageName)?.component?.flattenToShortString()

    fun homePackages(): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pm = context.packageManager
        val default = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        // With no default chosen the resolver itself answers; then every Home app counts.
        val all = pm.queryIntentActivities(intent, 0).map { it.activityInfo.packageName }.toSet()
        return if (default == null || default == "android") all else setOf(default)
    }
}
