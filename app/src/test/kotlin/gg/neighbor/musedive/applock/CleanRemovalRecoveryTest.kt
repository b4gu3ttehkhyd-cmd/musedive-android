// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.applock.AppLockController.CleanRemovalStatus
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockPolicy
import gg.neighbor.musedive.core.command.InstalledAppMeta
import gg.neighbor.musedive.core.command.LockAllPackages
import gg.neighbor.musedive.core.command.Params
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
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

@RunWith(RobolectricTestRunner::class)
class CleanRemovalRecoveryTest {

    private class FakeSuspensionBackend : PackageSuspensionBackend {
        override var isServerConnected: Boolean = true
        override var isEmbeddedServer: Boolean = true
        override val adbStartCommand: String = "adb shell start"

        val osSuspended = linkedSetOf<String>()
        val serverTracked = linkedSetOf<String>()
        val stuckOnUnsuspend = linkedSetOf<String>()
        /** Simulates AOSP `cmd package unsuspend` returning exit 0 / empty failed set while package stays suspended. */
        var silentBatchLie: Boolean = false
        /** If true, simulates the binder dying during `filterSuspendedPackages` verification. */
        var dropServerOnVerifyFilter: Boolean = false
        var thirdPartyPackages: List<String> = emptyList()

        val callLog = mutableListOf<String>()
        val unsuspendCalls = mutableListOf<List<String>>()
        var lastWatchdogActive: Boolean = false
        var lastWatchdogLocked: List<String> = emptyList()
        private var filterCalls = 0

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
            callLog += "unsuspendAll"
            if (!isServerConnected) return 0
            val all = (osSuspended + serverTracked + knownPackages).toSet()
            var count = 0
            for (pkg in all) {
                if (pkg !in stuckOnUnsuspend) {
                    if (osSuspended.remove(pkg) || serverTracked.remove(pkg)) count++
                }
            }
            return count
        }

        override fun listThirdPartyPackages(): List<String> = thirdPartyPackages

        override fun listTrackedSuspendedPackages(): List<String> =
            if (isServerConnected) serverTracked.toList() else emptyList()

        override fun filterSuspendedPackages(packages: Collection<String>): Set<String> {
            filterCalls++
            callLog += "filterSuspended:${packages.size}"
            if (dropServerOnVerifyFilter && filterCalls >= 2) {
                isServerConnected = false
                return emptySet()
            }
            if (!isServerConnected) return emptySet()
            return packages.filterTo(linkedSetOf()) { it in osSuspended }
        }

        override fun isPackageSuspended(packageName: String): Boolean {
            callLog += "isSuspended:$packageName"
            if (!isServerConnected) return false
            return packageName in osSuspended
        }

        override fun configureWatchdog(
            active: Boolean,
            appPackage: String,
            a11yComponent: String,
            serviceComponent: String,
            lockedPackages: List<String>,
        ) {
            if (!isServerConnected) return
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
        InstalledAppMeta("com.huawei.camera", "Camera", AppGroup.UNGROUPED),
        InstalledAppMeta("com.android.vending", "Play Store", AppGroup.UNGROUPED),
        InstalledAppMeta("com.huawei.appmarket", "AppGallery", AppGroup.UNGROUPED),
        InstalledAppMeta("com.hihonor.appmarket", "Honor AppMarket", AppGroup.UNGROUPED),
        InstalledAppMeta("com.android.settings", "Settings", AppGroup.UNGROUPED),
        InstalledAppMeta("com.custom.launcher", "Home", AppGroup.UNGROUPED),
        InstalledAppMeta("com.custom.ime", "Keyboard", AppGroup.UNGROUPED),
    )

    private fun createController(
        backend: FakeSuspensionBackend,
        prefs: AppPrefs = AppPrefs(RuntimeEnvironment.getApplication()),
        apps: List<InstalledAppMeta> = defaultApps,
        setChildRole: Boolean = true,
    ): AppLockController {
        val ctx = RuntimeEnvironment.getApplication()
        if (setChildRole) {
            prefs.setDeviceRole(AppPrefs.DeviceRole.CHILD)
        }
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
    fun cleanRemovalWhenShizukuAliveUnsuspendsAllAppsStoresAndOrphansAndVerifiesZeroSuspended() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        // Lock all apps + stores, plus add an orphaned UID 2000 tracked package not in AppPrefs.
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.osSuspended += "com.orphan.tracked"
        backend.serverTracked += "com.orphan.tracked"
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store should start suspended", store in backend.osSuspended)
        }

        backend.callLog.clear()
        val res = controller.prepareCleanRemovalSuspend(pin = null)

        assertTrue(res.ok)
        assertTrue(res.complete)
        assertTrue(res.pinValid)
        assertFalse(res.serverWasOffline)
        assertEquals(CleanRemovalStatus.COMPLETE, res.status)
        assertEquals(0, res.remainingSuspendedCount)
        assertTrue(res.remainingSuspendedPackages.isEmpty())
        assertTrue("OS must have 0 suspended packages including all stores", backend.osSuspended.isEmpty())
        assertTrue("UID 2000 tracked list must be empty", backend.serverTracked.isEmpty())
        assertFalse("Watchdog must be disabled", backend.lastWatchdogActive)
        assertFalse("Lock-all and enforcement must be off", controller.isEnabled())
        assertFalse("Pending clean removal must be false", controller.hasPendingCleanRemoval())
        assertFalse("Persisted pending flag must be false", prefs.loadPendingCleanRemoval())
        assertTrue("Persisted pending packages must be empty", prefs.loadPendingCleanRemovalPackages().isEmpty())
        assertTrue(controller.cleanRemovalState.value.isComplete)
        assertFalse(controller.cleanRemovalState.value.isBlocked)

        // Watchdog disabled BEFORE unsuspendBatch, and OS verification ran AFTER unsuspendBatch.
        val watchdogIdx = backend.callLog.indexOfFirst { it == "watchdog:false:0" }
        val unsuspendIdx = backend.callLog.indexOfFirst { it.startsWith("unsuspendBatch:") }
        val verifyIdx = backend.callLog.indexOfLast { it.startsWith("filterSuspended:") }
        assertTrue("watchdog disable must precede unsuspendBatch (log=${backend.callLog})", watchdogIdx in 0 until unsuspendIdx)
        assertTrue("OS verification must follow unsuspendBatch (log=${backend.callLog})", verifyIdx > unsuspendIdx)
    }

    @Test
    fun cleanRemovalWhenShizukuDeadPersistsPendingStateAndStoresAndReportsBlocked() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        assertTrue("com.whatsapp" in backend.osSuspended)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue(store in backend.osSuspended)
        }

        // Kill Shizuku / embedded server before attempting uninstall clean removal.
        backend.isServerConnected = false
        val res = controller.prepareCleanRemovalSuspend(pin = null)

        // Must NOT silently succeed or report complete!
        assertFalse("must NOT report ok when server is dead", res.ok)
        assertFalse("must NOT report complete when server is dead", res.complete)
        assertTrue("PIN was valid", res.pinValid)
        assertTrue(res.serverWasOffline)
        assertEquals(CleanRemovalStatus.BLOCKED_SERVER_OFFLINE, res.status)
        assertTrue(res.remainingSuspendedCount > 0)
        assertTrue("com.whatsapp" in res.remainingSuspendedPackages)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store must be persisted in remaining list", store in res.remainingSuspendedPackages)
        }

        // Persisted synchronously with commit() so it survives process death.
        assertTrue(prefs.loadPendingCleanRemoval())
        val savedPending = prefs.loadPendingCleanRemovalPackages()
        assertTrue("com.whatsapp" in savedPending)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store must be persisted in AppPrefs", store in savedPending)
        }
        assertTrue(controller.hasPendingCleanRemoval())
        assertTrue(controller.cleanRemovalState.value.isBlocked)
        assertEquals(CleanRemovalStatus.BLOCKED_SERVER_OFFLINE, controller.cleanRemovalState.value.status)
        assertFalse("prepareCleanRemoval synchronous wrapper must also return false when blocked", controller.prepareCleanRemoval(null))

        // Status JSON exposes pending clean-removal state.
        val status = controller.handleAppLock(action("action" to "status"))["payload"]!!.jsonObject
        assertTrue(status["clean_removal_pending"]!!.jsonPrimitive.boolean)
        val statusPending = status["pending_clean_removal_packages"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("com.android.vending" in statusPending)

        // Simulate process death & restart: fresh AppPrefs + fresh AppLockController still shows blocked pending state!
        val restartedPrefs = AppPrefs(RuntimeEnvironment.getApplication())
        val restartedController = createController(backend, prefs = restartedPrefs, setChildRole = false)
        assertTrue(restartedController.hasPendingCleanRemoval())
        assertTrue(restartedController.cleanRemovalState.value.isBlocked)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store must survive restart", store in restartedController.cleanRemovalState.value.pendingPackages)
        }
    }

    @Test
    fun automaticRecoveryWhenShizukuReturnsAndOnNextLaunchUnsuspendsStoresAndClearsPendingState() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.isServerConnected = false
        val blocked = controller.prepareCleanRemovalSuspend(pin = null)
        assertFalse(blocked.complete)
        assertEquals(CleanRemovalStatus.BLOCKED_SERVER_OFFLINE, blocked.status)

        // Simulate app restart with server STILL dead -> retry must keep pending state blocked.
        val restartedPrefs = AppPrefs(RuntimeEnvironment.getApplication())
        val restarted = createController(backend, prefs = restartedPrefs, setChildRole = false)
        val stillBlocked = restarted.retryPendingCleanRemovalNow()
        assertFalse(stillBlocked.complete)
        assertEquals(CleanRemovalStatus.BLOCKED_SERVER_OFFLINE, stillBlocked.status)
        assertTrue(restarted.hasPendingCleanRemoval())

        // Now Shizuku / embedded server reconnects and fires onServerConnected()!
        backend.isServerConnected = true
        restarted.onServerConnected()
        restarted.awaitWorkerIdle()

        // ALL apps + ALL 3 app stores must now be unsuspended in OS, pending state cleared, status COMPLETE!
        assertTrue("all apps and stores must be unsuspended after reconnect", backend.osSuspended.isEmpty())
        assertTrue(backend.serverTracked.isEmpty())
        assertFalse(restarted.hasPendingCleanRemoval())
        assertFalse(restartedPrefs.loadPendingCleanRemoval())
        assertTrue(restartedPrefs.loadPendingCleanRemovalPackages().isEmpty())
        assertTrue(restarted.cleanRemovalState.value.isComplete)
        assertFalse(restarted.cleanRemovalState.value.isBlocked)
    }

    @Test
    fun automaticRecoveryOnNextAppLaunchWhenServerAlreadyConnected() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.isServerConnected = false
        val blocked = controller.prepareCleanRemovalSuspend(pin = null)
        assertFalse(blocked.complete)

        // Server is restarted externally before the next app launch.
        backend.isServerConnected = true
        val nextLaunchPrefs = AppPrefs(RuntimeEnvironment.getApplication())
        val nextLaunchController = createController(backend, prefs = nextLaunchPrefs, setChildRole = false)
        assertTrue("pending flag reloaded before launch retry runs", nextLaunchController.hasPendingCleanRemoval())

        // Simulates MuseDiveApp.onCreate() calling retryPendingCleanRemovalAsync().
        nextLaunchController.retryPendingCleanRemovalAsync()
        nextLaunchController.awaitWorkerIdle()

        assertTrue("OS must have 0 suspended apps/stores after next-launch recovery", backend.osSuspended.isEmpty())
        assertFalse(nextLaunchController.hasPendingCleanRemoval())
        assertFalse(nextLaunchPrefs.loadPendingCleanRemoval())
        assertTrue(nextLaunchController.cleanRemovalState.value.isComplete)
    }

    @Test
    fun partialUnsuspendFailureKeepsFailedPackagesPersistedUntilVerifiedClear() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        // Simulate Play Store + WhatsApp refusing unsuspend even though batch command lies and exits 0.
        backend.stuckOnUnsuspend += listOf("com.android.vending", "com.whatsapp")
        backend.silentBatchLie = true

        val partial = controller.prepareCleanRemovalSuspend(pin = null)
        assertFalse("must NOT report ok on partial failure", partial.ok)
        assertFalse("must NOT report complete on partial failure", partial.complete)
        assertTrue(partial.pinValid)
        assertFalse(partial.serverWasOffline)
        assertEquals(CleanRemovalStatus.BLOCKED_UNSUSPEND_FAILED, partial.status)
        assertEquals(listOf("com.android.vending", "com.whatsapp"), partial.remainingSuspendedPackages)
        assertEquals(2, partial.remainingSuspendedCount)
        assertTrue("other apps were unsuspended", "com.supercell.clashroyale" !in backend.osSuspended)
        assertTrue("other stores were unsuspended", "com.huawei.appmarket" !in backend.osSuspended)

        // Only the failed packages stay persisted in AppPrefs!
        assertTrue(prefs.loadPendingCleanRemoval())
        assertEquals(setOf("com.android.vending", "com.whatsapp"), prefs.loadPendingCleanRemovalPackages())
        assertTrue(controller.cleanRemovalState.value.isBlocked)
        assertEquals(listOf("com.android.vending", "com.whatsapp"), controller.cleanRemovalState.value.pendingPackages)

        // Survives restart and stays blocked until transient failure is fixed.
        val restarted = createController(backend, prefs = AppPrefs(RuntimeEnvironment.getApplication()), setChildRole = false)
        assertTrue(restarted.hasPendingCleanRemoval())
        val retryStillBlocked = restarted.retryPendingCleanRemovalSuspend()
        assertFalse(retryStillBlocked.complete)
        assertEquals(listOf("com.android.vending", "com.whatsapp"), retryStillBlocked.remainingSuspendedPackages)

        // Transient failure clears -> retry unsuspends remaining packages, verifies 0 suspended, marks complete!
        backend.stuckOnUnsuspend.clear()
        backend.silentBatchLie = false
        val retryOk = restarted.retryPendingCleanRemovalSuspend()
        assertTrue(retryOk.ok)
        assertTrue(retryOk.complete)
        assertEquals(CleanRemovalStatus.COMPLETE, retryOk.status)
        assertEquals(0, retryOk.remainingSuspendedCount)
        assertTrue(backend.osSuspended.isEmpty())
        assertFalse(restarted.hasPendingCleanRemoval())
        assertFalse(AppPrefs(RuntimeEnvironment.getApplication()).loadPendingCleanRemoval())
        assertTrue(restarted.cleanRemovalState.value.isComplete)
    }

    @Test
    fun outOfBandRepairWorksOutsideUninstallFlowIncludingStoresAndOfflineRecovery() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        // Lock-all -> turn enforcement off (PR #24 intentionally keeps app stores suspended when enforcement is off).
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        val offRes = controller.handleAppLock(action("action" to "set_enabled", "enabled" to false))
        assertTrue(offRes["ok"]!!.jsonPrimitive.boolean)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("PR #24 invariant: store $store stays suspended on enforcement-off", store in backend.osSuspended)
        }

        // Out-of-band repair OUTSIDE the uninstall flow unsuspends all remaining apps AND all 3 stores!
        val repairRes = controller.repairSuspendedAppsSuspend()
        assertTrue(repairRes.ok)
        assertTrue(repairRes.complete)
        assertEquals(CleanRemovalStatus.COMPLETE, repairRes.status)
        assertTrue("repair must unsuspend all stores and apps", backend.osSuspended.isEmpty())
        assertFalse(controller.hasPendingCleanRemoval())

        // Out-of-band repair while Shizuku is offline persists pending recovery & completes when Shizuku returns.
        controller.handleAppLock(action("action" to "set_enabled", "enabled" to true))
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.isServerConnected = false
        val offlineRepair = controller.repairSuspendedAppsSuspend()
        assertFalse(offlineRepair.complete)
        assertEquals(CleanRemovalStatus.BLOCKED_SERVER_OFFLINE, offlineRepair.status)
        assertTrue(controller.hasPendingCleanRemoval())

        backend.isServerConnected = true
        controller.onServerConnected()
        controller.awaitWorkerIdle()
        assertTrue("auto-recovery after offline repair must clear all apps & stores", backend.osSuspended.isEmpty())
        assertFalse(controller.hasPendingCleanRemoval())
        assertTrue(controller.cleanRemovalState.value.isComplete)
    }

    @Test
    fun midVerificationServerDropNeverSilentlyClaimsComplete() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.dropServerOnVerifyFilter = true

        val res = controller.prepareCleanRemovalSuspend(pin = null)
        assertFalse("must NOT claim complete when server dies during verification", res.ok)
        assertFalse(res.complete)
        assertTrue(res.serverWasOffline)
        assertEquals(CleanRemovalStatus.BLOCKED_SERVER_OFFLINE, res.status)
        assertTrue(controller.hasPendingCleanRemoval())
        assertTrue(prefs.loadPendingCleanRemoval())
    }

    @Test
    fun wrongOwnerPinIsRejectedWithoutModifyingSuspensionState() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        assertTrue(controller.setOwnerPin("2468"))
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        val beforeCount = backend.osSuspended.size
        assertTrue(beforeCount > 0)

        val badPin = controller.prepareCleanRemovalSuspend(pin = "9999")
        assertFalse(badPin.ok)
        assertFalse(badPin.complete)
        assertFalse(badPin.pinValid)
        assertEquals(CleanRemovalStatus.PIN_REJECTED, badPin.status)
        assertEquals(beforeCount, backend.osSuspended.size)
        assertFalse(controller.hasPendingCleanRemoval())
    }

    @Test
    fun switchToParentModeWhileServerDeadPersistsStoresAndRecoversOnReconnect() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        assertTrue("com.android.vending" in backend.osSuspended)

        backend.isServerConnected = false
        prefs.setParentMode(true)
        controller.onSwitchedToParentMode()
        controller.awaitWorkerIdle()

        assertTrue(controller.hasPendingCleanRemoval())
        assertTrue(prefs.loadPendingCleanRemoval())
        assertTrue("com.android.vending" in prefs.loadPendingCleanRemovalPackages())
        assertTrue(controller.cleanRemovalState.value.isBlocked)

        backend.isServerConnected = true
        controller.onServerConnected()
        controller.awaitWorkerIdle()

        assertTrue("all apps and stores must be unsuspended when server returns in Parent Mode", backend.osSuspended.isEmpty())
        assertFalse(controller.hasPendingCleanRemoval())
        assertTrue(controller.cleanRemovalState.value.isComplete)
    }
}
