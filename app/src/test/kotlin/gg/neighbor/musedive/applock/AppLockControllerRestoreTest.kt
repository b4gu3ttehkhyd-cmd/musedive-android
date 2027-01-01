// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockPolicy
import gg.neighbor.musedive.core.command.InstalledAppMeta
import gg.neighbor.musedive.core.command.LockAllPackages
import gg.neighbor.musedive.core.command.Params
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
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

@RunWith(RobolectricTestRunner::class)
class AppLockControllerRestoreTest {

    private class FakeSuspensionBackend : PackageSuspensionBackend {
        override var isServerConnected: Boolean = true
        override var isEmbeddedServer: Boolean = true
        override val adbStartCommand: String = "adb shell start"

        val osSuspended = linkedSetOf<String>()
        val serverTracked = linkedSetOf<String>()
        val stuckOnUnsuspend = linkedSetOf<String>()
        /** Simulates AOSP `cmd package unsuspend` returning exit 0 / empty failed set while package stays suspended. */
        var silentBatchLie: Boolean = false
        var thirdPartyPackages: List<String> = emptyList()

        val callLog = mutableListOf<String>()
        val unsuspendCalls = mutableListOf<List<String>>()
        val suspendCalls = mutableListOf<List<String>>()
        var lastWatchdogActive: Boolean = false
        var lastWatchdogLocked: List<String> = emptyList()

        override fun setPackageSuspended(packageName: String, suspended: Boolean): Boolean {
            callLog += if (suspended) "suspend:$packageName" else "unsuspend:$packageName"
            if (suspended) {
                osSuspended += packageName
                serverTracked += packageName
                return true
            }
            if (packageName in stuckOnUnsuspend) {
                return false
            }
            osSuspended.remove(packageName)
            serverTracked.remove(packageName)
            return true
        }

        override fun suspendPackagesBatch(packages: Collection<String>): Set<String> {
            val list = packages.toList()
            suspendCalls += list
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

        override fun listTrackedSuspendedPackages(): List<String> = serverTracked.toList()

        override fun filterSuspendedPackages(packages: Collection<String>): Set<String> {
            callLog += "filterSuspended:${packages.size}"
            return packages.filterTo(linkedSetOf()) { it in osSuspended }
        }

        override fun isPackageSuspended(packageName: String): Boolean {
            callLog += "isSuspended:$packageName"
            return packageName in osSuspended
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
    fun restoreNormalUnsuspendsAllLockAllPackagesAndVerifiesAndSyncsWatchdogFirst() = runBlocking {
        val backend = FakeSuspensionBackend()
        val controller = createController(backend)

        val lockRes = controller.handleAppLock(action("action" to "lock_all", "mode" to "all", "request_id" to "lock-1"))
        assertTrue(lockRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue("com.whatsapp" in backend.osSuspended)
        assertTrue("com.supercell.clashroyale" in backend.osSuspended)
        assertTrue("com.instagram.android" in backend.osSuspended)
        assertTrue(AppLockPolicy.YOUTUBE_PACKAGE in backend.osSuspended)
        assertTrue("com.huawei.camera" in backend.osSuspended)
        assertTrue("com.android.vending" in backend.osSuspended)
        assertTrue("com.huawei.appmarket" in backend.osSuspended)
        assertTrue("com.hihonor.appmarket" in backend.osSuspended)

        backend.callLog.clear()
        val restoreRes = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "restore-1"))
        assertTrue(restoreRes["ok"]!!.jsonPrimitive.boolean)
        val payload = restoreRes["payload"]!!.jsonObject
        assertTrue(payload["verified"]!!.jsonPrimitive.boolean)
        assertEquals(0, payload["failed"]!!.jsonPrimitive.int)
        assertEquals(5, payload["restored"]!!.jsonPrimitive.int)

        // All non-store apps suspended by lock-all are truly unsuspended in OS.
        assertFalse("com.whatsapp" in backend.osSuspended)
        assertFalse("com.supercell.clashroyale" in backend.osSuspended)
        assertFalse("com.instagram.android" in backend.osSuspended)
        assertFalse(AppLockPolicy.YOUTUBE_PACKAGE in backend.osSuspended)
        assertFalse("com.huawei.camera" in backend.osSuspended)

        // Store packages stay suspended on restore_normal.
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store should remain suspended", store in backend.osSuspended)
        }

        // Watchdog must be updated BEFORE unsuspending so it cannot re-suspend restored packages.
        val watchdogIdx = backend.callLog.indexOfFirst { it.startsWith("watchdog:") }
        val unsuspendIdx = backend.callLog.indexOfFirst { it.startsWith("unsuspendBatch:") }
        assertTrue("watchdog sync must precede unsuspendBatch (log=${backend.callLog})", watchdogIdx in 0 until unsuspendIdx)
        // Verification ran after unsuspendBatch.
        val verifyIdx = backend.callLog.indexOfLast { it.startsWith("filterSuspended:") }
        assertTrue("verification must run after unsuspendBatch (log=${backend.callLog})", verifyIdx > unsuspendIdx)
    }

    @Test
    fun restoreNormalFailureStillSuspendedDespiteBatchExitZeroIsReportedAndRetryable() = runBlocking {
        val backend = FakeSuspensionBackend()
        val controller = createController(backend)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.stuckOnUnsuspend += "com.whatsapp"
        // Simulate AOSP `cmd package unsuspend` returning exit 0 / empty failed list while package stays suspended!
        backend.silentBatchLie = true

        val failRes = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "restore-retry-1"))
        assertFalse("restore must NOT silently claim success when package stays suspended", failRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(failRes["error"]!!.jsonPrimitive.content.contains("restore_unsuspend_failed"))
        val failPayload = failRes["payload"]!!.jsonObject
        assertFalse(failPayload["verified"]!!.jsonPrimitive.boolean)
        assertEquals(1, failPayload["failed"]!!.jsonPrimitive.int)
        assertEquals(
            listOf("com.whatsapp"),
            failPayload["failed_packages"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        // Stuck package stays in suspended_packages, pending_unsuspend, and lock_all.last_restore_failed_packages.
        assertTrue("com.whatsapp" in failPayload["suspended_packages"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("com.whatsapp" in failPayload["pending_unsuspend"]!!.jsonArray.map { it.jsonPrimitive.content })
        val lockAllObj = failPayload["lock_all"]!!.jsonObject
        assertEquals(1, lockAllObj["last_restore_failed"]!!.jsonPrimitive.int)
        assertEquals(
            listOf("com.whatsapp"),
            lockAllObj["last_restore_failed_packages"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val alerts = failPayload["alerts"]!!.jsonArray.map { it.jsonObject["code"]!!.jsonPrimitive.content }
        assertTrue("restore_unsuspend_failed" in alerts)

        // Clear transient failure and retry with the SAME request_id -> must actually retry and succeed!
        backend.stuckOnUnsuspend.clear()
        backend.silentBatchLie = false
        val retryRes = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "restore-retry-1"))
        assertTrue(retryRes["ok"]!!.jsonPrimitive.boolean)
        assertFalse("com.whatsapp" in backend.osSuspended)
        val retryPayload = retryRes["payload"]!!.jsonObject
        assertEquals(0, retryPayload["failed"]!!.jsonPrimitive.int)
        assertEquals(1, retryPayload["restored"]!!.jsonPrimitive.int)
        assertTrue(retryPayload["pending_unsuspend"]!!.jsonArray.isEmpty())
    }

    @Test
    fun restoreNormalFailureWhenServerOfflineIsReportedNotHidden() = runBlocking {
        val backend = FakeSuspensionBackend()
        val controller = createController(backend)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.isServerConnected = false

        val offlineRes = controller.handleAppLock(action("action" to "restore_normal", "request_id" to "restore-off-1"))
        assertFalse(offlineRes["ok"]!!.jsonPrimitive.boolean)
        val payload = offlineRes["payload"]!!.jsonObject
        assertEquals(0, payload["restored"]!!.jsonPrimitive.int)
        assertTrue(payload["failed"]!!.jsonPrimitive.int > 0)
        assertFalse(payload["verified"]!!.jsonPrimitive.boolean)
        assertTrue("com.whatsapp" in payload["pending_unsuspend"]!!.jsonArray.map { it.jsonPrimitive.content })

        // Once UID 2000 server comes back online and reconciles, pending packages are unsuspended while stores stay suspended.
        backend.isServerConnected = true
        controller.reconcileNow()
        assertFalse("com.whatsapp" in backend.osSuspended)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue("store $store must remain suspended", store in backend.osSuspended)
        }
    }

    @Test
    fun enforcementOffUnsuspendsNonStorePackagesAndLeavesAllThreeStoresSuspended() = runBlocking {
        val backend = FakeSuspensionBackend()
        val controller = createController(backend)

        // Lock-all active (suspends both non-store apps and all 3 store packages).
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        assertTrue("com.whatsapp" in backend.osSuspended)
        assertTrue("com.supercell.clashroyale" in backend.osSuspended)
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue(store in backend.osSuspended)
        }

        backend.callLog.clear()
        val offRes = controller.handleAppLock(action("action" to "set_enabled", "enabled" to false))
        assertTrue(offRes["ok"]!!.jsonPrimitive.boolean)
        val payload = offRes["payload"]!!.jsonObject
        assertFalse(payload["enabled"]!!.jsonPrimitive.boolean)
        assertFalse(payload["lock_all"]!!.jsonObject["active"]!!.jsonPrimitive.boolean)
        assertTrue(payload["verified"]!!.jsonPrimitive.boolean)
        assertEquals(0, payload["failed"]!!.jsonPrimitive.int)
        assertEquals(5, payload["restored"]!!.jsonPrimitive.int)
        assertEquals(
            LockAllPackages.APP_STORE_PACKAGES.sorted(),
            payload["kept_suspended_stores"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // Watchdog disabled BEFORE unsuspending.
        val watchdogIdx = backend.callLog.indexOfFirst { it == "watchdog:false:0" }
        val unsuspendIdx = backend.callLog.indexOfFirst { it.startsWith("unsuspendBatch:") }
        assertTrue("watchdog must be disabled before unsuspendBatch", watchdogIdx in 0 until unsuspendIdx)
        assertFalse(backend.lastWatchdogActive)

        // Non-store packages are truly unsuspended.
        assertFalse("com.whatsapp" in backend.osSuspended)
        assertFalse("com.supercell.clashroyale" in backend.osSuspended)
        assertFalse("com.instagram.android" in backend.osSuspended)
        assertFalse(AppLockPolicy.YOUTUBE_PACKAGE in backend.osSuspended)
        assertFalse("com.huawei.camera" in backend.osSuspended)

        // ALL THREE store packages MUST remain suspended when enforcement is off!
        assertTrue("com.android.vending" in backend.osSuspended)
        assertTrue("com.huawei.appmarket" in backend.osSuspended)
        assertTrue("com.hihonor.appmarket" in backend.osSuspended)

        // Subsequent reconcileNow() while enforcement is OFF must NOT unsuspend store packages!
        backend.unsuspendCalls.clear()
        controller.reconcileNow()
        assertTrue("reconcileNow must not unsuspend stores when enforcement is off", backend.unsuspendCalls.isEmpty())
        assertTrue("com.android.vending" in backend.osSuspended)
        assertTrue("com.huawei.appmarket" in backend.osSuspended)
        assertTrue("com.hihonor.appmarket" in backend.osSuspended)
    }

    @Test
    fun enforcementOffFailureIsReportedAndRetainedInPendingUnsuspend() = runBlocking {
        val backend = FakeSuspensionBackend()
        val controller = createController(backend)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        backend.stuckOnUnsuspend += "com.instagram.android"
        backend.silentBatchLie = true

        val offRes = controller.handleAppLock(action("action" to "set_enabled", "enabled" to false))
        assertFalse(offRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(offRes["error"]!!.jsonPrimitive.content.contains("enforcement_off_unsuspend_failed"))
        val payload = offRes["payload"]!!.jsonObject
        assertEquals(listOf("com.instagram.android"), payload["failed_packages"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("com.instagram.android" in payload["pending_unsuspend"]!!.jsonArray.map { it.jsonPrimitive.content })
        // Store packages still kept suspended.
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue(store in backend.osSuspended)
        }
    }

    @Test
    fun processDeathReconcilesOrphanedOsAndServerTrackedSuspendedPackagesOnRestore() = runBlocking {
        val backend = FakeSuspensionBackend()
        // Simulate apps left suspended in OS + UID 2000 tracked file, while app prefs lost suspendedPackages!
        backend.osSuspended += listOf("com.whatsapp", "com.supercell.clashroyale", "com.orphan.app", "com.android.vending")
        backend.serverTracked += listOf("com.whatsapp", "com.orphan.app", "com.android.vending")

        val freshPrefs = AppPrefs(RuntimeEnvironment.getApplication())
        freshPrefs.saveSuspendedPackages(emptySet())
        freshPrefs.savePendingUnsuspend(emptySet())
        val controller = createController(backend, prefs = freshPrefs)

        val restoreRes = controller.handleAppLock(action("action" to "restore_normal"))
        assertTrue(restoreRes["ok"]!!.jsonPrimitive.boolean)
        assertFalse("com.whatsapp" in backend.osSuspended)
        assertFalse("com.supercell.clashroyale" in backend.osSuspended)
        assertFalse("com.orphan.app" in backend.osSuspended)
        assertTrue("com.android.vending" in backend.osSuspended)
    }

    @Test
    fun restoreNormalAndEnforcementOffAreIdempotentAndSafeWhenNothingSuspended() = runBlocking {
        val backend = FakeSuspensionBackend()
        val controller = createController(backend)

        // Nothing suspended yet: both restore_normal and set_enabled(false) must succeed safely with no unsuspend calls.
        val r0 = controller.handleAppLock(action("action" to "restore_normal"))
        assertTrue(r0["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, r0["payload"]!!.jsonObject["restored"]!!.jsonPrimitive.int)
        assertEquals(0, r0["payload"]!!.jsonObject["failed"]!!.jsonPrimitive.int)
        assertTrue(backend.unsuspendCalls.isEmpty())

        val e0 = controller.handleAppLock(action("action" to "set_enabled", "enabled" to false))
        assertTrue(e0["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, e0["payload"]!!.jsonObject["restored"]!!.jsonPrimitive.int)
        assertTrue(backend.unsuspendCalls.isEmpty())

        // Lock-all -> restore_normal twice -> second call is a safe idempotent no-op.
        controller.handleAppLock(action("action" to "set_enabled", "enabled" to true))
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        val r1 = controller.handleAppLock(action("action" to "restore_normal"))
        assertTrue(r1["ok"]!!.jsonPrimitive.boolean)
        assertEquals(5, r1["payload"]!!.jsonObject["restored"]!!.jsonPrimitive.int)

        backend.unsuspendCalls.clear()
        val r2 = controller.handleAppLock(action("action" to "restore_normal"))
        assertTrue(r2["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, r2["payload"]!!.jsonObject["restored"]!!.jsonPrimitive.int)
        assertTrue(backend.unsuspendCalls.isEmpty())

        // Calling set_enabled(false) twice keeps stores suspended and does zero spurious unsuspend calls on 2nd call.
        val off1 = controller.handleAppLock(action("action" to "set_enabled", "enabled" to false))
        assertTrue(off1["ok"]!!.jsonPrimitive.boolean)
        backend.unsuspendCalls.clear()
        val off2 = controller.handleAppLock(action("action" to "set_enabled", "enabled" to false))
        assertTrue(off2["ok"]!!.jsonPrimitive.boolean)
        assertTrue(backend.unsuspendCalls.isEmpty())
        for (store in LockAllPackages.APP_STORE_PACKAGES) {
            assertTrue(store in backend.osSuspended)
        }
    }

    @Test
    fun lockAllNoRegressionAndProtectedPackagesRemainExcluded() = runBlocking {
        val backend = FakeSuspensionBackend()
        val selfPkg = RuntimeEnvironment.getApplication().packageName
        val appsWithSelf = defaultApps + InstalledAppMeta(selfPkg, "MuseDive", AppGroup.UNGROUPED)
        val controller = createController(backend, apps = appsWithSelf)

        val allRes = controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        assertTrue(allRes["ok"]!!.jsonPrimitive.boolean)
        // Protected / self / system / home / IME remain excluded.
        assertFalse(selfPkg in backend.osSuspended)
        assertFalse("com.android.settings" in backend.osSuspended)
        assertFalse("com.custom.launcher" in backend.osSuspended)
        assertFalse("com.custom.ime" in backend.osSuspended)
        // User apps & camera are suspended in ALL mode.
        assertTrue("com.whatsapp" in backend.osSuspended)
        assertTrue("com.huawei.camera" in backend.osSuspended)

        // Switching to EXCEPT_CAMERA_GALLERY unsuspends Camera immediately while keeping other apps suspended.
        val camRes = controller.handleAppLock(action("action" to "lock_all", "mode" to "except_camera_gallery"))
        assertTrue(camRes["ok"]!!.jsonPrimitive.boolean)
        assertFalse("com.huawei.camera" in backend.osSuspended)
        assertTrue("com.whatsapp" in backend.osSuspended)
    }

    @Test
    fun cleanRemovalAndParentModeStillUnsuspendStores() = runBlocking {
        val backend = FakeSuspensionBackend()
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val controller = createController(backend, prefs = prefs)

        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        assertTrue("com.android.vending" in backend.osSuspended)

        val cleanRes = controller.prepareCleanRemovalSuspend(pin = null)
        assertTrue(cleanRes.ok)
        assertTrue("clean removal must unsuspend all packages including stores", backend.osSuspended.isEmpty())

        // Re-lock then switch to Parent Mode -> also unsuspends stores cleanly.
        controller.handleAppLock(action("action" to "set_enabled", "enabled" to true))
        controller.handleAppLock(action("action" to "lock_all", "mode" to "all"))
        assertTrue("com.android.vending" in backend.osSuspended)
        prefs.setDeviceRole(AppPrefs.DeviceRole.PARENT)
        controller.reconcileNow()
        assertTrue("Parent Mode switch must unsuspend all packages including stores", backend.osSuspended.isEmpty())
    }
}
