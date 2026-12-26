// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.parent

import android.app.NotificationManager
import android.content.Context
import gg.neighbor.musedive.core.command.ActionResults.Companion.fail
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockAlert
import gg.neighbor.musedive.core.command.ChildScreenFrame
import gg.neighbor.musedive.core.command.ChildSnapshot
import gg.neighbor.musedive.core.command.ParentRelayPrompt
import gg.neighbor.musedive.core.command.ParentSyncActions
import gg.neighbor.musedive.core.command.ParentSyncJson
import gg.neighbor.musedive.core.link.LinkResult
import gg.neighbor.musedive.core.link.ParentRelayTurn
import gg.neighbor.musedive.cue.Notifications
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Owner-side Parent Mode controller:
 * - Receives child snapshots, front-screen JPEG frames, and tamper/server-down alerts from Tofu via `phone.parent_sync`.
 * - Sends concise relay prompts through the live Muse session (`ParentRelayTurn`) whenever the owner refreshes,
 *   captures a front screen frame / live view, or edits child app/group lock rules.
 */
class ParentSyncController(context: Context) : ParentSyncActions {
    private val app = context.applicationContext
    private val museApp by lazy { app.museDive }
    private val prefs by lazy { museApp.prefs }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val satisfiedReqs = ConcurrentHashMap.newKeySet<String>()

    private val _snapshot = MutableStateFlow<ChildSnapshot?>(null)
    val snapshot: StateFlow<ChildSnapshot?> = _snapshot.asStateFlow()

    private val _frame = MutableStateFlow<ChildScreenFrame?>(null)
    val frame: StateFlow<ChildScreenFrame?> = _frame.asStateFlow()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val _liveView = MutableStateFlow(false)
    val liveView: StateFlow<Boolean> = _liveView.asStateFlow()

    private val _statusNote = MutableStateFlow<String?>(null)
    val statusNote: StateFlow<String?> = _statusNote.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _unreadAlerts = MutableStateFlow(0)
    val unreadAlerts: StateFlow<Int> = _unreadAlerts.asStateFlow()

    private var liveViewJob: Job? = null

    init {
        runCatching {
            val cached = prefs.loadParentSnapshotJson()
            if (!cached.isNullOrBlank()) {
                val obj = Json.parseToJsonElement(cached).jsonObject
                _snapshot.value = ParentSyncJson.decodeSnapshot(obj, null)
            }
        }
    }

    override suspend fun handleParentSync(params: JsonObject): JsonObject {
        val action = params["action"]?.jsonPrimitive?.content?.trim()?.lowercase()
            ?: return fail("phone.parent_sync requires action")
        return when (action) {
            "status" -> LinkResult.ok(parentSyncHealthJson())
            "push_snapshot" -> handlePushSnapshot(params)
            "push_frame" -> handlePushFrame(params)
            "push_alert" -> handlePushAlert(params)
            else -> fail("unknown parent_sync action: $action")
        }
    }

    override fun parentSyncHealthJson(): JsonObject = buildJsonObject {
        put("parent_mode", JsonPrimitive(prefs.parentMode.value))
        put("target_child", JsonPrimitive(prefs.parentChildLabel.value))
        put("last_synced_ms", JsonPrimitive(_snapshot.value?.syncedAtMs ?: 0L))
        put("has_frame", JsonPrimitive(_frame.value != null))
        put("unread_alerts", JsonPrimitive(_unreadAlerts.value))
    }

    fun markAlertsRead() {
        _unreadAlerts.value = 0
    }

    fun refreshSnapshot() {
        val reqId = nextReqId()
        val prompt = ParentRelayPrompt.refreshSnapshot(reqId, prefs.parentChildLabel.value)
        launchRelay(reqId, prompt, label = "Refreshing child status…", parseAsFrame = false)
    }

    fun captureFrontFrame() {
        val reqId = nextReqId()
        val prompt = ParentRelayPrompt.captureFrontScreen(reqId, prefs.parentChildLabel.value, quality = 0.55)
        launchRelay(reqId, prompt, label = "Capturing front screen…", parseAsFrame = true)
    }

    fun setLiveView(enabled: Boolean) {
        if (!enabled) {
            liveViewJob?.cancel()
            liveViewJob = null
            _liveView.value = false
            return
        }
        if (liveViewJob?.isActive == true) return
        _liveView.value = true
        liveViewJob = scope.launch {
            while (isActive && _liveView.value) {
                val reqId = nextReqId()
                val prompt = ParentRelayPrompt.captureFrontScreen(reqId, prefs.parentChildLabel.value, quality = 0.45)
                runRelayOnce(reqId, prompt, label = "Live view updating…", parseAsFrame = true)
                delay(LIVE_VIEW_INTERVAL_MS)
            }
        }
    }

    fun blockApp(pkg: String) = sendAppLockMutation(
        label = "Blocking $pkg…",
        params = buildJsonObject {
            put("action", JsonPrimitive("block"))
            put("package", JsonPrimitive(pkg))
        },
    )

    fun unblockApp(pkg: String, durationMin: Int? = null) = sendAppLockMutation(
        label = if (durationMin != null) "Unlocking $pkg for ${durationMin}m…" else "Unblocking $pkg…",
        params = buildJsonObject {
            put("action", JsonPrimitive("unblock"))
            put("package", JsonPrimitive(pkg))
            durationMin?.let { put("duration_min", JsonPrimitive(it)) }
        },
    )

    fun setAppLimit(pkg: String, minutes: Int) = sendAppLockMutation(
        label = "Setting $pkg limit to ${minutes}m/day…",
        params = buildJsonObject {
            put("action", JsonPrimitive("set_limit"))
            put("package", JsonPrimitive(pkg))
            put("minutes", JsonPrimitive(minutes))
        },
    )

    fun setAppUnlimited(pkg: String) = sendAppLockMutation(
        label = "Setting $pkg unlimited…",
        params = buildJsonObject {
            put("action", JsonPrimitive("set_unlimited"))
            put("package", JsonPrimitive(pkg))
        },
    )

    fun moveAppGroup(pkg: String, group: AppGroup) = sendAppLockMutation(
        label = "Moving $pkg to ${group.wire}…",
        params = buildJsonObject {
            put("action", JsonPrimitive("move_group"))
            put("package", JsonPrimitive(pkg))
            put("group", JsonPrimitive(group.wire))
        },
    )

    fun setGroupLimit(group: AppGroup, minutes: Int?) = sendAppLockMutation(
        label = "Updating ${group.wire} shared limit…",
        params = buildJsonObject {
            put("action", JsonPrimitive("set_group_limit"))
            put("group", JsonPrimitive(group.wire))
            put("minutes", JsonPrimitive(minutes ?: -1))
        },
    )

    fun setChildLockEnabled(enabled: Boolean) = sendAppLockMutation(
        label = if (enabled) "Enabling child app lock…" else "Pausing child app lock…",
        params = buildJsonObject {
            put("action", JsonPrimitive("set_enabled"))
            put("enabled", JsonPrimitive(enabled))
        },
    )

    fun setChildPin(pin: String) = sendAppLockMutation(
        label = "Updating child Owner PIN…",
        params = buildJsonObject {
            put("action", JsonPrimitive("set_pin"))
            put("pin", JsonPrimitive(pin))
        },
    )

    fun resetTodayUsage(pkg: String? = null) = sendAppLockMutation(
        label = "Resetting today's usage…",
        params = buildJsonObject {
            put("action", JsonPrimitive("reset_usage"))
            if (pkg == null) put("all", JsonPrimitive(true)) else put("package", JsonPrimitive(pkg))
        },
    )

    fun clearChildAlerts() = sendAppLockMutation(
        label = "Clearing child alerts…",
        params = buildJsonObject {
            put("action", JsonPrimitive("clear_alerts"))
        },
    )

    private fun sendAppLockMutation(label: String, params: JsonObject) {
        val reqId = nextReqId()
        val prompt = ParentRelayPrompt.appLockAction(reqId, prefs.parentChildLabel.value, params)
        launchRelay(reqId, prompt, label = label, parseAsFrame = false)
    }

    private fun launchRelay(reqId: String, prompt: String, label: String, parseAsFrame: Boolean) {
        scope.launch { runRelayOnce(reqId, prompt, label, parseAsFrame) }
    }

    private suspend fun runRelayOnce(reqId: String, prompt: String, label: String, parseAsFrame: Boolean) {
        val svc = MuseLinkService.instance
        if (svc == null) {
            _error.value = "Press Start on the home screen first to connect to Muse."
            return
        }
        _syncing.value = true
        _error.value = null
        _statusNote.value = label
        try {
            val outcome = svc.sendParentRelay(
                chatId = PARENT_RELAY_CHAT_UUID,
                message = prompt,
                isSatisfied = { reqId in satisfiedReqs },
                onReply = { replyText -> tryFallbackFromReply(reqId, replyText, parseAsFrame) },
            )
            when (outcome) {
                is ParentRelayTurn.Outcome.Completed -> {
                    if (reqId in satisfiedReqs) {
                        _statusNote.value = "Synced"
                        _error.value = null
                    } else if (outcome.replies.isNotEmpty()) {
                        outcome.replies.forEach { tryFallbackFromReply(reqId, it, parseAsFrame) }
                        if (reqId !in satisfiedReqs) {
                            _statusNote.value = outcome.replies.last().take(120)
                        } else {
                            _statusNote.value = "Synced"
                        }
                    } else {
                        _error.value = "No response from Tofu yet. Make sure both phones are connected."
                    }
                }
                is ParentRelayTurn.Outcome.Failed -> {
                    _error.value = when (outcome.reason) {
                        "not_connected", "session_not_ready" -> "Not connected to Muse yet. Wait for Connected and retry."
                        else -> "Sync failed (${outcome.reason})"
                    }
                }
            }
        } finally {
            satisfiedReqs.remove(reqId)
            _syncing.value = false
        }
    }

    private fun handlePushSnapshot(params: JsonObject): JsonObject {
        val now = System.currentTimeMillis()
        val reqId = params["req_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val childName = params["child_name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: prefs.parentChildLabel.value
        val statusEl = ParentSyncJson.parseElementOrString(params["status_json"] ?: params["status"])
        val appsEl = ParentSyncJson.parseElementOrString(params["apps_json"] ?: params["apps"])
        val statusObj = statusEl as? JsonObject
        val decoded = ParentSyncJson.decodeSnapshot(statusObj, appsEl, childNameFallback = childName, syncedAtMs = now)
            ?: return fail("push_snapshot requires status_json/status or apps_json/apps")

        // Preserve previously synced apps if this push only carried status without an apps array.
        val prev = _snapshot.value
        val merged = if (decoded.apps.isEmpty() && prev != null && prev.apps.isNotEmpty()) {
            decoded.copy(apps = prev.apps)
        } else {
            decoded
        }
        applySnapshot(merged, reqId)
        return LinkResult.ok(buildJsonObject {
            put("received", JsonPrimitive(true))
            put("apps_count", JsonPrimitive(merged.apps.size))
            put("alerts_count", JsonPrimitive(merged.alerts.size))
        })
    }

    private fun handlePushFrame(params: JsonObject): JsonObject {
        val b64 = params["jpeg_base64"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: params["data_base64"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return fail("push_frame requires jpeg_base64")
        val reqId = params["req_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val width = params["width"]?.jsonPrimitive?.intOrNull ?: 0
        val height = params["height"]?.jsonPrimitive?.intOrNull ?: 0
        val currentApp = params["current_app"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: _snapshot.value?.currentApp
        _frame.value = ChildScreenFrame(
            jpegBase64 = b64,
            width = width,
            height = height,
            currentApp = currentApp,
            capturedAtMs = System.currentTimeMillis(),
        )
        reqId?.let { satisfiedReqs += it }
        _error.value = null
        return LinkResult.ok(buildJsonObject { put("received", JsonPrimitive(true)) })
    }

    private fun handlePushAlert(params: JsonObject): JsonObject {
        val code = params["code"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return fail("push_alert requires code")
        val message = params["message"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: code
        val epochMs = params["epoch_ms"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        val childName = params["child_name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: prefs.parentChildLabel.value
        val alert = AppLockAlert(code, message, epochMs)

        val current = _snapshot.value ?: ChildSnapshot(childName = childName, syncedAtMs = System.currentTimeMillis())
        val updatedAlerts = (current.alerts + alert).takeLast(30)
        val updated = current.copy(alerts = updatedAlerts, syncedAtMs = System.currentTimeMillis())
        _snapshot.value = updated
        prefs.saveParentSnapshotJson(ParentSyncJson.encodeSnapshot(updated).toString())
        notifyIfNewAlerts(childName, listOf(alert))
        return LinkResult.ok(buildJsonObject { put("notified", JsonPrimitive(true)) })
    }

    private fun applySnapshot(snapshot: ChildSnapshot, reqId: String?) {
        _snapshot.value = snapshot
        prefs.saveParentSnapshotJson(ParentSyncJson.encodeSnapshot(snapshot).toString())
        reqId?.let { satisfiedReqs += it }
        _error.value = null
        notifyIfNewAlerts(snapshot.childName.ifBlank { prefs.parentChildLabel.value }, snapshot.alerts)
    }

    private fun tryFallbackFromReply(reqId: String, replyText: String, parseAsFrame: Boolean) {
        if (reqId in satisfiedReqs) return
        val obj = ParentSyncJson.extractJsonObjectFromReply(replyText) ?: return
        if (parseAsFrame) {
            val b64 = obj["jpeg_base64"]?.jsonPrimitive?.content ?: obj["data_base64"]?.jsonPrimitive?.content
            if (!b64.isNullOrBlank()) {
                _frame.value = ChildScreenFrame(
                    jpegBase64 = b64,
                    width = obj["width"]?.jsonPrimitive?.intOrNull ?: 0,
                    height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0,
                    currentApp = obj["current_app"]?.jsonPrimitive?.content ?: _snapshot.value?.currentApp,
                    capturedAtMs = System.currentTimeMillis(),
                )
                satisfiedReqs += reqId
            }
            return
        }
        val decoded = ParentSyncJson.decodeSnapshot(
            statusObj = obj,
            appsEl = obj["apps"],
            childNameFallback = prefs.parentChildLabel.value,
            syncedAtMs = System.currentTimeMillis(),
        ) ?: return
        val prev = _snapshot.value
        val merged = if (decoded.apps.isEmpty() && prev != null && prev.apps.isNotEmpty()) {
            decoded.copy(apps = prev.apps)
        } else {
            decoded
        }
        applySnapshot(merged, reqId)
    }

    private fun notifyIfNewAlerts(childName: String, alerts: List<AppLockAlert>) {
        if (alerts.isEmpty()) return
        val lastSeen = prefs.loadParentLastAlertMs()
        val newer = alerts.filter { it.epochMs > lastSeen }
        if (newer.isEmpty()) return
        val newestMs = newer.maxOf { it.epochMs }
        prefs.saveParentLastAlertMs(newestMs)
        _unreadAlerts.value += newer.size
        val latest = newer.last()
        runCatching {
            val nm = app.getSystemService(NotificationManager::class.java)
            nm?.notify(
                Notifications.ID_PARENT_ALERT,
                Notifications.parentAlert(app, "Alert: $childName", "${latest.code} — ${latest.message}"),
            )
        }
    }

    private fun nextReqId(): String = UUID.randomUUID().toString().substring(0, 8)

    companion object {
        private val PARENT_RELAY_CHAT_UUID: UUID = UUID.fromString("4d757365-5061-4265-8e74-53796e630001")
        private const val LIVE_VIEW_INTERVAL_MS = 5_000L
    }
}
