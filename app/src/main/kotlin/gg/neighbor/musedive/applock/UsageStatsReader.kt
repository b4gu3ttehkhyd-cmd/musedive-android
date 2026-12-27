// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import java.time.LocalDate
import java.time.ZoneId

/**
 * Reads exact midnight-aligned daily foreground usage per package from Android's [UsageStatsManager]
 * event stream (`queryEvents`), matching system Screen Time / Digital Wellbeing even across
 * Accessibility gaps, service restarts, mid-day reinstalls, and mid-day limit changes.
 */
object UsageStatsReader {
    data class UsageSnapshot(
        val granted: Boolean,
        val secondsByPackage: Map<String, Int>,
        val activeForegroundPackage: String?,
    )

    // Standard Android UsageEvents.Event type constants (safe across API 26–36 & HarmonyOS).
    private const val EVENT_RESUMED = 1 // MOVE_TO_FOREGROUND / ACTIVITY_RESUMED
    private const val EVENT_PAUSED = 2 // MOVE_TO_BACKGROUND / ACTIVITY_PAUSED
    private const val EVENT_SCREEN_NON_INTERACTIVE = 16
    private const val EVENT_KEYGUARD_SHOWN = 17
    private const val EVENT_STOPPED = 23 // ACTIVITY_STOPPED
    private const val EVENT_DEVICE_SHUTDOWN = 26
    private const val MIDNIGHT_LOOKBACK_MS = 3_600_000L

    fun hasPermission(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
        }.getOrDefault(AppOpsManager.MODE_ERRORED)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun readTodayForegroundSeconds(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        screenInteractive: Boolean = true,
    ): UsageSnapshot {
        if (!hasPermission(context)) {
            return UsageSnapshot(granted = false, secondsByPackage = emptyMap(), activeForegroundPackage = null)
        }
        val usm = context.getSystemService(UsageStatsManager::class.java)
            ?: return UsageSnapshot(granted = false, secondsByPackage = emptyMap(), activeForegroundPackage = null)

        val startOfTodayMs = LocalDate.now()
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val queryStartMs = (startOfTodayMs - MIDNIGHT_LOOKBACK_MS).coerceAtLeast(0L)
        val events = runCatching { usm.queryEvents(queryStartMs, nowMs) }.getOrNull()
            ?: return UsageSnapshot(granted = true, secondsByPackage = emptyMap(), activeForegroundPackage = null)

        val totalsMs = linkedMapOf<String, Long>()
        val event = UsageEvents.Event()
        var activePkg: String? = null
        var activeClass: String? = null
        var activeStartMs = 0L

        fun closeActive(endMs: Long) {
            val pkg = activePkg
            if (pkg != null) {
                val start = maxOf(activeStartMs, startOfTodayMs)
                val end = minOf(endMs, nowMs)
                if (end > start) {
                    totalsMs[pkg] = (totalsMs[pkg] ?: 0L) + (end - start)
                }
            }
            activePkg = null
            activeClass = null
            activeStartMs = 0L
        }

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val ts = event.timeStamp
            val pkg = event.packageName?.takeIf { it.isNotBlank() }
            val cls = event.className?.takeIf { it.isNotBlank() }
            when (event.eventType) {
                EVENT_RESUMED -> {
                    if (pkg != null) {
                        if (activePkg != null && activePkg != pkg) {
                            closeActive(ts)
                        }
                        if (activePkg == null) {
                            activePkg = pkg
                            activeClass = cls
                            activeStartMs = ts
                        } else {
                            // Same app transitioning between internal activities: keep session continuous.
                            activeClass = cls ?: activeClass
                        }
                    }
                }
                EVENT_PAUSED, EVENT_STOPPED -> {
                    if (pkg != null && pkg == activePkg && (activeClass == null || cls == null || cls == activeClass)) {
                        closeActive(ts)
                    }
                }
                EVENT_SCREEN_NON_INTERACTIVE, EVENT_KEYGUARD_SHOWN, EVENT_DEVICE_SHUTDOWN -> {
                    closeActive(ts)
                }
            }
        }

        val liveForeground = activePkg
        if (activePkg != null && screenInteractive) {
            closeActive(nowMs)
        }

        val secondsByPackage = linkedMapOf<String, Int>()
        for ((pkg, ms) in totalsMs) {
            val sec = (ms / 1000L).toInt()
            if (sec > 0) secondsByPackage[pkg] = sec
        }
        return UsageSnapshot(
            granted = true,
            secondsByPackage = secondsByPackage,
            activeForegroundPackage = if (screenInteractive) liveForeground else null,
        )
    }
}
