// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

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
    val PROTECTED_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.huawei.contacts",
        "com.samsung.android.dialer",
        "com.android.emergency",
        "moe.shizuku.privileged.api",
    )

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

/** Pure-Kotlin policy evaluator for per-app overrides and shared Games/Social daily pools. */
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
    ): AppLockDecision {
        val group = effectiveGroup(packageName, detectedGroup, policy)
        val ownUsed = usageByPackage[packageName] ?: 0
        if (!policy.enabled || packageName in AppLockClassifier.PROTECTED_PACKAGES || packageName in protectedPackages) {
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
                val limit = rule?.dailyLimitMinutes
                val locked = limit != null && (limit <= 0 || ownUsed >= limit * 60)
                return AppLockDecision(
                    locked = locked,
                    reason = if (locked) "daily_limit_reached" else null,
                    group = group,
                    usedSeconds = ownUsed,
                    limitMinutes = limit,
                    isGroupLimit = false,
                )
            }
            AppOverrideMode.INHERIT -> {
                val groupLimit = when (group) {
                    AppGroup.GAMES -> policy.gamesLimitMinutes
                    AppGroup.SOCIAL -> policy.socialLimitMinutes
                    AppGroup.UNGROUPED -> null
                }
                if (groupLimit == null) {
                    return AppLockDecision(false, null, group, ownUsed, null, false)
                }
                val groupUsed = groupUsedSeconds(group, usageByPackage, detectedGroups, policy)
                val locked = groupLimit <= 0 || groupUsed >= groupLimit * 60
                return AppLockDecision(
                    locked = locked,
                    reason = if (locked) "group_limit_reached:${group.wire}" else null,
                    group = group,
                    usedSeconds = groupUsed,
                    limitMinutes = groupLimit,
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
    ): Set<String> {
        if (!policy.enabled) return emptySet()
        val detected = installed.associate { it.packageName to it.detectedGroup }
        val allPkgs = installed.mapTo(linkedSetOf()) { it.packageName } + policy.rules.keys
        val locked = linkedSetOf<String>()
        for (pkg in allPkgs) {
            val det = detected[pkg] ?: AppLockClassifier.classify(pkg, -1)
            if (evaluate(pkg, det, policy, usageByPackage, detected, nowMs, protectedPackages).locked) {
                locked += pkg
            }
        }
        return locked
    }
}

/** Salted SHA-256 iterated Owner PIN hashing (never stores plain text). */
object OwnerPinCrypto {
    private const val ITERATIONS = 20_000

    fun createSaltHex(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun hashPin(pin: String, saltHex: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var state = "$saltHex:$pin".encodeToByteArray()
        repeat(ITERATIONS) {
            digest.reset()
            state = digest.digest(state)
        }
        return state.joinToString("") { "%02x".format(it) }
    }

    fun verifyPin(pin: String, saltHex: String?, expectedHash: String?): Boolean {
        if (saltHex.isNullOrBlank() || expectedHash.isNullOrBlank()) return false
        val actual = hashPin(pin, saltHex)
        return MessageDigest.isEqual(actual.encodeToByteArray(), expectedHash.encodeToByteArray())
    }
}

/** Compact JSON serialization for [AppLockPolicy] and [AppLockAlert] stored in AppPrefs. */
object AppLockJson {
    fun encodePolicy(policy: AppLockPolicy): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(policy.enabled))
        put("games_limit_min", policy.gamesLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
        put("social_limit_min", policy.socialLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
        put("hide_from_recents", JsonPrimitive(policy.hideFromRecents))
        policy.ownerPinHash?.let { put("owner_pin_hash", JsonPrimitive(it)) }
        policy.ownerPinSalt?.let { put("owner_pin_salt", JsonPrimitive(it)) }
        put("rules", JsonObject(policy.rules.mapValues { (_, r) ->
            buildJsonObject {
                r.manualGroup?.let { put("group", JsonPrimitive(it.wire)) }
                put("mode", JsonPrimitive(r.mode.wire))
                r.dailyLimitMinutes?.let { put("limit_min", JsonPrimitive(it)) }
                r.tempUnlockUntilMs?.let { put("temp_unlock_until_ms", JsonPrimitive(it)) }
            }
        }))
    }

    fun decodePolicy(obj: JsonObject?): AppLockPolicy {
        if (obj == null) return AppLockPolicy()
        val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val games = if (obj["games_limit_min"] is JsonNull) null else obj["games_limit_min"]?.jsonPrimitive?.intOrNull ?: AppLockPolicy.DEFAULT_GAMES_LIMIT_MIN
        val social = if (obj["social_limit_min"] is JsonNull) null else obj["social_limit_min"]?.jsonPrimitive?.intOrNull ?: AppLockPolicy.DEFAULT_SOCIAL_LIMIT_MIN
        val hide = obj["hide_from_recents"]?.jsonPrimitive?.booleanOrNull ?: true
        val pinHash = obj["owner_pin_hash"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && obj["owner_pin_hash"] !is JsonNull }
        val pinSalt = obj["owner_pin_salt"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && obj["owner_pin_salt"] !is JsonNull }
        val rulesObj = obj["rules"] as? JsonObject
        val rules = if (rulesObj == null) {
            AppLockPolicy.defaultRules()
        } else {
            rulesObj.entries.associate { (pkg, raw) ->
                val ro = raw.jsonObject
                pkg to AppLockRule(
                    packageName = pkg,
                    manualGroup = AppGroup.parse(ro["group"]?.jsonPrimitive?.content),
                    mode = AppOverrideMode.parse(ro["mode"]?.jsonPrimitive?.content),
                    dailyLimitMinutes = ro["limit_min"]?.jsonPrimitive?.intOrNull,
                    tempUnlockUntilMs = ro["temp_unlock_until_ms"]?.jsonPrimitive?.longOrNull,
                )
            }
        }
        return AppLockPolicy(enabled, games, social, rules, pinHash, pinSalt, hide)
    }

    fun encodeAlerts(alerts: List<AppLockAlert>): JsonArray = JsonArray(alerts.map { a ->
        buildJsonObject {
            put("code", JsonPrimitive(a.code))
            put("message", JsonPrimitive(a.message))
            put("epoch_ms", JsonPrimitive(a.epochMs))
        }
    })

    fun decodeAlerts(arr: JsonElement?): List<AppLockAlert> {
        val list = (arr as? JsonArray) ?: return emptyList()
        return list.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val code = o["code"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val msg = o["message"]?.jsonPrimitive?.content ?: ""
            val ts = o["epoch_ms"]?.jsonPrimitive?.longOrNull ?: 0L
            AppLockAlert(code, msg, ts)
        }
    }
}
