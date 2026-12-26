// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive

/** Auto-classifies newly installed apps and immediately suspends them if their group is already locked. */
class PackageInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REPLACED) return
        val pkg = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return
        context.museDive.appLock.onPackageInstalled(pkg)
    }
}

/** Restores MuseLinkService on boot or watchdog alarm ping and flags reboot_needs_adb until ADB starts the server. */
class BootAndWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.museDive
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                app.appLock.recordAlert(
                    "reboot_needs_adb",
                    "Phone rebooted: already-suspended apps stay suspended, run ADB start command to re-enable embedded server.",
                )
                if (app.prefs.agreed.value && app.prefs.shouldRun && !MuseLinkService.running.value) {
                    MuseLinkService.start(context)
                }
            }
            ACTION_WATCHDOG_RESTART -> {
                if (app.prefs.agreed.value && app.prefs.shouldRun && !MuseLinkService.running.value) {
                    app.appLock.recordAlert("service_restarted", "MuseLinkService restarted by watchdog.")
                    MuseLinkService.start(context)
                }
            }
        }
    }

    companion object {
        const val ACTION_WATCHDOG_RESTART = "gg.neighbor.musedive.WATCHDOG_RESTART"
    }
}
