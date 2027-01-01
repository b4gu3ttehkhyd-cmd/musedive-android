// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.app.AlarmManager
import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockPolicy
import gg.neighbor.musedive.core.command.ChildSnapshot
import gg.neighbor.musedive.core.command.CommandKind
import gg.neighbor.musedive.core.command.InstalledAppMeta
import gg.neighbor.musedive.core.command.LockAllMode
import gg.neighbor.musedive.core.command.LockAllPackages
import gg.neighbor.musedive.core.command.LockSchedule
import gg.neighbor.musedive.core.command.Params
import gg.neighbor.musedive.core.command.PendingChildCommand
import gg.neighbor.musedive.core.command.QueueItemStatus
import gg.neighbor.musedive.parent.ParentSyncController
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class NightScheduleTest {

    private class FakeBackend : PackageSuspensionBackend {
        override var isServerConnected: Boolean = true
        override var isEmbeddedServer: Boolean = true
        override val adbStartCommand: String = "adb shell start"

        val osSuspended = linkedSetOf<String>()
        val serverTracked = linkedSetOf<String>()
        var thirdPartyPackages: List<String> = emptyList()

        override fun setPackageSuspended(packageName: String, suspended: Boolean): Boolean {
            if (suspended) {
                osSuspended += packageName
                serverTracked += packageName
            } else {
                osSuspended.remove(packageName)
                serverTracked.remove(packageName)
            }
            return true
        }

        override fun suspendPackagesBatch(packages: Collection<String>): Set<String> {
            if (!isServerConnected) return packages.toSet()
            osSuspended += packages
            serverTracked += packages
            return emptySet()
        }

        override fun unsuspendPackagesBatch(packages: Collection<String>): Set<String> {
            if (!isServerConnected) return packages.toSet()
            osSuspended.removeAll(packages.toSet())
            serverTracked.removeAll(packages.toSet())
            return emptySet()
        }

        override fun unsuspendAll(knownPackages: Collection<String>): Int {
            val all = (osSuspended + serverTracked + knownPackages).toSet()
            osSuspended.clear()
            serverTracked.clear()
            return all.size
        }

        override fun listThirdPartyPackages(): List<String> = thirdPartyPackages
        override fun listTrackedSuspendedPackages(): List<String> = serverTracked.toList()
        override fun filterSuspendedPackages(packages: Collection<String>): Set<String> =
            packages.filterTo(linkedSetOf()) { it in osSuspended }
        override fun isPackageSuspended(packageName: String): Boolean = packageName in osSuspended
        override fun configureWatchdog(
            active: Boolean,
            appPackage: String,
            a11yComponent: String,
            serviceComponent: String,
            lockedPackages: List<String>,
        ) = Unit
        override fun drainWatchdogEvents(): List<String> = emptyList()
        override fun rebindAccessibility(a11yComponent: String): Boolean = true
    }

    private val zone: ZoneId = ZoneId.of("Asia/Hong_Kong")

    private val defaultApps = listOf(
        InstalledAppMeta("com.whatsapp", "WhatsApp", AppGroup.UNGROUPED),
        InstalledAppMeta("com.supercell.clashroyale", "Clash Royale", AppGroup.GAMES),
        InstalledAppMeta("com.instagram.android", "Instagram", AppGroup.SOCIAL),
        InstalledAppMeta(AppLockPolicy.YOUTUBE_PACKAGE, "YouTube", AppGroup.UNGROUPED),
        InstalledAppMeta("com.huawei.camera", "Camera", AppGroup.UNGROUPED),
        InstalledAppMeta("com.android.vending", "Play Store", AppGroup.UNGROUPED),
        InstalledAppMeta("com.huawei.appmarket", "AppGallery", AppGroup.UNGROUPED),
        InstalledAppMeta("com.android.settings", "Settings", AppGroup.UNGROUPED),
        InstalledAppMeta("com.custom.launcher", "Home", AppGroup.UNGROUPED),
        InstalledAppMeta("com.custom.ime", "Keyboard", AppGroup.UNGROUPED),
    )

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    private fun createController(
        backend: FakeBackend,
        prefs: AppPrefs,
        nowMs: () -> Long,
        role: AppPrefs.DeviceRole? = AppPrefs.DeviceRole.CHILD,
    ): AppLockController {
        val ctx = RuntimeEnvironment.getApplication()
        if (role != null) prefs.setDeviceRole(role)
        return AppLockController(
            context = ctx,
            prefsOverride = prefs,
            backendOverride = backend,
            installedAppsOverride = { defaultApps },
            homePackagesOverride = { setOf("com.custom.launcher") },
            imePackagesOverride = { setOf("com.custom.ime") },
            cameraGalleryOverride = { setOf("com.huawei.camera") },
            nowMsProvider = nowMs,
            zoneIdProvider = { zone },
        )
    }

    private fun action(vararg pairs: Pair<String, Any>): Params = Params(
        JsonObject(
            pairs.associate { (k, v) ->
                k to when (v) {
                    is Boolean -> JsonPrimitive(v)
                    is Int -> JsonPrimitive(v)
                    is Long -> JsonPrimitive(v)
                    else -> JsonPrimitive(v.toString())
                }
            },
        ),
    )

    @Test
    fun canEnableNightScheduleOnFreshUnpairedDeviceAndPersistsAcrossRestart() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend()
        val now = epoch(2026, 12, 29, 20, 0)

        // Brand-new unpaired device (UNSET role, no pairing, no PIN, no remote gadget code).
        assertEquals(AppPrefs.DeviceRole.UNSET, prefs.deviceRole.value)
        val controller = createController(backend, prefs, nowMs = { now }, role = null)
        assertFalse(controller.currentLockSchedule().enabled)
        assertFalse(controller.readLocalSummary().schedule.enabled)

        val res = controller.handleAppLock(
            action(
                "action" to "set_schedule",
                "enabled" to true,
                "night_lock_time" to "23:00",
                "morning_unlock_time" to "6:30",
                "mode" to "except_camera_gallery",
            ),
        )
        assertTrue(res["ok"]!!.jsonPrimitive.boolean)

        val saved = controller.readLocalSummary().schedule
        assertTrue(saved.enabled)
        assertEquals("23:00", saved.nightLockTime)
        assertEquals("06:30", saved.morningUnlockTime)
        assertEquals(LockAllMode.EXCEPT_CAMERA_GALLERY, saved.nightLockMode)

        // Alarms are armed for 23:00 tonight and 06:30 tomorrow morning.
        val am = ctx.getSystemService(AlarmManager::class.java)!!
        val scheduledAlarms = Shadows.shadowOf(am).scheduledAlarms
        assertEquals(2, scheduledAlarms.size)
        val triggerTimes = scheduledAlarms.map { it.triggerAtMs }.toSet()
        assertTrue(epoch(2026, 12, 29, 23, 0) in triggerTimes)
        assertTrue(epoch(2026, 12, 30, 6, 30) in triggerTimes)

        // Simulate full app restart / process death by constructing fresh AppPrefs & AppLockController.
        val reloadedPrefs = AppPrefs(ctx)
        val reloadedController = createController(backend, reloadedPrefs, nowMs = { now }, role = null)
        val reloadedSchedule = reloadedController.currentLockSchedule()
        assertTrue(reloadedSchedule.enabled)
        assertEquals("23:00", reloadedSchedule.nightLockTime)
        assertEquals("06:30", reloadedSchedule.morningUnlockTime)
        assertEquals(LockAllMode.EXCEPT_CAMERA_GALLERY, reloadedSchedule.nightLockMode)
        assertTrue(reloadedController.readLocalSummary().schedule.enabled)
    }

    @Test
    fun scheduleTakesEffectAtNightStartAndRestoresAtMorningUnlockAcrossMidnight() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend()
        var currentMs = epoch(2026, 12, 29, 22, 0)
        val controller = createController(backend, prefs, nowMs = { currentMs })

        val res = controller.handleAppLock(
            action(
                "action" to "set_schedule",
                "enabled" to true,
                "night_lock_time" to "23:30",
                "morning_unlock_time" to "06:00",
                "mode" to "all",
            ),
        )
        assertTrue(res["ok"]!!.jsonPrimitive.boolean)
        assertFalse(controller.currentLockAllState().isLocked)
        assertTrue(backend.osSuspended.isEmpty())

        // 23:30 — Night lock alarm fires.
        currentMs = epoch(2026, 12, 29, 23, 30)
        controller.handleScheduledNightLockNow()

        val lockedState = controller.currentLockAllState()
        assertTrue(lockedState.isLocked)
        assertEquals("schedule", lockedState.source)
        assertEquals(LockAllMode.ALL, lockedState.mode)
        assertEquals("2026-12-29", controller.currentLockSchedule().lastTriggeredNightDate)
        assertTrue("com.whatsapp" in backend.osSuspended)
        assertTrue("com.supercell.clashroyale" in backend.osSuspended)
        assertTrue("com.instagram.android" in backend.osSuspended)
        assertTrue("com.huawei.camera" in backend.osSuspended)
        assertFalse("com.android.settings" in backend.osSuspended)
        assertFalse("com.custom.launcher" in backend.osSuspended)
        assertFalse("com.custom.ime" in backend.osSuspended)

        // 02:15 across midnight — remains locked in the same night cycle.
        currentMs = epoch(2026, 12, 30, 2, 15)
        controller.checkScheduleCatchUpNow()
        assertTrue(controller.currentLockAllState().isLocked)
        assertEquals("2026-12-29", controller.currentLockSchedule().lastTriggeredNightDate)

        // 06:00 — Morning unlock alarm fires; normal apps restore, app stores stay suspended.
        currentMs = epoch(2026, 12, 30, 6, 0)
        controller.handleScheduledMorningUnlockNow()

        assertFalse(controller.currentLockAllState().isLocked)
        assertEquals("2026-12-30", controller.currentLockSchedule().lastTriggeredMorningDate)
        assertFalse("com.whatsapp" in backend.osSuspended)
        assertFalse("com.supercell.clashroyale" in backend.osSuspended)
        assertFalse("com.instagram.android" in backend.osSuspended)
        assertFalse("com.huawei.camera" in backend.osSuspended)
        assertTrue("com.android.vending" in backend.osSuspended)
        assertTrue("com.huawei.appmarket" in backend.osSuspended)
    }

    @Test
    fun enablingScheduleWhileAlreadyInsideNightWindowEnforcesImmediately() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend()
        val afterMidnight = epoch(2026, 12, 30, 0, 45)
        val controller = createController(backend, prefs, nowMs = { afterMidnight })

        val res = controller.handleAppLock(
            action(
                "action" to "set_schedule",
                "enabled" to true,
                "night_lock_time" to "23:30",
                "morning_unlock_time" to "06:00",
                "mode" to "except_camera_gallery",
            ),
        )
        assertTrue(res["ok"]!!.jsonPrimitive.boolean)
        val state = controller.currentLockAllState()
        assertTrue(state.isLocked)
        assertEquals("schedule", state.source)
        assertEquals(LockAllMode.EXCEPT_CAMERA_GALLERY, state.mode)
        assertEquals("2026-12-29", controller.currentLockSchedule().lastTriggeredNightDate)
        assertTrue("com.whatsapp" in backend.osSuspended)
        assertFalse("com.huawei.camera" in backend.osSuspended)
    }

    @Test
    fun editingModeAndDisablingThenReEnablingScheduleInSameNightCycleWorks() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend()
        var currentMs = epoch(2026, 12, 29, 23, 35)
        val controller = createController(backend, prefs, nowMs = { currentMs })

        controller.handleAppLock(action("action" to "set_schedule", "enabled" to true, "mode" to "all"))
        assertTrue(controller.currentLockAllState().isLocked)
        assertTrue("com.huawei.camera" in backend.osSuspended)

        // Change mode to except_camera_gallery while inside the same night cycle.
        currentMs = epoch(2026, 12, 29, 23, 45)
        controller.handleAppLock(action("action" to "set_schedule", "mode" to "except_camera_gallery"))
        assertTrue(controller.currentLockAllState().isLocked)
        assertEquals(LockAllMode.EXCEPT_CAMERA_GALLERY, controller.currentLockAllState().mode)
        assertFalse("com.huawei.camera" in backend.osSuspended)
        assertTrue("com.whatsapp" in backend.osSuspended)

        // Disable schedule -> releases the schedule-initiated lock & cancels alarms.
        currentMs = epoch(2026, 12, 29, 23, 50)
        controller.handleAppLock(action("action" to "set_schedule", "enabled" to false))
        assertFalse(controller.currentLockSchedule().enabled)
        assertFalse(controller.currentLockAllState().isLocked)
        assertFalse("com.whatsapp" in backend.osSuspended)
        val am = ctx.getSystemService(AlarmManager::class.java)!!
        assertTrue(Shadows.shadowOf(am).scheduledAlarms.isEmpty())

        // Re-enable schedule 5 minutes later in the same night cycle -> locks again immediately.
        currentMs = epoch(2026, 12, 29, 23, 55)
        controller.handleAppLock(action("action" to "set_schedule", "enabled" to true, "mode" to "all"))
        assertTrue(controller.currentLockSchedule().enabled)
        assertTrue(controller.currentLockAllState().isLocked)
        assertTrue("com.whatsapp" in backend.osSuspended)
    }

    @Test
    fun staleAlarmsAreIgnoredAndEarlyDeliveryWithinGracePeriodTriggersAndReschedulesNextDay() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend()
        var currentMs = epoch(2026, 12, 29, 8, 0)
        val controller = createController(backend, prefs, nowMs = { currentMs })

        controller.handleAppLock(action("action" to "set_schedule", "enabled" to true))

        // Stale night-lock alarm at 08:00 AM must NOT lock the device.
        controller.handleScheduledNightLockNow()
        assertFalse(controller.currentLockAllState().isLocked)

        // Early night-lock alarm 30s before 23:30 triggers and schedules next night lock for tomorrow.
        currentMs = epoch(2026, 12, 29, 23, 29, 30)
        controller.handleScheduledNightLockNow()
        assertTrue(controller.currentLockAllState().isLocked)
        val am = ctx.getSystemService(AlarmManager::class.java)!!
        val triggerTimes = Shadows.shadowOf(am).scheduledAlarms.map { it.triggerAtMs }.toSet()
        assertTrue(epoch(2026, 12, 30, 23, 30) in triggerTimes)
        assertTrue(epoch(2026, 12, 30, 6, 0) in triggerTimes)

        // Stale morning-unlock alarm at 01:00 AM must NOT unlock during the night.
        currentMs = epoch(2026, 12, 30, 1, 0)
        controller.handleScheduledMorningUnlockNow()
        assertTrue(controller.currentLockAllState().isLocked)

        // Early morning-unlock alarm 30s before 06:00 unlocks cleanly.
        currentMs = epoch(2026, 12, 30, 5, 59, 30)
        controller.handleScheduledMorningUnlockNow()
        assertFalse(controller.currentLockAllState().isLocked)
    }

    @Test
    fun bootAndClockChangeRescheduleAlarmsAndCatchUp() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend()
        var currentMs = epoch(2026, 12, 29, 21, 0)
        val controller = createController(backend, prefs, nowMs = { currentMs })

        controller.handleAppLock(action("action" to "set_schedule", "enabled" to true))
        val am = ctx.getSystemService(AlarmManager::class.java)!!
        LockScheduleManager.cancelScheduleAlarms(ctx)
        assertTrue(Shadows.shadowOf(am).scheduledAlarms.isEmpty())

        // Simulate boot during night window (23:40): re-arms alarms and catches up lock.
        currentMs = epoch(2026, 12, 29, 23, 40)
        val bootDone = java.util.concurrent.CountDownLatch(1)
        controller.onBootCompleted { bootDone.countDown() }
        assertTrue(bootDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(controller.currentLockAllState().isLocked)
        assertEquals(2, Shadows.shadowOf(am).scheduledAlarms.size)

        // Simulate system clock change past morning unlock (06:10): restores normal & re-arms alarms.
        currentMs = epoch(2026, 12, 30, 6, 10)
        val clockDone = java.util.concurrent.CountDownLatch(1)
        controller.onSystemClockChanged("android.intent.action.TIME_SET") { clockDone.countDown() }
        assertTrue(clockDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(controller.currentLockAllState().isLocked)
        val nextTriggers = Shadows.shadowOf(am).scheduledAlarms.map { it.triggerAtMs }.toSet()
        assertTrue(epoch(2026, 12, 30, 23, 30) in nextTriggers)
        assertTrue(epoch(2026, 12, 31, 6, 0) in nextTriggers)
    }

    @Test
    fun foregroundAppAndReconcileCatchUpEnforceScheduleWithoutMuseLinkService() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend().apply { isServerConnected = false }
        var currentMs = epoch(2026, 12, 29, 22, 0)
        val controller = createController(backend, prefs, nowMs = { currentMs })

        controller.handleAppLock(action("action" to "set_schedule", "enabled" to true))
        assertFalse(controller.currentLockAllState().isLocked)

        // Clock moves into night window without any alarm or MuseLinkService tick.
        currentMs = epoch(2026, 12, 29, 23, 35)
        val fgDecision = controller.onForegroundApp("com.instagram.android")
        assertNotNull(fgDecision)
        assertTrue(fgDecision!!.locked)
        assertEquals("lock_all:all", fgDecision.reason)

        // Reconcile also catches up night lock and later releases at morning.
        backend.isServerConnected = true
        controller.reconcileNow()
        assertTrue(controller.currentLockAllState().isLocked)
        assertTrue("com.instagram.android" in backend.osSuspended)

        currentMs = epoch(2026, 12, 30, 6, 5)
        controller.reconcileNow()
        assertFalse(controller.currentLockAllState().isLocked)
        assertFalse("com.instagram.android" in backend.osSuspended)
    }

    @Test
    fun unrelatedParentControlsRemainIntactAndManualLockAllIsNeverWeakenedBySchedule() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        val backend = FakeBackend()
        var currentMs = epoch(2026, 12, 29, 20, 0)
        val controller = createController(backend, prefs, nowMs = { currentMs })

        // Owner PIN protection remains intact.
        assertTrue(controller.setOwnerPin("2468"))
        assertTrue(controller.hasOwnerPin())
        assertFalse(controller.verifyOwnerPin("0000"))
        assertFalse(controller.prepareCleanRemoval("0000"))

        // Enable schedule AND apply manual Parent Lock-All.
        controller.handleAppLock(action("action" to "set_schedule", "enabled" to true))
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all", "source" to "manual"))
        assertTrue(controller.currentLockAllState().isLocked)
        assertEquals("manual", controller.currentLockAllState().source)

        // Night lock alarm must NOT overwrite manual lock's source.
        currentMs = epoch(2026, 12, 29, 23, 30)
        controller.handleScheduledNightLockNow()
        assertTrue(controller.currentLockAllState().isLocked)
        assertEquals("manual", controller.currentLockAllState().source)

        // Morning unlock alarm must NOT auto-unlock a manual parent Lock-All.
        currentMs = epoch(2026, 12, 30, 6, 0)
        controller.handleScheduledMorningUnlockNow()
        assertTrue(controller.currentLockAllState().isLocked)
        assertEquals("manual", controller.currentLockAllState().source)
        assertTrue("com.whatsapp" in backend.osSuspended)

        // Disabling schedule must NOT auto-unlock a manual parent Lock-All.
        controller.handleAppLock(action("action" to "set_schedule", "enabled" to false))
        assertTrue(controller.currentLockAllState().isLocked)
        assertEquals("manual", controller.currentLockAllState().source)

        // Invalid / equal schedule times are rejected cleanly.
        val sameTimeRes = controller.handleAppLock(
            action("action" to "set_schedule", "enabled" to true, "night_lock_time" to "23:30", "morning_unlock_time" to "23:30"),
        )
        assertFalse(sameTimeRes["ok"]!!.jsonPrimitive.boolean)

        // Parent device invariant remains enforced: Parent devices never arm local schedules.
        val parentPrefs = AppPrefs(ctx)
        val parentController = createController(backend, parentPrefs, nowMs = { currentMs }, role = AppPrefs.DeviceRole.PARENT)
        val parentRes = parentController.handleAppLock(action("action" to "set_schedule", "enabled" to true))
        assertFalse(parentRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(parentRes["error"]!!.jsonPrimitive.content.contains("parent_mode_device"))
    }

    @Test
    fun parentDisplayedScheduleReflectsQueuedUpdateBeforeChildSnapshotSyncs() {
        val queuedCmd = PendingChildCommand(
            id = "sched-1",
            kind = CommandKind.SET_SCHEDULE,
            label = "Schedule 22:45–06:15 (except_camera_gallery)",
            params = JsonObject(
                mapOf(
                    "action" to JsonPrimitive("set_schedule"),
                    "enabled" to JsonPrimitive(true),
                    "night_lock_time" to JsonPrimitive("22:45"),
                    "morning_unlock_time" to JsonPrimitive("06:15"),
                    "mode" to JsonPrimitive("except_camera_gallery"),
                    "days" to JsonPrimitive("1,2,3,4,5"),
                ),
            ),
            createdAtMs = 1_000L,
            expiresAtMs = 86_401_000L,
            status = QueueItemStatus.PENDING,
        )

        // No snapshot yet (new gadget not synced): pending command keeps schedule enabled in Parent UI.
        val (pendingSched, isPending) = ParentSyncController.resolveDisplayedSchedule(
            snapshot = null,
            pendingCommands = listOf(queuedCmd),
        )
        assertTrue(isPending)
        assertTrue(pendingSched.enabled)
        assertEquals("22:45", pendingSched.nightLockTime)
        assertEquals("06:15", pendingSched.morningUnlockTime)
        assertEquals(LockAllMode.EXCEPT_CAMERA_GALLERY, pendingSched.nightLockMode)
        assertEquals(setOf(1, 2, 3, 4, 5), pendingSched.daysOfWeek)

        // Once applied and snapshot confirms, resolved schedule comes from snapshot with isPending = false.
        val confirmedSnap = ChildSnapshot(
            schedule = LockSchedule(
                enabled = true,
                nightLockTime = "22:45",
                morningUnlockTime = "06:15",
                nightLockMode = LockAllMode.EXCEPT_CAMERA_GALLERY,
                daysOfWeek = setOf(1, 2, 3, 4, 5),
            ),
        )
        val (syncedSched, stillPending) = ParentSyncController.resolveDisplayedSchedule(
            snapshot = confirmedSnap,
            pendingCommands = listOf(queuedCmd.copy(status = QueueItemStatus.APPLIED)),
        )
        assertFalse(stillPending)
        assertEquals(confirmedSnap.schedule, syncedSched)
    }
}
