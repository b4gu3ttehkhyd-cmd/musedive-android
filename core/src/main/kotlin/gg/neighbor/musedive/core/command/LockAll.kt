// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Lock-all enforcement mode on a child device. */
enum class LockAllMode(val wire: String) {
    NONE("none"),
    ALL("all"),
    EXCEPT_CAMERA_GALLERY("except_camera_gallery");

    companion object {
        fun parse(raw: String?): LockAllMode = when (raw?.trim()?.lowercase()) {
            "all", "lock_all" -> ALL
            "except_camera_gallery", "camera_gallery", "camera+gallery" -> EXCEPT_CAMERA_GALLERY
            else -> NONE
        }
    }
}

/** Exact pre-lock policy snapshot so `restore_normal` returns every previous cap verbatim. */
data class LockAllPolicySnapshot(
    val enabled: Boolean,
    val gamesLimitMinutes: Int?,
    val socialLimitMinutes: Int?,
    val rules: Map<String, AppLockRule>,
    val capturedAtMs: Long,
)

/** Persistent lock-all runtime state on the child phone and mirrored in Parent snapshots. */
data class LockAllState(
    val active: Boolean = false,
    val mode: LockAllMode = LockAllMode.NONE,
    val appliedAtMs: Long = 0L,
    val blockedCount: Int = 0,
    val totalCount: Int = 0,
    val failedCount: Int = 0,
    val failedPackages: List<String> = emptyList(),
    val source: String = "manual",
    val requestId: String? = null,
    val snapshot: LockAllPolicySnapshot? = null,
    val lastRestoreAtMs: Long = 0L,
    val lastRestoreRestoredCount: Int = 0,
    val lastRestoreFailedCount: Int = 0,
    val lastRestoreFailedPackages: List<String> = emptyList(),
    val suspendedPackages: List<String> = emptyList(),
) {
    val isLocked: Boolean get() = active && mode != LockAllMode.NONE
}

/** Daily night-lock / morning-unlock schedule (local timezone; default 23:30–06:00). */
data class LockSchedule(
    val enabled: Boolean = false,
    val nightLockTime: String = DEFAULT_NIGHT_LOCK,
    val morningUnlockTime: String = DEFAULT_MORNING_UNLOCK,
    val nightLockMode: LockAllMode = LockAllMode.ALL,
    val daysOfWeek: Set<Int> = ALL_DAYS,
    val lastTriggeredNightDate: String? = null,
    val lastTriggeredMorningDate: String? = null,
) {
    companion object {
        const val DEFAULT_NIGHT_LOCK = "23:30"
        const val DEFAULT_MORNING_UNLOCK = "06:00"
        val ALL_DAYS: Set<Int> = setOf(1, 2, 3, 4, 5, 6, 7)

        fun parseTimeMinutes(hhmm: String?): Int? {
            val parts = hhmm?.trim()?.split(':') ?: return null
            if (parts.size != 2) return null
            val h = parts[0].toIntOrNull() ?: return null
            val m = parts[1].toIntOrNull() ?: return null
            if (h !in 0..23 || m !in 0..59) return null
            return h * 60 + m
        }

        fun formatTimeMinutes(totalMinutes: Int): String {
            val clamped = ((totalMinutes % 1440) + 1440) % 1440
            return "%02d:%02d".format(clamped / 60, clamped % 60)
        }

        /** Validates and normalizes `(nightLockTime, morningUnlockTime)` to `HH:mm`, returning null if invalid or equal. */
        fun normalizeWindow(nightLockTime: String?, morningUnlockTime: String?): Pair<String, String>? {
            val nightMin = parseTimeMinutes(nightLockTime) ?: return null
            val morningMin = parseTimeMinutes(morningUnlockTime) ?: return null
            if (nightMin == morningMin) return null
            return formatTimeMinutes(nightMin) to formatTimeMinutes(morningMin)
        }
    }

    /** True when [nowMs] falls inside the scheduled night-lock window for [zone]. */
    fun isInsideNightWindow(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (!enabled) return false
        val nightMin = parseTimeMinutes(nightLockTime) ?: return false
        val morningMin = parseTimeMinutes(morningUnlockTime) ?: return false
        if (nightMin == morningMin) return false
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val curMin = zdt.hour * 60 + zdt.minute
        val todayDow = zdt.dayOfWeek.value
        val yesterdayDow = zdt.minusDays(1).dayOfWeek.value
        return if (nightMin > morningMin) {
            // Overnight window (e.g., 23:30 -> 06:00).
            (curMin >= nightMin && todayDow in daysOfWeek) ||
                (curMin < morningMin && yesterdayDow in daysOfWeek)
        } else {
            // Same-day window (e.g., 01:00 -> 06:00).
            curMin in nightMin until morningMin && todayDow in daysOfWeek
        }
    }

    /** Returns the cycle date key (`YYYY-MM-DD`) of the active night window, or null if outside. */
    fun activeNightCycleDate(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String? {
        if (!isInsideNightWindow(nowMs, zone)) return null
        val nightMin = parseTimeMinutes(nightLockTime) ?: return null
        val morningMin = parseTimeMinutes(morningUnlockTime) ?: return null
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val curMin = zdt.hour * 60 + zdt.minute
        val cycleDate = if (nightMin > morningMin && curMin < morningMin) zdt.toLocalDate().minusDays(1) else zdt.toLocalDate()
        return cycleDate.toString()
    }

    /** Next upcoming epoch ms for either the night-lock or morning-unlock boundary strictly after [nowMs]. */
    fun nextTriggerEpochMs(isNightLock: Boolean, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
        if (!enabled || daysOfWeek.isEmpty()) return null
        val targetMin = parseTimeMinutes(if (isNightLock) nightLockTime else morningUnlockTime) ?: return null
        val nightMin = parseTimeMinutes(nightLockTime) ?: return null
        val morningMin = parseTimeMinutes(morningUnlockTime) ?: return null
        if (nightMin == morningMin) return null
        val targetTime = LocalTime.of(targetMin / 60, targetMin % 60)
        val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
        val overnight = nightMin > morningMin
        for (offsetDays in 0L..8L) {
            val candidateDate = nowZdt.toLocalDate().plusDays(offsetDays)
            val triggerDow = if (!isNightLock && overnight) candidateDate.minusDays(1).dayOfWeek.value else candidateDate.dayOfWeek.value
            if (triggerDow !in daysOfWeek) continue
            val candidateMs = candidateDate.atTime(targetTime).atZone(zone).toInstant().toEpochMilli()
            if (candidateMs > nowMs) return candidateMs
        }
        return null
    }
}

/** Today-only extra-time bonuses (`grant_extra_time`), automatically cleared at midnight. */
data class ExtraTimeState(
    val date: String = "",
    val bonusMinutesByTarget: Map<String, Int> = emptyMap(),
) {
    fun forDate(today: String): ExtraTimeState =
        if (date == today) this else ExtraTimeState(date = today, bonusMinutesByTarget = emptyMap())

    fun groupBonusMinutes(group: AppGroup): Int = when (group) {
        AppGroup.GAMES -> bonusMinutesByTarget[TARGET_GAMES] ?: 0
        AppGroup.SOCIAL -> bonusMinutesByTarget[TARGET_SOCIAL] ?: 0
        AppGroup.UNGROUPED -> 0
    }

    fun packageBonusMinutes(packageName: String): Int = bonusMinutesByTarget[packageName] ?: 0

    fun addBonus(today: String, targetKey: String, minutes: Int): ExtraTimeState {
        val base = forDate(today)
        if (minutes <= 0) return base
        val clean = targetKey.trim()
        if (clean.isEmpty()) return base
        val next = base.bonusMinutesByTarget.toMutableMap()
        next[clean] = ((next[clean] ?: 0) + minutes).coerceAtMost(720)
        return base.copy(bonusMinutesByTarget = next)
    }

    companion object {
        const val TARGET_GAMES = "group:games"
        const val TARGET_SOCIAL = "group:social"

        fun endOfDayEpochMs(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
            val nextMidnight = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().plusDays(1)
                .atStartOfDay(zone).toInstant().toEpochMilli()
            return nextMidnight
        }
    }
}

/** Package classification sets for Lock-All protection, Camera + Gallery allowlist, and App Stores. */
object LockAllPackages {
    /** Core app stores that stay locked on `restore_normal` and enforcement-off. */
    val APP_STORE_PACKAGES: Set<String> = setOf(
        "com.android.vending",
        "com.huawei.appmarket",
        "com.hihonor.appmarket",
    )

    /** Additional OEM & third-party app stores enforced when installed on the child device. */
    val EXTRA_APP_STORE_PACKAGES: Set<String> = setOf(
        "com.sec.android.app.samsungapps",
        "com.xiaomi.market",
        "com.heytap.market",
        "com.oppo.market",
        "com.bbk.appstore",
        "com.aurora.store",
        "org.fdroid.fdroid",
    )

    /** Full set of known app stores that must be truly Android-suspended during lock/lock-all. */
    val ALL_APP_STORE_PACKAGES: Set<String> = APP_STORE_PACKAGES + EXTRA_APP_STORE_PACKAGES

    fun isAppStorePackage(packageName: String): Boolean = packageName in ALL_APP_STORE_PACKAGES

    /** Critical system packages that can never be suspended during Lock-All. Messaging/chat apps are NOT protected. */
    val CRITICAL_SYSTEM_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.telecom",
        "com.android.server.telecom",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.contacts",
        "com.huawei.contacts",
        "com.samsung.android.dialer",
        "com.android.incallui",
        "com.android.emergency",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.huawei.systemmanager",
        "com.hihonor.systemmanager",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "moe.shizuku.privileged.api",
        "com.google.android.gms",
        "com.huawei.hwid",
        "com.huawei.hms",
    )

    /** Known OEM/AOSP Camera and Gallery packages allowed under `except_camera_gallery`. */
    val CAMERA_GALLERY_PACKAGES: Set<String> = setOf(
        "com.huawei.camera",
        "com.hihonor.camera",
        "com.android.gallery3d",
        "com.huawei.photos",
        "com.hihonor.photos",
        "com.android.camera",
        "com.android.camera2",
        "com.google.android.GoogleCamera",
        "com.google.android.apps.photos",
        "com.google.android.apps.photosgo",
        "com.sec.android.app.camera",
        "com.sec.android.gallery3d",
        "com.miui.camera",
        "com.miui.gallery",
        "com.oplus.camera",
        "com.coloros.gallery3d",
        "com.oneplus.camera",
        "com.oneplus.gallery",
        "com.vivo.gallery",
        "com.android.camera.CameraActivity",
    )

    /** Filters dynamic Camera/Gallery intent candidates so social/games/stores/browsers cannot sneak in. */
    fun isSafeCameraGalleryCandidate(packageName: String, isSystemApp: Boolean): Boolean {
        if (packageName in CAMERA_GALLERY_PACKAGES) return true
        if (!isSystemApp) return false
        if (isAppStorePackage(packageName)) return false
        if (packageName == AppLockPolicy.YOUTUBE_PACKAGE) return false
        if (AppLockClassifier.classify(packageName, -1) != AppGroup.UNGROUPED) return false
        val lower = packageName.lowercase()
        if ("browser" in lower || "chrome" in lower || "firefox" in lower || "webview" in lower) return false
        return "camera" in lower || "gallery" in lower || "photos" in lower || "album" in lower
    }

    /** Deduplicates and computes exact targets to suspend for [mode], never including [protectedPackages]. */
    fun selectLockAllTargets(
        candidatePackages: Collection<String>,
        mode: LockAllMode,
        protectedPackages: Set<String>,
        cameraGalleryAllowlist: Set<String>,
    ): List<String> {
        if (mode == LockAllMode.NONE) return emptyList()
        val exempt = if (mode == LockAllMode.EXCEPT_CAMERA_GALLERY) {
            protectedPackages + cameraGalleryAllowlist
        } else {
            protectedPackages
        }
        val deduped = linkedSetOf<String>()
        for (raw in candidatePackages) {
            val pkg = raw.trim()
            if (pkg.isEmpty() || pkg in exempt) continue
            deduped += pkg
        }
        return deduped.toList()
    }

    /** Ensures installed app stores remain blocked when restoring normal caps. */
    fun restorePolicyFromSnapshot(
        snapshot: LockAllPolicySnapshot?,
        fallbackPolicy: AppLockPolicy,
        installedPackages: Set<String>,
    ): AppLockPolicy {
        val base = if (snapshot != null) {
            fallbackPolicy.copy(
                enabled = snapshot.enabled,
                gamesLimitMinutes = snapshot.gamesLimitMinutes,
                socialLimitMinutes = snapshot.socialLimitMinutes,
                rules = snapshot.rules,
            )
        } else {
            fallbackPolicy
        }
        val nextRules = base.rules.toMutableMap()
        for (store in ALL_APP_STORE_PACKAGES) {
            if (store in installedPackages || store in nextRules) {
                val existing = nextRules[store] ?: AppLockRule(store)
                nextRules[store] = existing.copy(mode = AppOverrideMode.BLOCK, tempUnlockUntilMs = null)
            }
        }
        return base.copy(rules = nextRules)
    }
}
