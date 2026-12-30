// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

/**
 * Pure-Kotlin folding of Android `UsageEvents` tuples into exact midnight-aligned daily foreground usage.
 * Guards against:
 * - Apps opened hours before midnight and kept active past 00:00 (via 6h lookback)
 * - Ghost sleep-time inflation when OEM/HarmonyOS omits SCREEN_NON_INTERACTIVE events (via [lastScreenOffMs] clamping)
 * - Clock-rewind tampering via [applyMonotonicFloor]
 */
object UsageEventsFold {
    const val EVENT_RESUMED = 1
    const val EVENT_PAUSED = 2
    const val EVENT_SCREEN_INTERACTIVE = 15
    const val EVENT_SCREEN_NON_INTERACTIVE = 16
    const val EVENT_KEYGUARD_SHOWN = 17
    const val EVENT_KEYGUARD_HIDDEN = 18
    const val EVENT_STOPPED = 23
    const val EVENT_DEVICE_SHUTDOWN = 26

    const val MIDNIGHT_LOOKBACK_MS = 6L * 3_600_000L

    data class RawEvent(
        val timestampMs: Long,
        val eventType: Int,
        val packageName: String?,
        val className: String? = null,
    )

    data class FoldResult(
        val secondsByPackage: Map<String, Int>,
        val activeForegroundPackage: String?,
    )

    fun foldToday(
        events: List<RawEvent>,
        startOfTodayMs: Long,
        nowMs: Long,
        screenInteractive: Boolean,
        lastScreenOffMs: Long = 0L,
        lastScreenOnMs: Long = 0L,
    ): FoldResult {
        val totalsMs = linkedMapOf<String, Long>()
        var activePkg: String? = null
        var activeClass: String? = null
        var activeStartMs = 0L
        var screenOff = false
        var sawAnyEventForDay = false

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

        for (ev in events) {
            val ts = ev.timestampMs
            if (ts > nowMs + 60_000L) continue
            val pkg = ev.packageName?.takeIf { it.isNotBlank() }
            val cls = ev.className?.takeIf { it.isNotBlank() }
            if (ts >= startOfTodayMs) sawAnyEventForDay = true

            when (ev.eventType) {
                EVENT_SCREEN_INTERACTIVE, EVENT_KEYGUARD_HIDDEN -> {
                    screenOff = false
                }
                EVENT_SCREEN_NON_INTERACTIVE, EVENT_KEYGUARD_SHOWN, EVENT_DEVICE_SHUTDOWN -> {
                    closeActive(ts)
                    screenOff = true
                }
                EVENT_RESUMED -> {
                    if (pkg != null) {
                        screenOff = false
                        if (activePkg != null && activePkg != pkg) {
                            closeActive(ts)
                        }
                        if (activePkg == null) {
                            activePkg = pkg
                            activeClass = cls
                            activeStartMs = ts
                        } else {
                            // Same app transitioning between internal activities: keep continuous.
                            activeClass = cls ?: activeClass
                        }
                    }
                }
                EVENT_PAUSED, EVENT_STOPPED -> {
                    if (pkg != null) {
                        if (pkg == activePkg && (activeClass == null || cls == null || cls == activeClass)) {
                            closeActive(ts)
                        } else if (activePkg == null && !screenOff && !sawAnyEventForDay && ts > startOfTodayMs) {
                            // App was already open prior to the 6h lookback window and paused after midnight.
                            val end = minOf(ts, nowMs)
                            if (end > startOfTodayMs) {
                                totalsMs[pkg] = (totalsMs[pkg] ?: 0L) + (end - startOfTodayMs)
                            }
                        }
                    }
                }
            }
        }

        val liveForeground = activePkg
        if (activePkg != null) {
            // If we observed a screen-off broadcast after activeStartMs with no matching UsageEvent,
            // clamp to lastScreenOffMs so sleep time is never counted as foreground usage.
            val clampedEnd = when {
                lastScreenOffMs > activeStartMs && lastScreenOffMs > lastScreenOnMs -> lastScreenOffMs
                !screenInteractive && lastScreenOffMs > activeStartMs -> lastScreenOffMs
                screenInteractive -> nowMs
                else -> 0L
            }
            if (clampedEnd > activeStartMs) {
                closeActive(clampedEnd)
            }
        }

        val secondsByPackage = linkedMapOf<String, Int>()
        for ((pkg, ms) in totalsMs) {
            val sec = (ms / 1000L).toInt()
            if (sec > 0) secondsByPackage[pkg] = sec
        }
        return FoldResult(
            secondsByPackage = secondsByPackage,
            activeForegroundPackage = if (screenInteractive && !screenOff) liveForeground else null,
        )
    }

    /**
     * Reconciles system usage against parent reset baselines and a monotonic same-day floor
     * (so rewinding the phone clock cannot reduce already-recorded daily usage).
     */
    fun applyBaselineAndFloor(
        systemSeconds: Map<String, Int>,
        baselineByPackage: Map<String, Int>,
        monotonicFloorByPackage: Map<String, Int>,
        ignoredPackages: Set<String>,
    ): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        val allPkgs = systemSeconds.keys + monotonicFloorByPackage.keys
        for (pkg in allPkgs) {
            if (pkg in ignoredPackages) continue
            val sysSec = systemSeconds[pkg] ?: 0
            val base = baselineByPackage[pkg] ?: 0
            val fromSys = (sysSec - base).coerceAtLeast(0)
            val floor = monotonicFloorByPackage[pkg] ?: 0
            val eff = maxOf(fromSys, floor)
            if (eff > 0) out[pkg] = eff
        }
        return out
    }
}
