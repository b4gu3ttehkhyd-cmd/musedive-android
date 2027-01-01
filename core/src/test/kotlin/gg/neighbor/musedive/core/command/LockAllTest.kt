// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LockAllTest {
    @Test
    fun selectTargetsDedupesProtectsSystemAndLocksMessagingApps() {
        val protected = LockAllPackages.CRITICAL_SYSTEM_PACKAGES + setOf("gg.neighbor.musedive", "com.huawei.android.launcher", "com.google.android.inputmethod.latin")
        val camGallery = LockAllPackages.CAMERA_GALLERY_PACKAGES
        val candidates = listOf(
            "gg.neighbor.musedive",
            "com.android.settings",
            "com.android.dialer",
            "com.android.emergency",
            "com.huawei.android.launcher",
            "com.google.android.inputmethod.latin",
            "com.huawei.camera",
            "com.android.gallery3d",
            "com.whatsapp",
            "com.whatsapp", // duplicate
            "com.tencent.mm",
            "com.google.android.youtube",
            "com.supercell.clashroyale",
        )

        val lockAll = LockAllPackages.selectLockAllTargets(candidates, LockAllMode.ALL, protected, camGallery)
        assertEquals(
            listOf("com.huawei.camera", "com.android.gallery3d", "com.whatsapp", "com.tencent.mm", "com.google.android.youtube", "com.supercell.clashroyale"),
            lockAll,
        )
        assertFalse("gg.neighbor.musedive" in lockAll)
        assertFalse("com.android.settings" in lockAll)
        assertFalse("com.google.android.inputmethod.latin" in lockAll)
        assertTrue("com.whatsapp" in lockAll)
        assertTrue("com.tencent.mm" in lockAll)

        val exceptCam = LockAllPackages.selectLockAllTargets(candidates, LockAllMode.EXCEPT_CAMERA_GALLERY, protected, camGallery)
        assertFalse("com.huawei.camera" in exceptCam)
        assertFalse("com.android.gallery3d" in exceptCam)
        assertTrue("com.whatsapp" in exceptCam)
        assertTrue("com.google.android.youtube" in exceptCam)
    }

    @Test
    fun cameraGalleryCandidateFilterBlocksSocialAndStores() {
        assertTrue(LockAllPackages.isSafeCameraGalleryCandidate("com.huawei.camera", isSystemApp = true))
        assertTrue(LockAllPackages.isSafeCameraGalleryCandidate("com.oem.custom.gallery", isSystemApp = true))
        assertFalse(LockAllPackages.isSafeCameraGalleryCandidate("com.instagram.android", isSystemApp = true))
        assertFalse(LockAllPackages.isSafeCameraGalleryCandidate("com.android.vending", isSystemApp = true))
        assertFalse(LockAllPackages.isSafeCameraGalleryCandidate("com.thirdparty.camera", isSystemApp = false))
    }

    @Test
    fun restoreSnapshotReturnsExactLimitsAndKeepsStoresLocked() {
        val original = AppLockPolicy(
            enabled = true,
            gamesLimitMinutes = 45,
            socialLimitMinutes = 30,
            rules = mapOf(
                AppLockPolicy.YOUTUBE_PACKAGE to AppLockRule(AppLockPolicy.YOUTUBE_PACKAGE, AppGroup.UNGROUPED, AppOverrideMode.LIMIT, 20),
                "com.example.study" to AppLockRule("com.example.study", AppGroup.UNGROUPED, AppOverrideMode.UNLIMITED),
                "com.huawei.appmarket" to AppLockRule("com.huawei.appmarket", AppGroup.UNGROUPED, AppOverrideMode.BLOCK),
            ),
        )
        val snap = LockAllPolicySnapshot(
            enabled = original.enabled,
            gamesLimitMinutes = original.gamesLimitMinutes,
            socialLimitMinutes = original.socialLimitMinutes,
            rules = original.rules,
            capturedAtMs = 1_000L,
        )
        val installed = setOf(AppLockPolicy.YOUTUBE_PACKAGE, "com.android.vending", "com.huawei.appmarket", "com.example.study")
        val mutatedFallback = AppLockPolicy(enabled = false, gamesLimitMinutes = 0, socialLimitMinutes = 0, rules = emptyMap())
        val restored = LockAllPackages.restorePolicyFromSnapshot(snap, mutatedFallback, installed)

        assertTrue(restored.enabled)
        assertEquals(45, restored.gamesLimitMinutes)
        assertEquals(30, restored.socialLimitMinutes)
        assertEquals(20, restored.rules[AppLockPolicy.YOUTUBE_PACKAGE]?.dailyLimitMinutes)
        assertEquals(AppOverrideMode.UNLIMITED, restored.rules["com.example.study"]?.mode)
        assertEquals(AppOverrideMode.BLOCK, restored.rules["com.android.vending"]?.mode)
        assertEquals(AppOverrideMode.BLOCK, restored.rules["com.huawei.appmarket"]?.mode)
    }

    @Test
    fun scheduleDefaultsTo2330And0600AndEvaluatesOvernightWindow() {
        val sched = LockSchedule(enabled = true)
        assertEquals("23:30", sched.nightLockTime)
        assertEquals("06:00", sched.morningUnlockTime)

        val zone = ZoneId.of("Asia/Hong_Kong")
        val at2329 = LocalDateTime.of(2026, 12, 29, 23, 29).atZone(zone).toInstant().toEpochMilli()
        val at2330 = LocalDateTime.of(2026, 12, 29, 23, 30).atZone(zone).toInstant().toEpochMilli()
        val at0215 = LocalDateTime.of(2026, 12, 30, 2, 15).atZone(zone).toInstant().toEpochMilli()
        val at0600 = LocalDateTime.of(2026, 12, 30, 6, 0).atZone(zone).toInstant().toEpochMilli()

        assertFalse(sched.isInsideNightWindow(at2329, zone))
        assertTrue(sched.isInsideNightWindow(at2330, zone))
        assertTrue(sched.isInsideNightWindow(at0215, zone))
        assertFalse(sched.isInsideNightWindow(at0600, zone))
        assertEquals("2026-12-29", sched.activeNightCycleDate(at2330, zone))
        assertEquals("2026-12-29", sched.activeNightCycleDate(at0215, zone))

        val nextMorning = sched.nextTriggerEpochMs(isNightLock = false, nowMs = at2330, zone = zone)
        assertEquals(at0600, nextMorning)
    }

    @Test
    fun extraTimeBonusAppliesTodayOnlyWithoutChangingBaseCaps() {
        val policy = AppLockPolicy(gamesLimitMinutes = 60, socialLimitMinutes = 60)
        val extra = ExtraTimeState(date = "2026-12-29").addBonus("2026-12-29", ExtraTimeState.TARGET_GAMES, 15)
        val detected = mapOf("com.supercell.clashroyale" to AppGroup.GAMES)
        val usage = mapOf("com.supercell.clashroyale" to 65 * 60)

        // Base 60m is exceeded, but +15m today-only bonus makes effective limit 75m.
        val todayDec = AppLockEvaluator.evaluate(
            "com.supercell.clashroyale", AppGroup.GAMES, policy, usage, detected, 10_000L,
            extraTime = extra.forDate("2026-12-29"),
        )
        assertFalse(todayDec.locked)
        assertEquals(75, todayDec.limitMinutes)
        assertEquals(60, policy.gamesLimitMinutes)

        // Next day: bonus resets to 0 automatically.
        val nextDayDec = AppLockEvaluator.evaluate(
            "com.supercell.clashroyale", AppGroup.GAMES, policy, usage, detected, 10_000L,
            extraTime = extra.forDate("2026-12-30"),
        )
        assertTrue(nextDayDec.locked)
        assertEquals(60, nextDayDec.limitMinutes)
    }

    @Test
    fun lockAllStateAndScheduleJsonRoundTrip() {
        val state = LockAllState(
            active = true,
            mode = LockAllMode.EXCEPT_CAMERA_GALLERY,
            appliedAtMs = 55_000L,
            blockedCount = 42,
            totalCount = 43,
            failedCount = 1,
            failedPackages = listOf("com.example.fail"),
            source = "schedule",
            requestId = "req-99",
            snapshot = LockAllPolicySnapshot(true, 60, 45, AppLockPolicy.defaultRules(), 54_000L),
            lastRestoreAtMs = 60_000L,
            lastRestoreRestoredCount = 40,
            lastRestoreFailedCount = 2,
            lastRestoreFailedPackages = listOf("com.example.stuck1", "com.example.stuck2"),
            suspendedPackages = listOf("com.whatsapp", "com.supercell.clashroyale"),
        )
        val decodedState = LockAllJson.decodeLockAllState(LockAllJson.encodeLockAllState(state, includeSnapshot = true))
        assertEquals(state, decodedState)
        assertNotNull(decodedState.snapshot)

        val compactDecoded = LockAllJson.decodeLockAllState(LockAllJson.encodeLockAllState(state, includeSnapshot = false))
        assertEquals(listOf("com.example.stuck1", "com.example.stuck2"), compactDecoded.lastRestoreFailedPackages)
        assertEquals(2, compactDecoded.lastRestoreFailedCount)
        assertEquals(emptyList(), compactDecoded.suspendedPackages)

        val sched = LockSchedule(enabled = true, nightLockTime = "23:30", morningUnlockTime = "06:00", nightLockMode = LockAllMode.EXCEPT_CAMERA_GALLERY)
        assertEquals(sched, LockAllJson.decodeSchedule(LockAllJson.encodeSchedule(sched)))
    }

    @Test
    fun restoreUnsuspendTargetsIncludesTrackedServerAndOsSuspendedMinusDesiredAndStores() {
        val targets = LockAllRestore.selectRestoreUnsuspendTargets(
            trackedSuspended = listOf("com.whatsapp", "com.android.vending"),
            pendingUnsuspend = listOf("com.example.pending"),
            lockAllSuspended = listOf("com.example.fromlockall", "com.huawei.appmarket"),
            serverTrackedSuspended = listOf("com.example.servertracked", "com.hihonor.appmarket"),
            osSuspendedCandidates = listOf("com.example.orphaned", "com.supercell.clashroyale"),
            desiredLocked = setOf("com.supercell.clashroyale"),
        )

        assertEquals(
            listOf(
                "com.whatsapp",
                "com.example.pending",
                "com.example.fromlockall",
                "com.example.servertracked",
                "com.example.orphaned",
            ),
            targets,
        )
        assertFalse("com.supercell.clashroyale" in targets)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertFalse(store in targets, "store $store must never be in restore unsuspend targets")
        }
    }

    @Test
    fun enforcementOffUnsuspendTargetsExcludesAllStorePackages() {
        assertEquals(
            setOf("com.android.vending", "com.huawei.appmarket", "com.hihonor.appmarket"),
            LockAllPackages.APP_STORE_PACKAGES,
        )
        val targets = LockAllRestore.selectEnforcementOffUnsuspendTargets(
            trackedSuspended = listOf("com.google.android.youtube", "com.android.vending"),
            pendingUnsuspend = listOf("com.instagram.android"),
            lockAllSuspended = listOf("com.whatsapp", "com.huawei.appmarket"),
            serverTrackedSuspended = listOf("com.hihonor.appmarket", "com.supercell.clashroyale"),
            osSuspendedCandidates = listOf("com.example.orphaned", "com.android.vending"),
        )

        assertEquals(
            listOf(
                "com.google.android.youtube",
                "com.instagram.android",
                "com.whatsapp",
                "com.supercell.clashroyale",
                "com.example.orphaned",
            ),
            targets,
        )
        assertFalse("com.android.vending" in targets)
        assertFalse("com.huawei.appmarket" in targets)
        assertFalse("com.hihonor.appmarket" in targets)
    }

    @Test
    fun dumpsysPackageSuspensionParserScopesToUserZero() {
        val user0Suspended = """
            Packages:
              Package [com.example.app] (abc123):
                User 0: ceDataInode=10 installed=true hidden=false suspended=true distractionFlags=0 stopped=true
                  suspendParams:
                    com.android.shell:
                User 10: ceDataInode=20 installed=true hidden=false suspended=false
        """.trimIndent()
        assertTrue(LockAllRestore.isPackageSuspendedInDumpsys(user0Suspended, userId = 0))
        assertFalse(LockAllRestore.isPackageSuspendedInDumpsys(user0Suspended, userId = 10))

        val onlyOtherUserSuspended = """
            Packages:
              Package [com.example.app] (abc123):
                User 0: ceDataInode=10 installed=true hidden=false suspended=false
                User 999: ceDataInode=20 installed=true hidden=false suspended=true
        """.trimIndent()
        assertFalse(LockAllRestore.isPackageSuspendedInDumpsys(onlyOtherUserSuspended, userId = 0))
        assertTrue(LockAllRestore.isPackageSuspendedInDumpsys(onlyOtherUserSuspended, userId = 999))

        val oemSingleBlock = "packageName=com.example.app suspended=true"
        assertTrue(LockAllRestore.isPackageSuspendedInDumpsys(oemSingleBlock, userId = 0))
        assertFalse(LockAllRestore.isPackageSuspendedInDumpsys("Unable to find package: com.example.missing", userId = 0))
    }
}
