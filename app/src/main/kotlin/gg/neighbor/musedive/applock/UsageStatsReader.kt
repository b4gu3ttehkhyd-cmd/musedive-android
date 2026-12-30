// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import gg.neighbor.musedive.core.command.UsageEventsFold
import java.time.LocalDate
import java.time.ZoneId

/**
 * Reads exact midnight-aligned daily foreground usage per package from Android's [UsageStatsManager]
 * event stream (`queryEvents`) via pure-Kotlin [UsageEventsFold], clamping open sessions on screen-off
 * to prevent ghost sleep-time inflation and spanning midnight with a 6h lookback.
 */
object UsageStatsReader {
    data class UsageSnapshot(
        val granted: Boolean,
        val secondsByPackage: Map<String, Int>,
        val activeForegroundPackage: String?,
    )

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
        lastScreenOffMs: Long = 0L,
        lastScreenOnMs: Long = 0L,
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
        val queryStartMs = (startOfTodayMs - UsageEventsFold.MIDNIGHT_LOOKBACK_MS).coerceAtLeast(0L)
        val events = runCatching { usm.queryEvents(queryStartMs, nowMs) }.getOrNull()
            ?: return UsageSnapshot(granted = true, secondsByPackage = emptyMap(), activeForegroundPackage = null)

        val raw = ArrayList<UsageEventsFold.RawEvent>(256)
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            raw += UsageEventsFold.RawEvent(
                timestampMs = event.timeStamp,
                eventType = event.eventType,
                packageName = event.packageName,
                className = event.className,
            )
        }
        val folded = UsageEventsFold.foldToday(
            events = raw,
            startOfTodayMs = startOfTodayMs,
            nowMs = nowMs,
            screenInteractive = screenInteractive,
            lastScreenOffMs = lastScreenOffMs,
            lastScreenOnMs = lastScreenOnMs,
        )
        return UsageSnapshot(
            granted = true,
            secondsByPackage = folded.secondsByPackage,
            activeForegroundPackage = folded.activeForegroundPackage,
        )
    }
}
