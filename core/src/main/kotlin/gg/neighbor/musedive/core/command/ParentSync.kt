// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import kotlinx.serialization.json.Json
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

/** Shared daily usage and limit for one child app group (Games or Social). */
data class ChildGroupUsage(
    val limitMinutes: Int?,
    val usedSeconds: Int,
)

/** One installed app on the child device as viewed from Parent Mode. */
data class ChildAppEntry(
    val packageName: String,
    val label: String,
    val group: AppGroup,
    val detectedGroup: AppGroup,
    val mode: AppOverrideMode,
    val usedSeconds: Int,
    val limitMinutes: Int?,
    val locked: Boolean,
    val suspended: Boolean,
)

/** Latest synced state of the child's MuseDive app-lock engine. */
data class ChildSnapshot(
    val childName: String = "",
    val enabled: Boolean = true,
    val enforcement: String = "unknown",
    val embeddedServerState: String = "unknown",
    val deviceAdminActive: Boolean = false,
    val ownerPinSet: Boolean = false,
    val hideFromRecents: Boolean = true,
    val date: String = "",
    val currentApp: String? = null,
    val currentAppLabel: String? = null,
    val adbStartCommand: String? = null,
    val gamesGroup: ChildGroupUsage = ChildGroupUsage(AppLockPolicy.DEFAULT_GAMES_LIMIT_MIN, 0),
    val socialGroup: ChildGroupUsage = ChildGroupUsage(AppLockPolicy.DEFAULT_SOCIAL_LIMIT_MIN, 0),
    val suspendedPackages: List<String> = emptyList(),
    val overlayBlockedPackages: List<String> = emptyList(),
    val pendingUnsuspend: List<String> = emptyList(),
    val alerts: List<AppLockAlert> = emptyList(),
    val apps: List<ChildAppEntry> = emptyList(),
    val syncedAtMs: Long = 0L,
    val lockAll: LockAllState = LockAllState(),
    val schedule: LockSchedule = LockSchedule(),
    val extraTime: ExtraTimeState = ExtraTimeState(),
    val lastSeenMs: Long = 0L,
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val batteryOptIgnored: Boolean? = null,
    val wifiLockHeld: Boolean? = null,
    val usageSource: String = "unknown",
)

/** Latest front-screen JPEG frame captured from the child device. */
data class ChildScreenFrame(
    val jpegBase64: String,
    val width: Int,
    val height: Int,
    val currentApp: String?,
    val capturedAtMs: Long,
)

/** Optional parent-mode sync handler attached to [PhoneActions] for `phone.parent_sync` and `device.health`. */
interface ParentSyncActions {
    suspend fun handleParentSync(params: JsonObject): JsonObject
    fun parentSyncHealthJson(): JsonObject?
}

/**
 * Encodes/decodes [ChildSnapshot] and extracts child snapshot/frame payloads whether Tofu sends them as
 * structured JSON objects, JSON-encoded strings inside `phone.parent_sync`, or a JSON block in a relay reply.
 */
object ParentSyncJson {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseElementOrString(el: JsonElement?): JsonElement? = when (el) {
        null, is JsonNull -> null
        is JsonObject, is JsonArray -> el
        is JsonPrimitive -> {
            if (!el.isString) el
            else runCatching { json.parseToJsonElement(el.content.trim()) }.getOrNull()
        }
    }

    fun decodeSnapshot(
        statusObj: JsonObject?,
        appsEl: JsonElement?,
        childNameFallback: String = "",
        syncedAtMs: Long = 0L,
    ): ChildSnapshot? {
        if (statusObj == null && appsEl == null) return null
        val s = (statusObj?.get("payload") as? JsonObject) ?: statusObj ?: JsonObject(emptyMap())
        val groupsObj = s["groups"] as? JsonObject
        val gamesObj = groupsObj?.get("games") as? JsonObject
        val socialObj = groupsObj?.get("social") as? JsonObject

        val appsArray: JsonArray? = when (val resolved = appsEl ?: s["apps"]) {
            is JsonArray -> resolved
            is JsonObject -> resolved["apps"] as? JsonArray
            else -> null
        }
        val apps = appsArray?.mapNotNull(::decodeAppEntry).orEmpty()

        val currentApp = s.strOrNull("current_app")
        val currentAppLabel = s.strOrNull("current_app_label")
            ?: currentApp?.let { pkg -> apps.firstOrNull { it.packageName == pkg }?.label }
        val rawSynced = s["synced_at_ms"]?.jsonPrimitive?.longOrNull
        val resolvedSynced = if (rawSynced != null) ChildPresencePolicy.normalizeEpochMs(rawSynced) else syncedAtMs
        val rawLastSeen = s["last_seen_ms"]?.jsonPrimitive?.longOrNull
        val resolvedLastSeen = if (rawLastSeen != null) ChildPresencePolicy.normalizeEpochMs(rawLastSeen) else resolvedSynced

        return ChildSnapshot(
            childName = s.strOrNull("child_name") ?: childNameFallback,
            enabled = s["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
            enforcement = s.strOrNull("enforcement") ?: "unknown",
            embeddedServerState = s.strOrNull("embedded_server_state") ?: "unknown",
            deviceAdminActive = s["device_admin_active"]?.jsonPrimitive?.booleanOrNull ?: false,
            ownerPinSet = s["owner_pin_set"]?.jsonPrimitive?.booleanOrNull ?: false,
            hideFromRecents = s["hide_from_recents"]?.jsonPrimitive?.booleanOrNull ?: true,
            date = s.strOrNull("date") ?: "",
            currentApp = currentApp,
            currentAppLabel = currentAppLabel,
            adbStartCommand = s.strOrNull("adb_start_command"),
            gamesGroup = ChildGroupUsage(
                limitMinutes = gamesObj?.intOrNull("limit_min"),
                usedSeconds = gamesObj?.intOrNull("used_sec") ?: 0,
            ),
            socialGroup = ChildGroupUsage(
                limitMinutes = socialObj?.intOrNull("limit_min"),
                usedSeconds = socialObj?.intOrNull("used_sec") ?: 0,
            ),
            suspendedPackages = s.strList("suspended_packages"),
            overlayBlockedPackages = s.strList("overlay_blocked_packages"),
            pendingUnsuspend = s.strList("pending_unsuspend"),
            alerts = AppLockJson.decodeAlerts(s["alerts"]),
            apps = apps,
            syncedAtMs = resolvedSynced,
            lockAll = LockAllJson.decodeLockAllState(s["lock_all"]),
            schedule = LockAllJson.decodeSchedule(s["schedule"]),
            extraTime = LockAllJson.decodeExtraTime(s["extra_time"]),
            lastSeenMs = resolvedLastSeen,
            batteryPct = s.intOrNull("battery_pct"),
            charging = s["charging"]?.jsonPrimitive?.booleanOrNull,
            batteryOptIgnored = s["battery_opt_ignored"]?.jsonPrimitive?.booleanOrNull,
            wifiLockHeld = s["wifi_lock_held"]?.jsonPrimitive?.booleanOrNull,
            usageSource = s.strOrNull("usage_source") ?: "unknown",
        )
    }

    fun encodeSnapshot(snap: ChildSnapshot): JsonObject = buildJsonObject {
        put("child_name", JsonPrimitive(snap.childName))
        put("enabled", JsonPrimitive(snap.enabled))
        put("enforcement", JsonPrimitive(snap.enforcement))
        put("embedded_server_state", JsonPrimitive(snap.embeddedServerState))
        put("device_admin_active", JsonPrimitive(snap.deviceAdminActive))
        put("owner_pin_set", JsonPrimitive(snap.ownerPinSet))
        put("hide_from_recents", JsonPrimitive(snap.hideFromRecents))
        put("date", JsonPrimitive(snap.date))
        put("current_app", snap.currentApp?.let(::JsonPrimitive) ?: JsonNull)
        put("current_app_label", snap.currentAppLabel?.let(::JsonPrimitive) ?: JsonNull)
        put("adb_start_command", snap.adbStartCommand?.let(::JsonPrimitive) ?: JsonNull)
        put("synced_at_ms", JsonPrimitive(snap.syncedAtMs))
        put("last_seen_ms", JsonPrimitive(snap.lastSeenMs))
        snap.batteryPct?.let { put("battery_pct", JsonPrimitive(it)) }
        snap.charging?.let { put("charging", JsonPrimitive(it)) }
        snap.batteryOptIgnored?.let { put("battery_opt_ignored", JsonPrimitive(it)) }
        snap.wifiLockHeld?.let { put("wifi_lock_held", JsonPrimitive(it)) }
        put("usage_source", JsonPrimitive(snap.usageSource))
        put("lock_all", LockAllJson.encodeLockAllState(snap.lockAll, includeSnapshot = false))
        put("schedule", LockAllJson.encodeSchedule(snap.schedule))
        put("extra_time", LockAllJson.encodeExtraTime(snap.extraTime))
        put("groups", buildJsonObject {
            put("games", buildJsonObject {
                put("limit_min", snap.gamesGroup.limitMinutes?.let(::JsonPrimitive) ?: JsonNull)
                put("used_sec", JsonPrimitive(snap.gamesGroup.usedSeconds))
            })
            put("social", buildJsonObject {
                put("limit_min", snap.socialGroup.limitMinutes?.let(::JsonPrimitive) ?: JsonNull)
                put("used_sec", JsonPrimitive(snap.socialGroup.usedSeconds))
            })
        })
        put("suspended_packages", JsonArray(snap.suspendedPackages.map(::JsonPrimitive)))
        put("overlay_blocked_packages", JsonArray(snap.overlayBlockedPackages.map(::JsonPrimitive)))
        put("pending_unsuspend", JsonArray(snap.pendingUnsuspend.map(::JsonPrimitive)))
        put("alerts", AppLockJson.encodeAlerts(snap.alerts))
        put("apps", JsonArray(snap.apps.map(::encodeAppEntry)))
    }

    /** Fallback extractor when Tofu replies with a JSON object (fenced or inline) in chat text. */
    fun extractJsonObjectFromReply(text: String): JsonObject? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val fenced = Regex("```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```").find(trimmed)?.groupValues?.getOrNull(1)
        val candidate = fenced ?: run {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) trimmed.substring(start, end + 1) else null
        } ?: return null
        return runCatching { json.parseToJsonElement(candidate).jsonObject }.getOrNull()
    }

    private fun decodeAppEntry(el: JsonElement): ChildAppEntry? {
        val o = el as? JsonObject ?: return null
        val pkg = o.strOrNull("package") ?: return null
        val label = o.strOrNull("label") ?: pkg
        val group = AppGroup.parse(o.strOrNull("group")) ?: AppGroup.UNGROUPED
        val detected = AppGroup.parse(o.strOrNull("detected_group")) ?: group
        val mode = AppOverrideMode.parse(o.strOrNull("mode"))
        return ChildAppEntry(
            packageName = pkg,
            label = label,
            group = group,
            detectedGroup = detected,
            mode = mode,
            usedSeconds = o.intOrNull("used_sec") ?: 0,
            limitMinutes = o.intOrNull("limit_min"),
            locked = o["locked"]?.jsonPrimitive?.booleanOrNull ?: false,
            suspended = o["suspended"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    private fun encodeAppEntry(app: ChildAppEntry): JsonObject = buildJsonObject {
        put("package", JsonPrimitive(app.packageName))
        put("label", JsonPrimitive(app.label))
        put("group", JsonPrimitive(app.group.wire))
        put("detected_group", JsonPrimitive(app.detectedGroup.wire))
        put("mode", JsonPrimitive(app.mode.wire))
        put("used_sec", JsonPrimitive(app.usedSeconds))
        put("limit_min", app.limitMinutes?.let(::JsonPrimitive) ?: JsonNull)
        put("locked", JsonPrimitive(app.locked))
        put("suspended", JsonPrimitive(app.suspended))
    }

    private fun JsonObject.strOrNull(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.intOrNull(key: String): Int? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.intOrNull
    }

    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
}

/** Concise machine-oriented relay prompts sent from Parent Mode through Tofu/Muse to the child MuseDive device. */
object ParentRelayPrompt {
    fun refreshSnapshot(reqId: String, childTarget: String): String {
        val target = childTarget.trim().ifEmpty { "the child Android phone" }
        return "[MUSEDIVE_PARENT_SYNC req=$reqId target=$target] " +
            "Call phone.app_lock with {\"action\":\"snapshot\"} on $target. " +
            "Then push the JSON payload back to THIS parent device using " +
            "phone.parent_sync(action=\"push_snapshot\", req_id=\"$reqId\", child_name=\"$target\", status_json=<snapshot JSON string>). " +
            "Reply with OK only."
    }

    fun captureFrontScreen(reqId: String, childTarget: String, quality: Double = 0.55): String {
        val target = childTarget.trim().ifEmpty { "the child Android phone" }
        return "[MUSEDIVE_PARENT_SYNC req=$reqId target=$target] " +
            "Call camera.capture with {\"display\":\"front\",\"quality\":$quality} on $target. " +
            "Then push the image back to THIS parent device using " +
            "phone.parent_sync(action=\"push_frame\", req_id=\"$reqId\", child_name=\"$target\", jpeg_base64=<data_base64>, width=<width>, height=<height>). " +
            "Reply with OK only."
    }

    fun appLockAction(reqId: String, childTarget: String, params: JsonObject): String {
        val target = childTarget.trim().ifEmpty { "the child Android phone" }
        return "[MUSEDIVE_PARENT_SYNC req=$reqId target=$target] " +
            "First call phone.app_lock with $params on $target. " +
            "Then call phone.app_lock with {\"action\":\"snapshot\"} on $target and push the updated snapshot back to THIS parent device using " +
            "phone.parent_sync(action=\"push_snapshot\", req_id=\"$reqId\", child_name=\"$target\", status_json=<snapshot JSON string>). " +
            "Reply with OK only."
    }
}
