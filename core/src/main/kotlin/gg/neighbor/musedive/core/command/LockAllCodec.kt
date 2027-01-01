// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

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

/** Compact JSON serialization for [LockAllState], [LockSchedule], and [ExtraTimeState]. */
object LockAllJson {
    fun encodeLockAllState(state: LockAllState, includeSnapshot: Boolean = true): JsonObject = buildJsonObject {
        put("active", JsonPrimitive(state.active))
        put("mode", JsonPrimitive(state.mode.wire))
        put("applied_at_ms", JsonPrimitive(state.appliedAtMs))
        put("blocked", JsonPrimitive(state.blockedCount))
        put("total", JsonPrimitive(state.totalCount))
        put("failed", JsonPrimitive(state.failedCount))
        put("failed_packages", JsonArray(state.failedPackages.map(::JsonPrimitive)))
        put("source", JsonPrimitive(state.source))
        state.requestId?.let { put("request_id", JsonPrimitive(it)) }
        put("last_restore_at_ms", JsonPrimitive(state.lastRestoreAtMs))
        put("last_restore_restored", JsonPrimitive(state.lastRestoreRestoredCount))
        put("last_restore_failed", JsonPrimitive(state.lastRestoreFailedCount))
        put("last_restore_failed_packages", JsonArray(state.lastRestoreFailedPackages.map(::JsonPrimitive)))
        if (includeSnapshot) {
            if (state.suspendedPackages.isNotEmpty()) {
                put("suspended_packages", JsonArray(state.suspendedPackages.map(::JsonPrimitive)))
            }
            if (state.snapshot != null) {
                put("snapshot", encodeSnapshot(state.snapshot))
            }
        }
    }

    fun decodeLockAllState(el: JsonElement?): LockAllState {
        val o = el as? JsonObject ?: return LockAllState()
        val mode = LockAllMode.parse(o.strOrNull("mode"))
        val active = (o["active"]?.jsonPrimitive?.booleanOrNull ?: false) && mode != LockAllMode.NONE
        val failedPkgs = (o["failed_packages"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
            .orEmpty()
        val restoreFailedPkgs = (o["last_restore_failed_packages"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
            .orEmpty()
        val lockAllSuspendedPkgs = (o["suspended_packages"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
            .orEmpty()
        return LockAllState(
            active = active,
            mode = if (active) mode else LockAllMode.NONE,
            appliedAtMs = o["applied_at_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
            blockedCount = o["blocked"]?.jsonPrimitive?.intOrNull ?: 0,
            totalCount = o["total"]?.jsonPrimitive?.intOrNull ?: 0,
            failedCount = o["failed"]?.jsonPrimitive?.intOrNull ?: failedPkgs.size,
            failedPackages = failedPkgs,
            source = o.strOrNull("source") ?: "manual",
            requestId = o.strOrNull("request_id"),
            snapshot = decodeSnapshot(o["snapshot"]),
            lastRestoreAtMs = o["last_restore_at_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
            lastRestoreRestoredCount = o["last_restore_restored"]?.jsonPrimitive?.intOrNull ?: 0,
            lastRestoreFailedCount = o["last_restore_failed"]?.jsonPrimitive?.intOrNull ?: restoreFailedPkgs.size,
            lastRestoreFailedPackages = restoreFailedPkgs,
            suspendedPackages = lockAllSuspendedPkgs,
        )
    }

    fun encodeSnapshot(snap: LockAllPolicySnapshot): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(snap.enabled))
        put("games_limit_min", snap.gamesLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
        put("social_limit_min", snap.socialLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
        put("captured_at_ms", JsonPrimitive(snap.capturedAtMs))
        put("rules", JsonObject(snap.rules.mapValues { (_, r) ->
            buildJsonObject {
                r.manualGroup?.let { put("group", JsonPrimitive(it.wire)) }
                put("mode", JsonPrimitive(r.mode.wire))
                r.dailyLimitMinutes?.let { put("limit_min", JsonPrimitive(it)) }
                r.tempUnlockUntilMs?.let { put("temp_unlock_until_ms", JsonPrimitive(it)) }
            }
        }))
    }

    fun decodeSnapshot(el: JsonElement?): LockAllPolicySnapshot? {
        val o = el as? JsonObject ?: return null
        val enabled = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val games = if (o["games_limit_min"] is JsonNull) null else o["games_limit_min"]?.jsonPrimitive?.intOrNull
        val social = if (o["social_limit_min"] is JsonNull) null else o["social_limit_min"]?.jsonPrimitive?.intOrNull
        val capturedAt = o["captured_at_ms"]?.jsonPrimitive?.longOrNull ?: 0L
        val rulesObj = o["rules"] as? JsonObject ?: JsonObject(emptyMap())
        val rules = rulesObj.entries.associate { (pkg, raw) ->
            val ro = raw.jsonObject
            pkg to AppLockRule(
                packageName = pkg,
                manualGroup = AppGroup.parse(ro.strOrNull("group")),
                mode = AppOverrideMode.parse(ro.strOrNull("mode")),
                dailyLimitMinutes = ro["limit_min"]?.jsonPrimitive?.intOrNull,
                tempUnlockUntilMs = ro["temp_unlock_until_ms"]?.jsonPrimitive?.longOrNull,
            )
        }
        return LockAllPolicySnapshot(enabled, games, social, rules, capturedAt)
    }

    fun encodeSchedule(schedule: LockSchedule): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(schedule.enabled))
        put("night_lock_time", JsonPrimitive(schedule.nightLockTime))
        put("morning_unlock_time", JsonPrimitive(schedule.morningUnlockTime))
        put("mode", JsonPrimitive(schedule.nightLockMode.wire))
        put("days", JsonArray(schedule.daysOfWeek.sorted().map(::JsonPrimitive)))
        schedule.lastTriggeredNightDate?.let { put("last_night_date", JsonPrimitive(it)) }
        schedule.lastTriggeredMorningDate?.let { put("last_morning_date", JsonPrimitive(it)) }
    }

    fun decodeSchedule(el: JsonElement?): LockSchedule {
        val o = el as? JsonObject ?: return LockSchedule()
        val enabled = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
        val night = o.strOrNull("night_lock_time")
            ?.takeIf { LockSchedule.parseTimeMinutes(it) != null }
            ?: LockSchedule.DEFAULT_NIGHT_LOCK
        val morning = o.strOrNull("morning_unlock_time")
            ?.takeIf { LockSchedule.parseTimeMinutes(it) != null }
            ?: LockSchedule.DEFAULT_MORNING_UNLOCK
        val rawMode = LockAllMode.parse(o.strOrNull("mode"))
        val mode = if (rawMode == LockAllMode.NONE) LockAllMode.ALL else rawMode
        val days = (o["days"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.intOrNull?.takeIf { d -> d in 1..7 } }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: LockSchedule.ALL_DAYS
        return LockSchedule(
            enabled = enabled,
            nightLockTime = night,
            morningUnlockTime = morning,
            nightLockMode = mode,
            daysOfWeek = days,
            lastTriggeredNightDate = o.strOrNull("last_night_date"),
            lastTriggeredMorningDate = o.strOrNull("last_morning_date"),
        )
    }

    fun encodeExtraTime(extra: ExtraTimeState): JsonObject = buildJsonObject {
        put("date", JsonPrimitive(extra.date))
        put("bonuses", JsonObject(extra.bonusMinutesByTarget.mapValues { JsonPrimitive(it.value) }))
    }

    fun decodeExtraTime(el: JsonElement?): ExtraTimeState {
        val o = el as? JsonObject ?: return ExtraTimeState()
        val date = o.strOrNull("date") ?: ""
        val bonusesObj = o["bonuses"] as? JsonObject ?: return ExtraTimeState(date)
        val bonuses = linkedMapOf<String, Int>()
        for ((k, v) in bonusesObj) {
            val mins = v.jsonPrimitive.intOrNull ?: continue
            if (mins > 0) bonuses[k] = mins
        }
        return ExtraTimeState(date = date, bonusMinutesByTarget = bonuses)
    }

    private fun JsonObject.strOrNull(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }
}
