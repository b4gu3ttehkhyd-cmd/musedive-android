// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UsageEventsFoldTest {
    @Test
    fun countsMidnightSpanningSessionAndStopsAtScreenOff() {
        val midnight = 1_700_000_000_000L
        val events = listOf(
            // Opened 2 hours before midnight, paused 10 min after midnight -> only 10 min (600s) belongs to today.
            UsageEventsFold.RawEvent(midnight - 7_200_000L, UsageEventsFold.EVENT_RESUMED, "com.google.android.youtube", "Watch"),
            UsageEventsFold.RawEvent(midnight + 600_000L, UsageEventsFold.EVENT_SCREEN_NON_INTERACTIVE, null),
            // Later resumed for 5 min with internal activity switch.
            UsageEventsFold.RawEvent(midnight + 3_600_000L, UsageEventsFold.EVENT_RESUMED, "com.supercell.clashroyale", "Main"),
            UsageEventsFold.RawEvent(midnight + 3_720_000L, UsageEventsFold.EVENT_RESUMED, "com.supercell.clashroyale", "Battle"),
            UsageEventsFold.RawEvent(midnight + 3_725_000L, UsageEventsFold.EVENT_STOPPED, "com.supercell.clashroyale", "Main"),
            UsageEventsFold.RawEvent(midnight + 3_900_000L, UsageEventsFold.EVENT_PAUSED, "com.supercell.clashroyale", "Battle"),
        )
        val res = UsageEventsFold.foldToday(events, midnight, midnight + 4_000_000L, screenInteractive = false)
        assertEquals(600, res.secondsByPackage["com.google.android.youtube"])
        assertEquals(300, res.secondsByPackage["com.supercell.clashroyale"])
        assertNull(res.activeForegroundPackage)
    }

    @Test
    fun clampsGhostSleepTimeWhenScreenOffEventWasOmitted() {
        val midnight = 1_700_000_000_000L
        val resumedAt = midnight + 1_000_000L
        val screenOffAt = resumedAt + 120_000L // 2 min real usage before sleep
        val nowLater = resumedAt + 14_400_000L // 4 hours later, no SCREEN_NON_INTERACTIVE event logged

        val events = listOf(
            UsageEventsFold.RawEvent(resumedAt, UsageEventsFold.EVENT_RESUMED, "com.instagram.android", "Feed"),
        )
        val res = UsageEventsFold.foldToday(
            events = events,
            startOfTodayMs = midnight,
            nowMs = nowLater,
            screenInteractive = false,
            lastScreenOffMs = screenOffAt,
            lastScreenOnMs = resumedAt - 10_000L,
        )
        assertEquals(120, res.secondsByPackage["com.instagram.android"])
    }

    @Test
    fun monotonicFloorProtectsUsageAgainstClockRewindWhileRespectingBaseline() {
        val sys = mapOf("com.google.android.youtube" to 200, "com.instagram.android" to 500)
        val baseline = mapOf("com.instagram.android" to 400)
        val floor = mapOf("com.google.android.youtube" to 900) // e.g., clock rewound so sys dropped to 200

        val reconciled = UsageEventsFold.applyBaselineAndFloor(sys, baseline, floor, setOf("gg.neighbor.musedive"))
        assertEquals(900, reconciled["com.google.android.youtube"])
        assertEquals(100, reconciled["com.instagram.android"])
    }
}
