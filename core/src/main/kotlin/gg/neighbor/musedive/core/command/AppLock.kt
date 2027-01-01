// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import kotlinx.serialization.json.JsonObject

/** Built-in app lock groups: games and social share group daily pools; ungrouped apps are unlimited by default. */
enum class AppGroup(val wire: String) {
    GAMES("games"),
    SOCIAL("social"),
    UNGROUPED("ungrouped");

    companion object {
        fun parse(raw: String?): AppGroup? = when (raw?.trim()?.lowercase()) {
            "games", "game" -> GAMES
            "social", "social_media" -> SOCIAL
            "ungrouped", "other", "none" -> UNGROUPED
            else -> null
        }
    }
}

/** Per-app lock override mode. */
enum class AppOverrideMode(val wire: String) {
    INHERIT("inherit"),
    BLOCK("block"),
    LIMIT("limit"),
    UNLIMITED("unlimited");

    companion object {
        fun parse(raw: String?): AppOverrideMode = when (raw?.trim()?.lowercase()) {
            "block", "blocked" -> BLOCK
            "limit" -> LIMIT
            "unlimited" -> UNLIMITED
            else -> INHERIT
        }
    }
}

data class AppLockRule(
    val packageName: String,
    val manualGroup: AppGroup? = null,
    val mode: AppOverrideMode = AppOverrideMode.INHERIT,
    val dailyLimitMinutes: Int? = null,
    val tempUnlockUntilMs: Long? = null,
)

data class AppLockPolicy(
    val enabled: Boolean = true,
    val gamesLimitMinutes: Int? = DEFAULT_GAMES_LIMIT_MIN,
    val socialLimitMinutes: Int? = DEFAULT_SOCIAL_LIMIT_MIN,
    val rules: Map<String, AppLockRule> = defaultRules(),
    val ownerPinHash: String? = null,
    val ownerPinSalt: String? = null,
    val hideFromRecents: Boolean = true,
) {
    companion object {
        const val YOUTUBE_PACKAGE = "com.google.android.youtube"
        const val DEFAULT_YOUTUBE_LIMIT_MIN = 20
        const val DEFAULT_GAMES_LIMIT_MIN = 60
        const val DEFAULT_SOCIAL_LIMIT_MIN = 60

        fun defaultRules(): Map<String, AppLockRule> = mapOf(
            YOUTUBE_PACKAGE to AppLockRule(
                packageName = YOUTUBE_PACKAGE,
                manualGroup = AppGroup.UNGROUPED,
                mode = AppOverrideMode.LIMIT,
                dailyLimitMinutes = DEFAULT_YOUTUBE_LIMIT_MIN,
            ),
        )
    }
}

data class AppLockAlert(
    val code: String,
    val message: String,
    val epochMs: Long,
)

data class InstalledAppMeta(
    val packageName: String,
    val label: String,
    val detectedGroup: AppGroup,
)

data class AppLockDecision(
    val locked: Boolean,
    val reason: String?,
    val group: AppGroup,
    val usedSeconds: Int,
    val limitMinutes: Int?,
    val isGroupLimit: Boolean,
)

/** Optional app-lock handler attached to [PhoneActions] for `phone.app_lock` and `device.health`. */
interface AppLockActions {
    suspend fun handleAppLock(params: Params): JsonObject
    fun appLockHealthJson(): JsonObject?
}

/** Classifies games & social apps when OS category metadata is missing (e.g. HarmonyOS / AppGallery). */
object AppLockClassifier {
    val PROTECTED_PACKAGES: Set<String> = LockAllPackages.CRITICAL_SYSTEM_PACKAGES

    val SOCIAL_PACKAGES: Set<String> = setOf(
        "com.instagram.android",
        "com.instagram.barcelona", // Threads
        "com.zhiliaoapp.musically", // TikTok global
        "com.ss.android.ugc.trill", // TikTok Asia
        "com.ss.android.ugc.aweme", // Douyin
        "com.twitter.android",
        "com.reddit.frontpage",
        "com.snapchat.android",
        "com.facebook.katana",
        "com.facebook.lite",
        "com.discord",
        "tv.twitch.android.app",
        "com.xingin.xhs", // Xiaohongshu
        "tv.danmaku.bili", // Bilibili
        "com.sina.weibo",
        "com.smile.gifmaker", // Kuaishou
        "com.pinterest",
        "com.tumblr",
    )

    val GAME_PREFIXES: List<String> = listOf(
        "com.supercell.",
        "com.miHoYo.",
        "com.HoYoverse.",
        "com.tencent.tmgp.",
        "com.tencent.ig",
        "com.riotgames.",
        "com.mojang.",
        "com.roblox.",
        "com.epicgames.",
        "com.activision.",
        "com.ea.game.",
        "com.kiloo.",
        "com.innersloth.",
        "com.king.",
        "com.nianticlabs.",
        "com.garena.",
        "com.mobile.legends",
        "com.dts.freefire",
    )

    /**
     * Resolves a package's default group from Android's ApplicationInfo.category (`0` = GAME, `4` = SOCIAL)
     * plus fallback package lists for HarmonyOS/sideloaded apps.
     */
    fun classify(packageName: String, androidCategory: Int, isLegacyGameFlag: Boolean = false): AppGroup {
        if (packageName == AppLockPolicy.YOUTUBE_PACKAGE) return AppGroup.UNGROUPED
        if (isLegacyGameFlag || androidCategory == 0) return AppGroup.GAMES
        if (androidCategory == 4) return AppGroup.SOCIAL
        if (packageName in SOCIAL_PACKAGES) return AppGroup.SOCIAL
        if (GAME_PREFIXES.any { packageName.startsWith(it, ignoreCase = true) }) return AppGroup.GAMES
        return AppGroup.UNGROUPED
    }
}

/** Pure-Kotlin policy evaluator for per-app overrides, shared Games/Social daily pools, lock-all, and today-only extra time. */
object AppLockEvaluator {
    fun effectiveGroup(packageName: String, detectedGroup: AppGroup, policy: AppLockPolicy): AppGroup =
        policy.rules[packageName]?.manualGroup ?: detectedGroup

    fun groupUsedSeconds(
        group: AppGroup,
        usageByPackage: Map<String, Int>,
        detectedGroups: Map<String, AppGroup>,
        policy: AppLockPolicy,
    ): Int {
        if (group == AppGroup.UNGROUPED) return 0
        var total = 0
        for ((pkg, seconds) in usageByPackage) {
            if (seconds <= 0) continue
            val rule = policy.rules[pkg]
            if (rule?.mode == AppOverrideMode.UNLIMITED) continue
            val detected = detectedGroups[pkg] ?: AppLockClassifier.classify(pkg, -1)
            if (effectiveGroup(pkg, detected, policy) == group) {
                total += seconds
            }
        }
        return total
    }

    fun evaluate(
        packageName: String,
        detectedGroup: AppGroup,
        policy: AppLockPolicy,
        usageByPackage: Map<String, Int>,
        detectedGroups: Map<String, AppGroup>,
        nowMs: Long,
        protectedPackages: Set<String> = emptySet(),
        lockAll: LockAllState = LockAllState(),
        cameraGalleryAllowlist: Set<String> = emptySet(),
        extraTime: ExtraTimeState = ExtraTimeState(),
    ): AppLockDecision {
        val group = effectiveGroup(packageName, detectedGroup, policy)
        val ownUsed = usageByPackage[packageName] ?: 0
        if (packageName in AppLockClassifier.PROTECTED_PACKAGES || packageName in protectedPackages) {
            return AppLockDecision(false, null, group, ownUsed, null, false)
        }
        if (lockAll.isLocked) {
            val exemptByCameraGallery = lockAll.mode == LockAllMode.EXCEPT_CAMERA_GALLERY && packageName in cameraGalleryAllowlist
            if (!exemptByCameraGallery) {
                return AppLockDecision(true, "lock_all:${lockAll.mode.wire}", group, ownUsed, 0, false)
            }
        }
        if (!policy.enabled) {
            return AppLockDecision(false, null, group, ownUsed, null, false)
        }
        val rule = policy.rules[packageName]
        if (rule?.tempUnlockUntilMs != null && nowMs < rule.tempUnlockUntilMs) {
            return AppLockDecision(false, "temp_unlock", group, ownUsed, rule.dailyLimitMinutes, false)
        }
        when (rule?.mode ?: AppOverrideMode.INHERIT) {
            AppOverrideMode.UNLIMITED -> return AppLockDecision(false, null, group, ownUsed, null, false)
            AppOverrideMode.BLOCK -> return AppLockDecision(true, "blocked_by_owner", group, ownUsed, 0, false)
            AppOverrideMode.LIMIT -> {
                val baseLimit = rule?.dailyLimitMinutes
                val effectiveLimit = baseLimit?.let { it + extraTime.packageBonusMinutes(packageName) }
                val locked = effectiveLimit != null && (effectiveLimit <= 0 || ownUsed >= effectiveLimit * 60)
                return AppLockDecision(
                    locked = locked,
                    reason = if (locked) "daily_limit_reached" else null,
                    group = group,
                    usedSeconds = ownUsed,
                    limitMinutes = effectiveLimit,
                    isGroupLimit = false,
                )
            }
            AppOverrideMode.INHERIT -> {
                if (LockAllPackages.isAppStorePackage(packageName)) {
                    return AppLockDecision(
                        locked = true,
                        reason = "app_store_blocked",
                        group = group,
                        usedSeconds = ownUsed,
                        limitMinutes = 0,
                        isGroupLimit = false,
                    )
                }
                val groupLimit = when (group) {
                    AppGroup.GAMES -> policy.gamesLimitMinutes
                    AppGroup.SOCIAL -> policy.socialLimitMinutes
                    AppGroup.UNGROUPED -> null
                }
                if (groupLimit == null) {
                    return AppLockDecision(false, null, group, ownUsed, null, false)
                }
                val effectiveGroupLimit = groupLimit + extraTime.groupBonusMinutes(group)
                val groupUsed = groupUsedSeconds(group, usageByPackage, detectedGroups, policy)
                val locked = effectiveGroupLimit <= 0 || groupUsed >= effectiveGroupLimit * 60
                return AppLockDecision(
                    locked = locked,
                    reason = if (locked) "group_limit_reached:${group.wire}" else null,
                    group = group,
                    usedSeconds = groupUsed,
                    limitMinutes = effectiveGroupLimit,
                    isGroupLimit = true,
                )
            }
        }
    }

    /** Returns every package that should currently be locked (for bulk suspension/reconciliation). */
    fun lockedPackages(
        installed: Collection<InstalledAppMeta>,
        policy: AppLockPolicy,
        usageByPackage: Map<String, Int>,
        nowMs: Long,
        protectedPackages: Set<String> = emptySet(),
        lockAll: LockAllState = LockAllState(),
        cameraGalleryAllowlist: Set<String> = emptySet(),
        extraTime: ExtraTimeState = ExtraTimeState(),
        extraCandidatePackages: Collection<String> = emptyList(),
    ): Set<String> {
        if (!policy.enabled && !lockAll.isLocked) return emptySet()
        val detected = installed.associate { it.packageName to it.detectedGroup }
        val allPkgs = installed.mapTo(linkedSetOf()) { it.packageName } + policy.rules.keys + extraCandidatePackages
        val locked = linkedSetOf<String>()
        for (pkg in allPkgs) {
            val det = detected[pkg] ?: AppLockClassifier.classify(pkg, -1)
            if (evaluate(pkg, det, policy, usageByPackage, detected, nowMs, protectedPackages, lockAll, cameraGalleryAllowlist, extraTime).locked) {
                locked += pkg
            }
        }
        return locked
    }
}
