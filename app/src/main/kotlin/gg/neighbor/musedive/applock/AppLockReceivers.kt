// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive

/** Auto-classifies newly installed apps and immediately suspends them if their group or lock-all is active. */
class PackageInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REPLACED) return
        val pkg = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return
        context.museDive.appLock.onPackageInstalled(pkg)
    }
}

/**
 * Handles reboot recovery, watchdog restart, local night-lock/morning-unlock schedule alarms,
 * Doze sleep keepalive pings, and clock/timezone tamper detection.
 */
class BootAndWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.museDive
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                if (!app.appLock.isParentDevice()) {
                    val pending = runCatching { goAsync() }.getOrNull()
                    app.appLock.onBootCompleted { runCatching { pending?.finish() } }
                }
                if (app.prefs.agreed.value && app.prefs.shouldRun && !MuseLinkService.running.value) {
                    MuseLinkService.start(context)
                }
            }
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                if (!app.appLock.isParentDevice()) {
                    val pending = runCatching { goAsync() }.getOrNull()
                    app.appLock.onSystemClockChanged(intent.action ?: "time_changed") {
                        runCatching { pending?.finish() }
                    }
                }
            }
            ACTION_WATCHDOG_RESTART -> {
                if (app.prefs.agreed.value && app.prefs.shouldRun && !MuseLinkService.running.value) {
                    if (!app.appLock.isParentDevice()) {
                        app.appLock.recordAlert("service_restarted", "MuseLinkService restarted by watchdog.")
                    }
                    MuseLinkService.start(context)
                }
            }
            LockScheduleManager.ACTION_SCHEDULE_NIGHT_LOCK -> {
                if (!app.appLock.isParentDevice()) {
                    val wl = holdBriefWakeLock(context, "musedive:night_lock", 15_000L)
                    val pending = runCatching { goAsync() }.getOrNull()
                    app.appLock.onScheduledNightLockAlarm {
                        runCatching { if (wl?.isHeld == true) wl.release() }
                        runCatching { pending?.finish() }
                    }
                }
            }
            LockScheduleManager.ACTION_SCHEDULE_MORNING_UNLOCK -> {
                if (!app.appLock.isParentDevice()) {
                    val wl = holdBriefWakeLock(context, "musedive:morning_unlock", 15_000L)
                    val pending = runCatching { goAsync() }.getOrNull()
                    app.appLock.onScheduledMorningUnlockAlarm {
                        runCatching { if (wl?.isHeld == true) wl.release() }
                        runCatching { pending?.finish() }
                    }
                }
            }
            LockScheduleManager.ACTION_KEEPALIVE_PING -> {
                if (!app.appLock.isParentDevice() && app.prefs.agreed.value && app.prefs.shouldRun) {
                    holdBriefWakeLock(context, "musedive:keepalive", 12_000L)
                    val svc = MuseLinkService.instance
                    if (svc != null) {
                        svc.onSleepKeepalivePing()
                    } else {
                        MuseLinkService.start(context)
                    }
                    LockScheduleManager.scheduleKeepalivePing(context)
                }
            }
        }
    }

    private fun holdBriefWakeLock(context: Context, tag: String, timeoutMs: Long): PowerManager.WakeLock? =
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java) ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }.getOrNull()

    companion object {
        const val ACTION_WATCHDOG_RESTART = "gg.neighbor.musedive.WATCHDOG_RESTART"
    }
}
