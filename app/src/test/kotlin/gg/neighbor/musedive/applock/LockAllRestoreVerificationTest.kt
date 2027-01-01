// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.os.DeadObjectException
import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockPolicy
import gg.neighbor.musedive.core.command.InstalledAppMeta
import gg.neighbor.musedive.core.command.LockAllPackages
import gg.neighbor.musedive.core.command.LockAllRestore
import gg.neighbor.musedive.core.command.Params
import gg.neighbor.musedive.vdisplay.IVirtualDisplayService
import gg.neighbor.musedive.vdisplay.VirtualDisplayController
import gg.neighbor.musedive.vdisplay.VirtualDisplayShellService
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Comprehensive regression & verification suite for PR #24 restore behavior and dead-binder / clean-removal fixes:
 * - Verifies `restore_normal` and `set_enabled(false)` preserve PR #24 store retention (`APP_STORE_PACKAGES`) while
 *   truly unsuspending and OS-verifying every non-locked, non-store app.
 * - Verifies clean removal (`prepareCleanRemovalSuspend`), Parent Mode switch, and explicit `unblock` truly unsuspend
 *   stores even when UID 2000's persistent track file is missing/empty.
 * - Verifies dead-binder verification fixes in both `AppLockController.unsuspendVerified` and
 *   `VirtualDisplayController.unsuspendPackagesBatch`.
 */
@RunWith(RobolectricTestRunner::class)
class LockAllRestoreVerificationTest {

    private class RecordingBackend : PackageSuspensionBackend {
        override var isServerConnected: Boolean = true
        override var isEmbeddedServer: Boolean = true
        override val adbStartCommand: String = "adb shell start"

        val osSuspended = linkedSetOf<String>()
        val serverTracked = linkedSetOf<String>()
        val stuckOnUnsuspend = linkedSetOf<String>()
        var silentBatchLie: Boolean = false
        var dropServerDuringFilterVerify: Boolean = false
        var thirdPartyPackages: List<String> = emptyList()

        val callLog = mutableListOf<String>()
        val unsuspendCalls = mutableListOf<List<String>>()
        val unsuspendAllKnownCalls = mutableListOf<List<String>>()
        var lastWatchdogActive: Boolean = false
        var lastWatchdogLocked: List<String> = emptyList()

        override fun setPackageSuspended(packageName: String, suspended: Boolean): Boolean {
            callLog += if (suspended) "suspend:$packageName" else "unsuspend:$packageName"
            if (!isServerConnected) return false
            if (suspended) {
                osSuspended += packageName
                serverTracked += packageName
                return true
            }
            if (packageName in stuckOnUnsuspend) return false
            osSuspended.remove(packageName)
            serverTracked.remove(packageName)
            return true
        }

        override fun suspendPackagesBatch(packages: Collection<String>): Set<String> {
            val list = packages.toList()
            callLog += "suspendBatch:${list.size}"
            if (!isServerConnected) return list.toSet()
            osSuspended += list
            serverTracked += list
            return emptySet()
        }

        override fun unsuspendPackagesBatch(packages: Collection<String>): Set<String> {
            val list = packages.toList()
            unsuspendCalls += list
            callLog += "unsuspendBatch:${list.sorted().joinToString(",")}"
            if (!isServerConnected) return list.toSet()
            val failed = linkedSetOf<String>()
            for (pkg in list) {
                if (pkg in stuckOnUnsuspend) {
                    failed += pkg
                } else {
                    osSuspended.remove(pkg)
                    serverTracked.remove(pkg)
                }
            }
            return if (silentBatchLie) emptySet() else failed
        }

        override fun unsuspendAll(knownPackages: Collection<String>): Int {
            val known = knownPackages.toList()
            unsuspendAllKnownCalls += known
            callLog += "unsuspendAll:${known.size}"
            if (!isServerConnected) return 0
            // Mirror real VirtualDisplayShellService.unsuspendAll: only unsuspends serverTracked + watchdog + knownPackages
            // (NOT arbitrary osSuspended packages unknown to both app and UID 2000 track file).
            val targets = (serverTracked + lastWatchdogLocked + known).toSet()
            var count = 0
            for (pkg in targets) {
                if (pkg !in stuckOnUnsuspend) {
                    val removedOs = osSuspended.remove(pkg)
                    val removedTracked = serverTracked.remove(pkg)
                    if (removedOs || removedTracked) count++
                }
            }
            return count
        }

        override fun listThirdPartyPackages(): List<String> = thirdPartyPackages

        override fun listTrackedSuspendedPackages(): List<String> =
            if (isServerConnected) serverTracked.toList() else emptyList()

        override fun filterSuspendedPackages(packages: Collection<String>): Set<String> {
            callLog += "filterSuspended:${packages.size}"
            if (dropServerDuringFilterVerify && unsuspendCalls.isNotEmpty()) {
                // Simulates binder death during post-unsuspend verification (VirtualDisplayController returns emptySet()
                // after calling handleRemoteLost(), setting isServerConnected = false).
                isServerConnected = false
                return emptySet()
            }
            if (!isServerConnected) return emptySet()
            return packages.filterTo(linkedSetOf()) { it in osSuspended }
        }

        override fun isPackageSuspended(packageName: String): Boolean {
            callLog += "isSuspended:$packageName"
            return isServerConnected && packageName in osSuspended
        }

        override fun configureWatchdog(
            active: Boolean,
            appPackage: String,
            a11yComponent: String,
            serviceComponent: String,
            lockedPackages: List<String>,
        ) {
            lastWatchdogActive = active
            lastWatchdogLocked = lockedPackages.toList()
            callLog += "watchdog:$active:${lockedPackages.size}"
        }

        override fun drainWatchdogEvents(): List<String> = emptyList()

        override fun rebindAccessibility(a11yComponent: String): Boolean = true
    }

    private val defaultApps = listOf(
        InstalledAppMeta("com.whatsapp", "WhatsApp", AppGroup.UNGROUPED),
        InstalledAppMeta("com.supercell.clashroyale", "Clash Royale", AppGroup.GAMES),
        InstalledAppMeta("com.instagram.android", "Instagram", AppGroup.SOCIAL),
        InstalledAppMeta(AppLockPolicy.YOUTUBE_PACKAGE, "YouTube", AppGroup.UNGROUPED),
        InstalledAppMeta("com.example.study", "Study", AppGroup.UNGROUPED),
        InstalledAppMeta("com.example.blocked", "Blocked App", AppGroup.UNGROUPED),
        InstalledAppMeta("com.huawei.camera", "Camera", AppGroup.UNGROUPED),
        InstalledAppMeta("com.android.vending", "Play Store", AppGroup.UNGROUPED),
        InstalledAppMeta("com.huawei.appmarket", "AppGallery", AppGroup.UNGROUPED),
        InstalledAppMeta("com.hihonor.appmarket", "Honor AppMarket", AppGroup.UNGROUPED),
        InstalledAppMeta("com.android.settings", "Settings", AppGroup.UNGROUPED),
        InstalledAppMeta("com.custom.launcher", "Home", AppGroup.UNGROUPED),
        InstalledAppMeta("com.custom.ime", "Keyboard", AppGroup.UNGROUPED),
    )

    private fun createController(
        backend: RecordingBackend,
        prefs: AppPrefs = AppPrefs(RuntimeEnvironment.getApplication()),
        apps: List<InstalledAppMeta> = defaultApps,
    ): AppLockController {
        val ctx = RuntimeEnvironment.getApplication()
        prefs.setDeviceRole(AppPrefs.DeviceRole.CHILD)
        return AppLockController(
            context = ctx,
            prefsOverride = prefs,
            backendOverride = backend,
            installedAppsOverride = { apps },
            homePackagesOverride = { setOf("com.custom.launcher") },
            imePackagesOverride = { setOf("com.custom.ime") },
            cameraGalleryOverride = { setOf("com.huawei.camera") },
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
    fun restoreNormalRestoresExactCapsUnsuspendsNonLockedAppsKeepsStoresAndSurvivesReconcileTicks() = runBlocking {
        val backend = RecordingBackend()
        val controller = createController(backend)

        // Configure custom pre-lock normal policy.
        assertTrue(controller.handleAppLock(action("action" to "set_group_limit", "group" to "games", "minutes" to 45))["ok"]!!.jsonPrimitive.boolean)
        assertTrue(controller.handleAppLock(action("action" to "set_group_limit", "group" to "social", "minutes" to 30))["ok"]!!.jsonPrimitive.boolean)
        assertTrue(controller.handleAppLock(action("action" to "set_unlimited", "package" to "com.example.study"))["ok"]!!.jsonPrimitive.boolean)
        assertTrue(controller.handleAppLock(action("action" to "block", "package" to "com.example.blocked"))["ok"]!!.jsonPrimitive.boolean)
        assertTrue("com.example.blocked" in backend.osSuspended)

        // Apply lock_all(ALL).
        val lockRes = controller.handleAppLock(action("action" to "lock_all", "mode" to "all", "request_id" to "v-lock-1"))
        assertTrue(lockRes["ok"]!!.jsonPrimitive.boolean)
        for (pkg in listOf("com.whatsapp", "com.supercell.clashroyale", "com.instagram.android", AppLockPolicy.YOUTUBE_PACKAGE, "com.example.study", "com.example.blocked", "com.huawei.camera") + LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("$pkg should be suspended during lock_all", pkg in backend.osSuspended)
        }

        // Restore normal.
        backend.callLog.clear()
        val restoreRes = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "v-restore-1"))
        assertTrue(restoreRes["ok"]!!.jsonPrimitive.boolean)
        val payload = restoreRes["payload"]!!.jsonObject
        assertTrue(payload["verified"]!!.jsonPrimitive.boolean)
        assertEquals(0, payload["failed"]!!.jsonPrimitive.int)
        assertEquals(6, payload["restored"]!!.jsonPrimitive.int)

        // Exact pre-lock group caps preserved.
        val groups = payload["groups"]!!.jsonObject
        assertEquals(45, groups["games"]!!.jsonObject["limit_min"]!!.jsonPrimitive.int)
        assertEquals(30, groups["social"]!!.jsonObject["limit_min"]!!.jsonPrimitive.int)

        // Every non-locked, non-store app is truly unsuspended in OS.
        for (pkg in listOf("com.whatsapp", "com.supercell.clashroyale", "com.instagram.android", AppLockPolicy.YOUTUBE_PACKAGE, "com.example.study", "com.huawei.camera")) {
            assertFalse("$pkg must be unsuspended after restore_normal", pkg in backend.osSuspended)
        }
        // Explicitly blocked app AND all 3 stores remain suspended per PR #24 invariant.
        assertTrue("com.example.blocked" in backend.osSuspended)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store must remain suspended on restore_normal", store in backend.osSuspended)
        }

        // Watchdog updated BEFORE unsuspendBatch.
        val wdIdx = backend.callLog.indexOfFirst { it.startsWith("watchdog:") }
        val unsIdx = backend.callLog.indexOfFirst { it.startsWith("unsuspendBatch:") }
        assertTrue("watchdog must sync before unsuspendBatch (log=${backend.callLog})", wdIdx in 0 until unsIdx)

        // Subsequent reconcileNow() ticks must NOT re-suspend restored apps OR unsuspend stores/blocked apps.
        backend.unsuspendCalls.clear()
        repeat(3) { controller.reconcileNow() }
        assertTrue("reconcileNow ticks must not issue spurious unsuspends", backend.unsuspendCalls.isEmpty())
        for (pkg in listOf("com.whatsapp", "com.supercell.clashroyale", "com.instagram.android", AppLockPolicy.YOUTUBE_PACKAGE, "com.example.study", "com.huawei.camera")) {
            assertFalse("$pkg must stay unsuspended across reconcile ticks", pkg in backend.osSuspended)
        }
        assertTrue("com.example.blocked" in backend.osSuspended)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store must remain suspended across reconcile ticks", store in backend.osSuspended)
        }
        assertEquals(
            (setOf("com.example.blocked") + LockAllPackages.APP_STORE_PACKAGES),
            backend.lastWatchdogLocked.toSet(),
        )
    }

    @Test
    fun enforcementOffUnsuspendsBlockedAndLockAllAppsWhileRetainingAllThreeStoresAcrossReconciles() = runBlocking {
        val backend = RecordingBackend()
        val controller = createController(backend)

        controller.handleAppLock(action("action" to "block", "package" to "com.example.blocked"))
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))

        backend.callLog.clear()
        val offRes = controller.handleAppLock(action("action" to "set_enabled", "enabled" to false))
        assertTrue(offRes["ok"]!!.jsonPrimitive.boolean)
        val payload = offRes["payload"]!!.jsonObject
        assertTrue(payload["verified"]!!.jsonPrimitive.boolean)
        assertEquals(0, payload["failed"]!!.jsonPrimitive.int)
        assertEquals(7, payload["restored"]!!.jsonPrimitive.int)
        assertEquals(
            LockAllPackages.APP_STORE_PACKAGES.sorted(),
            payload["kept_suspended_stores"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // Watchdog disabled before unsuspending.
        val wdOffIdx = backend.callLog.indexOfFirst { it == "watchdog:false:0" }
        val unsIdx = backend.callLog.indexOfFirst { it.startsWith("unsuspendBatch:") }
        assertTrue("watchdog must turn off before unsuspendBatch", wdOffIdx in 0 until unsIdx)

        // Every non-store app (including previously blocked app) is unsuspended.
        for (pkg in listOf("com.whatsapp", "com.supercell.clashroyale", "com.instagram.android", AppLockPolicy.YOUTUBE_PACKAGE, "com.example.study", "com.example.blocked", "com.huawei.camera")) {
            assertFalse("$pkg must be unsuspended when enforcement is OFF", pkg in backend.osSuspended)
        }
        // All 3 stores stay suspended, even across subsequent reconcile ticks.
        repeat(2) { controller.reconcileNow() }
        assertEquals(LockAllPackages.APP_STORE_PACKAGES, backend.osSuspended)
    }

    @Test
    fun cleanRemovalUnsuspendsEverythingIncludingAllThreeStoresEvenWhenUid2000TrackFileIsEmpty() = runBlocking {
        val backend = RecordingBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        assertTrue("com.whatsapp" in backend.osSuspended)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue(store in backend.osSuspended)
        }

        // Simulate UID 2000 track file wiped AND local suspendedPackages lost, while lockAllState + OS still have packages suspended.
        backend.serverTracked.clear()
        backend.lastWatchdogLocked = emptyList()
        prefs.saveSuspendedPackages(emptySet())
        prefs.savePendingUnsuspend(emptySet())
        val restarted = createController(backend, prefs = prefs)

        val cleanRes = restarted.prepareCleanRemovalSuspend(pin = null)
        assertTrue(cleanRes.ok)
        assertFalse(cleanRes.serverWasOffline)
        assertEquals(0, cleanRes.remainingSuspendedCount)
        assertFalse("lockAllState must be cleared by clean removal", restarted.currentLockAllState().isLocked)
        assertTrue("clean removal must unsuspend every package including all 3 stores (remaining=${backend.osSuspended})", backend.osSuspended.isEmpty())
        val passedKnown = backend.unsuspendAllKnownCalls.last().toSet()
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("clean removal must pass store $store to unsuspendAll", store in passedKnown)
        }
        assertTrue("clean removal must pass lockAllState.suspendedPackages to unsuspendAll", "com.whatsapp" in passedKnown)
    }

    @Test
    fun parentModeSwitchUnsuspendsEverythingIncludingAllThreeStoresEvenWhenUid2000TrackFileIsEmpty() = runBlocking {
        val backend = RecordingBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        // Simulate UID 2000 track file wiped & local suspendedPackages cleared before switching to Parent Mode.
        backend.serverTracked.clear()
        backend.lastWatchdogLocked = emptyList()
        prefs.saveSuspendedPackages(emptySet())
        prefs.savePendingUnsuspend(emptySet())
        val restarted = createController(backend, prefs = prefs)

        prefs.setDeviceRole(AppPrefs.DeviceRole.PARENT)
        restarted.onSwitchedToParentMode()
        restarted.reconcileNow()

        assertFalse(restarted.currentLockAllState().isLocked)
        assertTrue("Parent Mode switch must unsuspend every package including all 3 stores (remaining=${backend.osSuspended})", backend.osSuspended.isEmpty())
        val passedKnown = backend.unsuspendAllKnownCalls.last().toSet()
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("Parent Mode reconcile must pass store $store to unsuspendAll", store in passedKnown)
        }
        assertTrue("Parent Mode reconcile must preserve lockAllState.suspendedPackages", "com.whatsapp" in passedKnown)
    }

    @Test
    fun unsuspendVerifiedCatchesDeadBinderDuringFilterSuspendedVerificationAndAllowsRequestIdRetry() = runBlocking {
        val backend = RecordingBackend()
        val controller = createController(backend)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))

        // Batch returns empty failed set (silentBatchLie), then binder dies inside filterSuspendedPackages()!
        backend.stuckOnUnsuspend += "com.whatsapp"
        backend.silentBatchLie = true
        backend.dropServerDuringFilterVerify = true

        val failRes = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "dead-verify-1"))
        assertFalse("dead binder during filterSuspendedPackages must NOT report ok=true", failRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(failRes["error"]!!.jsonPrimitive.content.contains("restore_unsuspend_failed"))
        val failPayload = failRes["payload"]!!.jsonObject
        assertFalse(failPayload["verified"]!!.jsonPrimitive.boolean)
        assertTrue(failPayload["failed"]!!.jsonPrimitive.int > 0)
        assertTrue("com.whatsapp" in failPayload["pending_unsuspend"]!!.jsonArray.map { it.jsonPrimitive.content })

        // Server reconnects -> retrying with the SAME request_id must actually run and verify cleanly!
        backend.isServerConnected = true
        backend.dropServerDuringFilterVerify = false
        backend.stuckOnUnsuspend.clear()
        backend.silentBatchLie = false

        val retryRes = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "dead-verify-1"))
        assertTrue("retry with same request_id must succeed after dead-binder failure", retryRes["ok"]!!.jsonPrimitive.boolean)
        assertFalse("com.whatsapp" in backend.osSuspended)
        assertEquals(0, retryRes["payload"]!!.jsonObject["failed"]!!.jsonPrimitive.int)
        assertTrue(retryRes["payload"]!!.jsonObject["pending_unsuspend"]!!.jsonArray.isEmpty())
    }

    @Test
    fun virtualDisplayControllerUnsuspendBatchPreservesAllRemainingPackagesWhenBinderDiesMidRetry() {
        val ctx = RuntimeEnvironment.getApplication()
        val controller = VirtualDisplayController(ctx)

        val stub = object : IVirtualDisplayService.Stub() {
            var alive = true
            val suspended = linkedSetOf("com.app.a", "com.app.b", "com.app.c")

            override fun isBinderAlive(): Boolean = alive

            override fun destroy() = Unit
            override fun ensureDisplay(width: Int, height: Int, densityDpi: Int): Int = -1
            override fun getDisplayId(): Int = -1
            override fun releaseDisplay() = Unit
            override fun launchApp(packageName: String?, componentName: String?): Boolean = false
            override fun tap(x: Float, y: Float, holdMs: Long, secondTapGapMs: Long): Boolean = false
            override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean = false
            override fun keyEvent(keyCode: Int): Boolean = false
            override fun inputText(text: String?): Boolean = false
            override fun captureJpeg(maxSide: Int, qualityPercent: Int): ByteArray? = null
            override fun lastError(): String = ""
            override fun isTrustedDisplay(): Boolean = false
            override fun forceStopPackage(packageName: String?): Boolean = false
            override fun configureWatchdog(active: Boolean, appPackage: String?, a11yComponent: String?, serviceComponent: String?, lockedPackages: Array<out String>?) = Unit
            override fun drainWatchdogEvents(): Array<String> = emptyArray()
            override fun isEmbeddedServer(): Boolean = true
            override fun unsuspendAll(knownPackages: Array<out String>?): Int = 0
            override fun rebindAccessibility(a11yComponent: String?): Boolean = false
            override fun suspendPackagesBatch(packages: Array<out String>?): Array<String> = emptyArray()
            override fun listThirdPartyPackages(): Array<String> = emptyArray()
            override fun listTrackedSuspendedPackages(): Array<String> = suspended.toTypedArray()

            // Batch lies and claims 0 failures while all 3 packages remain suspended.
            override fun unsuspendPackagesBatch(packages: Array<out String>?): Array<String> = emptyArray()

            override fun filterSuspendedPackages(packages: Array<out String>?): Array<String> =
                packages?.filter { it in suspended }?.toTypedArray() ?: emptyArray()

            override fun setPackageSuspended(packageName: String?, suspendedFlag: Boolean): Boolean {
                if (!alive) throw DeadObjectException("binder dead")
                if (!suspendedFlag && packageName == "com.app.a") {
                    suspended.remove("com.app.a")
                    return true
                }
                if (!suspendedFlag && packageName == "com.app.b") {
                    // Unsuspend call returns true, then binder dies right before isPackageSuspended("com.app.b").
                    return true
                }
                return false
            }

            override fun isPackageSuspended(packageName: String?): Boolean {
                if (packageName == "com.app.b") {
                    alive = false
                    throw DeadObjectException("binder died verifying com.app.b")
                }
                if (!alive) throw DeadObjectException("binder dead")
                return packageName in suspended
            }
        }

        controller.attachRemoteForTest(stub)
        val failed = controller.unsuspendPackagesBatch(listOf("com.app.a", "com.app.b", "com.app.c"))

        // com.app.a was verified unsuspended before death; BOTH com.app.b and unvisited com.app.c MUST be reported failed!
        assertEquals(setOf("com.app.b", "com.app.c"), failed)
        assertFalse("controller must mark server disconnected after dead binder", controller.isServerConnected)
    }

    @Test
    fun partialFailureRetriesIncrementallyWithSameRequestIdThenBecomesIdempotentOnSuccess() = runBlocking {
        val backend = RecordingBackend()
        val controller = createController(backend)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.stuckOnUnsuspend += listOf("com.whatsapp", "com.instagram.android")
        backend.silentBatchLie = true

        // Attempt 1: 2 packages stay suspended despite batch exit 0.
        val r1 = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "multi-retry"))
        assertFalse(r1["ok"]!!.jsonPrimitive.boolean)
        assertEquals(
            listOf("com.instagram.android", "com.whatsapp"),
            r1["payload"]!!.jsonObject["failed_packages"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // Attempt 2: com.whatsapp clears, com.instagram.android still stuck -> still fails, still retryable!
        backend.stuckOnUnsuspend.remove("com.whatsapp")
        val r2 = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "multi-retry"))
        assertFalse(r2["ok"]!!.jsonPrimitive.boolean)
        assertFalse("com.whatsapp" in backend.osSuspended)
        assertTrue("com.instagram.android" in backend.osSuspended)
        assertEquals(
            listOf("com.instagram.android"),
            r2["payload"]!!.jsonObject["failed_packages"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // Attempt 3: com.instagram.android clears -> verified success, request_id now recorded!
        backend.stuckOnUnsuspend.clear()
        backend.silentBatchLie = false
        val r3 = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "multi-retry"))
        assertTrue(r3["ok"]!!.jsonPrimitive.boolean)
        assertFalse("com.instagram.android" in backend.osSuspended)
        assertEquals(0, r3["payload"]!!.jsonObject["failed"]!!.jsonPrimitive.int)
        assertTrue(r3["payload"]!!.jsonObject["pending_unsuspend"]!!.jsonArray.isEmpty())

        // Attempt 4: same request_id is now an idempotent replay with zero backend calls.
        backend.unsuspendCalls.clear()
        val r4 = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "multi-retry"))
        assertTrue(r4["ok"]!!.jsonPrimitive.boolean)
        assertTrue("replaying applied request_id must not re-run unsuspend", backend.unsuspendCalls.isEmpty())
    }

    @Test
    fun uid2000TrackedFileAndOsOrphansAreBothIncludedInRestoreCandidateUnion() = runBlocking {
        val backend = RecordingBackend()
        backend.osSuspended += listOf("com.from.uid2000.file", "com.orphan.os.only") + LockAllPackages.APP_STORE_PACKAGES
        backend.serverTracked += listOf("com.from.uid2000.file") + LockAllPackages.APP_STORE_PACKAGES
        backend.thirdPartyPackages = listOf("com.orphan.os.only")

        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        prefs.saveSuspendedPackages(emptySet())
        prefs.savePendingUnsuspend(emptySet())
        val controller = createController(backend, prefs = prefs)

        backend.callLog.clear()
        val res = controller.handleAppLock(action("action" to "restore_normal"))
        assertTrue(res["ok"]!!.jsonPrimitive.boolean)
        assertFalse("com.from.uid2000.file" in backend.osSuspended)
        assertFalse("com.orphan.os.only" in backend.osSuspended)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store stays suspended on restore_normal", store in backend.osSuspended)
        }
        val wdIdx = backend.callLog.indexOfFirst { it.startsWith("watchdog:") }
        val unsIdx = backend.callLog.indexOfFirst { it.startsWith("unsuspendBatch:") }
        assertTrue(wdIdx in 0 until unsIdx)
    }

    @Test
    fun explicitUnblockOnStoreUnsuspendsThatStoreWhileOtherStoresStaySuspended() = runBlocking {
        val backend = RecordingBackend()
        val controller = createController(backend)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        controller.handleAppLock(action("action" to "restore_normal"))
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue(store in backend.osSuspended)
        }

        val unblockRes = controller.handleAppLock(action("action" to "unblock", "package" to "com.android.vending"))
        assertTrue(unblockRes["ok"]!!.jsonPrimitive.boolean)
        assertFalse("explicitly unblocked Play Store must be unsuspended", "com.android.vending" in backend.osSuspended)
        assertTrue("com.huawei.appmarket" in backend.osSuspended)
        assertTrue("com.hihonor.appmarket" in backend.osSuspended)
    }

    @Test
    fun shellServiceUnsuspendAllWithEmptyTrackFileUnsuspendsKnownStoresAndMultiUserDumpsysEdgeCases() {
        val trackFile = File.createTempFile("musedive_empty_track", ".txt").apply { deleteOnExit() }
        val osSuspended = linkedSetOf<String>().apply {
            add("com.whatsapp")
            addAll(LockAllPackages.APP_STORE_PACKAGES)
        }
        val ops = object : VirtualDisplayShellService.ShellOps {
            override val trackedFilePath: String get() = trackFile.absolutePath
            override fun runCmd(vararg args: String): Boolean {
                val cmd = args.toList()
                if (cmd.size >= 6 && cmd[0] == "cmd" && cmd[1] == "package" && cmd[2] == "unsuspend") {
                    osSuspended.removeAll(cmd.drop(5).toSet())
                    return true
                }
                if (cmd.size >= 3 && cmd[0] == "pm" && cmd[1] == "unsuspend") {
                    osSuspended.remove(cmd.last())
                    return true
                }
                return true
            }
            override fun runCmdOutput(vararg args: String): String = ""
            override fun queryPackageSuspended(packageName: String): Boolean = packageName in osSuspended
        }

        val svc = VirtualDisplayShellService(ops)
        val cleared = svc.unsuspendAll((listOf("com.whatsapp") + LockAllPackages.APP_STORE_PACKAGES).toTypedArray())
        assertEquals(4, cleared)
        assertTrue("unsuspendAll with empty track file must clear all known packages including stores", osSuspended.isEmpty())

        // Verify indented multi-line User 0 block and HarmonyOS App Twin User 999 isolation in dumpsys parser.
        val multilineUser0 = """
            Packages:
              Package [com.example.multiline] (deadbeef):
                User 0: ceDataInode=1 installed=true hidden=false
                  suspended=true
                  suspendParams:
                    com.android.shell:
                User 10: ceDataInode=2 installed=true hidden=false suspended=false
        """.trimIndent()
        assertTrue(LockAllRestore.isPackageSuspendedInDumpsys(multilineUser0, userId = 0))
        assertFalse(LockAllRestore.isPackageSuspendedInDumpsys(multilineUser0, userId = 10))

        val harmonyTwinOnly = """
            Packages:
              Package [com.tencent.mm] (cafebabe):
                User 0: ceDataInode=1 installed=true hidden=false suspended=false
                User 999: ceDataInode=2 installed=true hidden=false
                  suspended=true
        """.trimIndent()
        assertFalse(LockAllRestore.isPackageSuspendedInDumpsys(harmonyTwinOnly, userId = 0))
        assertTrue(LockAllRestore.isPackageSuspendedInDumpsys(harmonyTwinOnly, userId = 999))
    }
}
