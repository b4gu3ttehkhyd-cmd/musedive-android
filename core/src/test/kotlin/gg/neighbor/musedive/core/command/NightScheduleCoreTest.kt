// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NightScheduleCoreTest {
    private val zone: ZoneId = ZoneId.of("Asia/Hong_Kong")

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun normalizeWindowFormatsValidTimesAndRejectsInvalidOrEqualTimes() {
        assertEquals("23:30" to "06:00", LockSchedule.normalizeWindow("23:30", "6:00"))
        assertEquals("00:05" to "07:00", LockSchedule.normalizeWindow("0:5", "07:00"))
        assertNull(LockSchedule.normalizeWindow("23:30", "23:30"))
        assertNull(LockSchedule.normalizeWindow("24:00", "06:00"))
        assertNull(LockSchedule.normalizeWindow("23:60", "06:00"))
        assertNull(LockSchedule.normalizeWindow("bad", "06:00"))
    }

    @Test
    fun zeroLengthWindowNeverTriggersOrArmsAlarms() {
        val degenerate = LockSchedule(enabled = true, nightLockTime = "23:30", morningUnlockTime = "23:30")
        val now = epoch(2026, 12, 29, 23, 30)
        assertFalse(degenerate.isInsideNightWindow(now, zone))
        assertNull(degenerate.activeNightCycleDate(now, zone))
        assertNull(degenerate.nextTriggerEpochMs(isNightLock = true, nowMs = now, zone = zone))
        assertNull(degenerate.nextTriggerEpochMs(isNightLock = false, nowMs = now, zone = zone))
    }

    @Test
    fun overnightAndSameDayWindowsRespectMidnightAndDaysOfWeek() {
        // Tuesday (2) only overnight window 23:00 -> 06:00.
        // 2026-12-29 is Tuesday; 2026-12-30 is Wednesday.
        val tuesdayOnly = LockSchedule(
            enabled = true,
            nightLockTime = "23:00",
            morningUnlockTime = "06:00",
            daysOfWeek = setOf(2),
        )
        assertFalse(tuesdayOnly.isInsideNightWindow(epoch(2026, 12, 29, 22, 59), zone))
        assertTrue(tuesdayOnly.isInsideNightWindow(epoch(2026, 12, 29, 23, 0), zone))
        assertTrue(tuesdayOnly.isInsideNightWindow(epoch(2026, 12, 30, 0, 0), zone))
        assertTrue(tuesdayOnly.isInsideNightWindow(epoch(2026, 12, 30, 5, 59), zone))
        assertEquals("2026-12-29", tuesdayOnly.activeNightCycleDate(epoch(2026, 12, 30, 5, 59), zone))
        assertFalse(tuesdayOnly.isInsideNightWindow(epoch(2026, 12, 30, 6, 0), zone))
        // Wednesday 23:00 should NOT be inside Tuesday-only schedule.
        assertFalse(tuesdayOnly.isInsideNightWindow(epoch(2026, 12, 30, 23, 0), zone))

        // Same-day early-morning window 01:00 -> 05:30.
        val sameDay = LockSchedule(enabled = true, nightLockTime = "01:00", morningUnlockTime = "05:30")
        assertFalse(sameDay.isInsideNightWindow(epoch(2026, 12, 30, 0, 59), zone))
        assertTrue(sameDay.isInsideNightWindow(epoch(2026, 12, 30, 1, 0), zone))
        assertEquals("2026-12-30", sameDay.activeNightCycleDate(epoch(2026, 12, 30, 3, 0), zone))
        assertFalse(sameDay.isInsideNightWindow(epoch(2026, 12, 30, 5, 30), zone))
    }

    @Test
    fun disabledScheduleNeverMatchesOrProducesTriggers() {
        val disabled = LockSchedule(enabled = false, nightLockTime = "23:30", morningUnlockTime = "06:00")
        val insideTime = epoch(2026, 12, 29, 23, 45)
        assertFalse(disabled.isInsideNightWindow(insideTime, zone))
        assertNull(disabled.activeNightCycleDate(insideTime, zone))
        assertNull(disabled.nextTriggerEpochMs(isNightLock = true, nowMs = insideTime, zone = zone))
        assertNull(disabled.nextTriggerEpochMs(isNightLock = false, nowMs = insideTime, zone = zone))
    }
}
