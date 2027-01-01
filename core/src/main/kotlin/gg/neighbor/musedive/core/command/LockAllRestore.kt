// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

/**
 * Pure-Kotlin restore, enforcement-off target selection, and `dumpsys package` User-0 suspension parsing.
 */
object LockAllRestore {
    private val USER_SECTION_REGEX = Regex("""^\s*User\s+(\d+):""")

    /**
     * Computes every package that must be unsuspended on `restore_normal`, reconciling local tracked state,
     * pending unsuspends, lock-all tracked targets, UID 2000 persisted state, and OS-verified suspended packages.
     * Never unsuspends packages still required to be locked under restored normal caps or [LockAllPackages.APP_STORE_PACKAGES].
     */
    fun selectRestoreUnsuspendTargets(
        trackedSuspended: Collection<String>,
        pendingUnsuspend: Collection<String>,
        lockAllSuspended: Collection<String>,
        serverTrackedSuspended: Collection<String>,
        osSuspendedCandidates: Collection<String>,
        desiredLocked: Set<String>,
    ): List<String> {
        val all = linkedSetOf<String>()
        for (src in listOf(trackedSuspended, pendingUnsuspend, lockAllSuspended, serverTrackedSuspended, osSuspendedCandidates)) {
            for (raw in src) {
                val pkg = raw.trim()
                if (pkg.isEmpty() || pkg in desiredLocked || LockAllPackages.isAppStorePackage(pkg)) continue
                all += pkg
            }
        }
        return all.toList()
    }

    /**
     * Computes every package that must be unsuspended when child app-lock enforcement is turned OFF.
     * Strictly excludes [LockAllPackages.ALL_APP_STORE_PACKAGES] so app stores remain suspended even while enforcement is off.
     */
    fun selectEnforcementOffUnsuspendTargets(
        trackedSuspended: Collection<String>,
        pendingUnsuspend: Collection<String>,
        lockAllSuspended: Collection<String>,
        serverTrackedSuspended: Collection<String>,
        osSuspendedCandidates: Collection<String>,
    ): List<String> = selectRestoreUnsuspendTargets(
        trackedSuspended = trackedSuspended,
        pendingUnsuspend = pendingUnsuspend,
        lockAllSuspended = lockAllSuspended,
        serverTrackedSuspended = serverTrackedSuspended,
        osSuspendedCandidates = osSuspendedCandidates,
        desiredLocked = emptySet(),
    )

    /**
     * Parses `dumpsys package <pkg>` output for [userId]'s suspension state.
     * Scopes to the matching `User <userId>:` block when user blocks are present so work profiles,
     * twin-app users, or updated-system-app `Hidden system packages:` stubs do not cause false positives/negatives.
     */
    fun isPackageSuspendedInDumpsys(dump: String, userId: Int = 0): Boolean {
        if (dump.isBlank()) return false
        var sawAnyUserHeader = false
        var inTargetUser = false
        var targetIndent = -1
        for (line in dump.lineSequence()) {
            if (sawAnyUserHeader && line.startsWith("Hidden system packages:", ignoreCase = true)) {
                break
            }
            val match = USER_SECTION_REGEX.find(line)
            if (match != null) {
                sawAnyUserHeader = true
                val foundUser = match.groupValues[1].toIntOrNull()
                inTargetUser = (foundUser == userId)
                targetIndent = if (inTargetUser) line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0) else -1
                if (inTargetUser && line.contains("suspended=true", ignoreCase = true)) {
                    return true
                }
                continue
            }
            if (inTargetUser) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val indent = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                if (indent <= targetIndent) {
                    inTargetUser = false
                    continue
                }
                if (trimmed.contains("suspended=true", ignoreCase = true)) {
                    return true
                }
            }
        }
        if (sawAnyUserHeader) return false
        return dump.contains("suspended=true", ignoreCase = true)
    }
}
