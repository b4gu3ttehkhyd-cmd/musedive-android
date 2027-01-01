// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VirtualDisplayShellServiceSuspensionTest {

    private class FakeShellOps(private val trackFile: File) : VirtualDisplayShellService.ShellOps {
        val osSuspended = linkedSetOf<String>()
        /** Packages where batch `cmd package unsuspend` exits 0 without unsuspending, requiring `pm unsuspend` retry. */
        val requirePmFallback = linkedSetOf<String>()
        /** Packages that refuse every unsuspend command and stay suspended in OS. */
        val permanentlyStuck = linkedSetOf<String>()
        val executedCommands = mutableListOf<List<String>>()

        override val trackedFilePath: String get() = trackFile.absolutePath

        override fun runCmd(vararg args: String): Boolean {
            val cmd = args.toList()
            executedCommands += cmd
            // cmd package suspend --user 0 <pkgs...>
            if (cmd.size >= 6 && cmd[0] == "cmd" && cmd[1] == "package" && cmd[2] == "suspend") {
                val pkgs = cmd.drop(5)
                osSuspended += pkgs
                return true
            }
            // cmd package unsuspend --user 0 <pkgs...>
            if (cmd.size >= 6 && cmd[0] == "cmd" && cmd[1] == "package" && cmd[2] == "unsuspend") {
                val pkgs = cmd.drop(5)
                for (pkg in pkgs) {
                    if (pkg !in requirePmFallback && pkg !in permanentlyStuck) {
                        osSuspended.remove(pkg)
                    }
                }
                // Intentionally return true (exit 0) even when packages remain suspended, matching AOSP PackageManagerShellCommand!
                return true
            }
            // pm unsuspend --user 0 <pkg> OR pm unsuspend <pkg>
            if (cmd.size >= 3 && cmd[0] == "pm" && cmd[1] == "unsuspend") {
                val pkg = cmd.last()
                if (pkg !in permanentlyStuck) {
                    osSuspended.remove(pkg)
                }
                return true
            }
            return true
        }

        override fun runCmdOutput(vararg args: String): String = ""

        override fun queryPackageSuspended(packageName: String): Boolean = packageName in osSuspended
    }

    @Test
    fun unsuspendBatchVerifiesPerPackageAndRetriesFallbackCommandsWhenBatchExitsZero() {
        val trackFile = File.createTempFile("musedive_suspended_test", ".txt").apply { deleteOnExit() }
        val ops = FakeShellOps(trackFile)
        val svc = VirtualDisplayShellService(ops)

        val suspendFailed = svc.suspendPackagesBatch(arrayOf("com.whatsapp", "com.oem.quirky"))
        assertTrue(suspendFailed.isEmpty())
        assertEquals(setOf("com.whatsapp", "com.oem.quirky"), ops.osSuspended)

        // Batch `cmd package unsuspend` exits 0 but fails to unsuspend com.oem.quirky; `pm unsuspend` succeeds.
        ops.requirePmFallback += "com.oem.quirky"
        val unsuspendFailed = svc.unsuspendPackagesBatch(arrayOf("com.whatsapp", "com.oem.quirky"))

        assertTrue("fallback retry should succeed and verify", unsuspendFailed.isEmpty())
        assertFalse("com.whatsapp" in ops.osSuspended)
        assertFalse("com.oem.quirky" in ops.osSuspended)
        assertTrue(
            "pm unsuspend fallback must have been invoked for com.oem.quirky",
            ops.executedCommands.any { it.firstOrNull() == "pm" && it.getOrNull(1) == "unsuspend" && it.lastOrNull() == "com.oem.quirky" },
        )
        assertTrue(svc.listTrackedSuspendedPackages().isEmpty())
    }

    @Test
    fun unsuspendBatchReportsStillSuspendedPackageAndKeepsItTracked() {
        val trackFile = File.createTempFile("musedive_suspended_stuck", ".txt").apply { deleteOnExit() }
        val ops = FakeShellOps(trackFile)
        val svc = VirtualDisplayShellService(ops)

        svc.suspendPackagesBatch(arrayOf("com.whatsapp", "com.stuck.app"))
        ops.permanentlyStuck += "com.stuck.app"

        val failed = svc.unsuspendPackagesBatch(arrayOf("com.whatsapp", "com.stuck.app"))
        assertEquals(listOf("com.stuck.app"), failed.toList())
        assertFalse("com.whatsapp" in ops.osSuspended)
        assertTrue("com.stuck.app" in ops.osSuspended)
        assertEquals(listOf("com.stuck.app"), svc.listTrackedSuspendedPackages().toList())
        assertTrue(svc.lastError().contains("com.stuck.app"))
    }

    @Test
    fun unsuspendDropsTargetsFromWatchdogSoStalePassNeverResuspendsThem() {
        val trackFile = File.createTempFile("musedive_suspended_wd", ".txt").apply { deleteOnExit() }
        val ops = FakeShellOps(trackFile)
        val svc = VirtualDisplayShellService(ops)

        svc.suspendPackagesBatch(arrayOf("com.whatsapp", "com.android.vending"))
        svc.configureWatchdog(
            active = true,
            appPackage = "gg.neighbor.musedive",
            a11yComponent = "",
            serviceComponent = "",
            lockedPackages = arrayOf("com.whatsapp", "com.android.vending"),
        )
        // Simulate a stale watchdog pass snapshot captured before unsuspend ran.
        val staleSnapshot = setOf("com.whatsapp", "com.android.vending")

        val failed = svc.unsuspendPackagesBatch(arrayOf("com.whatsapp"))
        assertTrue(failed.isEmpty())
        assertFalse("com.whatsapp" in ops.osSuspended)

        // Running the stale watchdog pass must NOT re-suspend com.whatsapp!
        svc.reassertLockedPackagesPass(staleSnapshot)
        assertFalse("stale watchdog pass must never re-suspend unsuspended package", "com.whatsapp" in ops.osSuspended)
        assertTrue("store package remains suspended", "com.android.vending" in ops.osSuspended)
    }

    @Test
    fun listTrackedSuspendedPackagesAndFilterSuspendedPackagesWorkAcrossRestarts() {
        val trackFile = File.createTempFile("musedive_suspended_persist", ".txt").apply { deleteOnExit() }
        val ops = FakeShellOps(trackFile)
        val svc1 = VirtualDisplayShellService(ops)
        svc1.suspendPackagesBatch(arrayOf("com.whatsapp", "com.android.vending"))

        // Fresh service instance reading the persisted track file.
        val svc2 = VirtualDisplayShellService(ops)
        assertEquals(setOf("com.whatsapp", "com.android.vending"), svc2.listTrackedSuspendedPackages().toSet())
        assertEquals(
            setOf("com.whatsapp", "com.android.vending"),
            svc2.filterSuspendedPackages(arrayOf("com.whatsapp", "com.android.vending", "com.not.suspended")).toSet(),
        )
    }
}
