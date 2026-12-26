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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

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
