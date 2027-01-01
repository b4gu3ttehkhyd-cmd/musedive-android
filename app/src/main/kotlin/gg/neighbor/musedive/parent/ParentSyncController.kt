// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.parent

import android.app.NotificationManager
import android.content.Context
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockAlert
import gg.neighbor.musedive.core.command.ChildScreenFrame
import gg.neighbor.musedive.core.command.ChildSnapshot
import gg.neighbor.musedive.core.command.CommandKind
import gg.neighbor.musedive.core.command.LockAllMode
import gg.neighbor.musedive.core.command.LockSchedule
import gg.neighbor.musedive.core.command.OfflineCommandQueue
import gg.neighbor.musedive.core.command.ParentRelayPrompt
import gg.neighbor.musedive.core.command.ParentSyncActions
import gg.neighbor.musedive.core.command.ParentSyncJson
import gg.neighbor.musedive.core.command.PendingChildCommand
import gg.neighbor.musedive.core.command.QueueItemStatus
import gg.neighbor.musedive.core.link.LinkResult
import gg.neighbor.musedive.core.link.ParentRelayTurn
import gg.neighbor.musedive.cue.Notifications
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Owner-side Parent Mode controller:
 * - Receives child snapshots, front-screen JPEG frames, online presence heartbeats, and tamper alerts via `phone.parent_sync`.
 * - Maintains a durable offline outbound command queue (Lock-All, Unlock-to-Normal, Extra Time, Night-Lock/Morning-Unlock,
 *   Schedule updates, and rule mutations) with per-kind expiry, supersede rules, backoff retries, and immediate reconnect flush.
 * - Never triggers local locking on the Parent device.
 */
class ParentSyncController(context: Context) : ParentSyncActions {
    private val app = context.applicationContext
    private val museApp by lazy { app.museDive }
    private val prefs by lazy { museApp.prefs }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val satisfiedReqs = ConcurrentHashMap.newKeySet<String>()
    private val queueLock = Any()
    private val flushingQueue = AtomicBoolean(false)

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

    private val _pendingCommands = MutableStateFlow<List<PendingChildCommand>>(emptyList())
    val pendingCommands: StateFlow<List<PendingChildCommand>> = _pendingCommands.asStateFlow()

    private val _childLastSeenMs = MutableStateFlow(0L)
    val childLastSeenMs: StateFlow<Long> = _childLastSeenMs.asStateFlow()

    private var liveViewJob: Job? = null
    private var retryLoopJob: Job? = null

    init {
        runCatching {
            val cached = prefs.loadParentSnapshotJson()
            if (!cached.isNullOrBlank()) {
                val obj = Json.parseToJsonElement(cached).jsonObject
                _snapshot.value = ParentSyncJson.decodeSnapshot(obj, null)
            }
        }
        runCatching {
            val savedSeen = prefs.loadParentChildLastSeenMs()
            val snapSeen = _snapshot.value?.lastSeenMs ?: _snapshot.value?.syncedAtMs ?: 0L
            _childLastSeenMs.value = maxOf(savedSeen, snapSeen)
        }
        runCatching {
            val rawQueue = prefs.loadParentPendingQueueJson()
            if (!rawQueue.isNullOrBlank()) {
                val loaded = OfflineCommandQueue.decode(Json.parseToJsonElement(rawQueue))
                val swept = OfflineCommandQueue.sweepExpired(loaded, System.currentTimeMillis())
                _pendingCommands.value = swept
                persistQueueLocked(swept)
                if (swept.any { it.status == QueueItemStatus.PENDING }) {
                    ensureRetryLoop()
                }
            }
        }
    }

    override suspend fun handleParentSync(params: JsonObject): JsonObject {
        val action = params["action"]?.jsonPrimitive?.content?.trim()?.lowercase()
            ?: return LinkResult.error("phone.parent_sync requires action")
        return when (action) {
            "status" -> LinkResult.ok(parentSyncHealthJson())
            "push_snapshot" -> handlePushSnapshot(params)
            "push_frame" -> handlePushFrame(params)
            "push_alert" -> handlePushAlert(params)
            "child_online" -> handleChildOnline(params)
            else -> LinkResult.error("unknown parent_sync action: $action")
        }
    }

    override fun parentSyncHealthJson(): JsonObject = buildJsonObject {
        val queue = _pendingCommands.value
        put("parent_mode", JsonPrimitive(prefs.parentMode.value))
        put("target_child", JsonPrimitive(prefs.parentChildLabel.value))
        put("last_synced_ms", JsonPrimitive(_snapshot.value?.syncedAtMs ?: 0L))
        put("child_last_seen_ms", JsonPrimitive(_childLastSeenMs.value))
        put("pending_commands_count", JsonPrimitive(queue.count { it.status.isActive }))
        put("has_frame", JsonPrimitive(_frame.value != null))
        put("unread_alerts", JsonPrimitive(_unreadAlerts.value))
    }

    fun markAlertsRead() {
        _unreadAlerts.value = 0
    }

    fun onParentLinkConnected() {
        if (!prefs.parentMode.value) return
        sweepExpiredNow()
        if (_pendingCommands.value.any { it.status == QueueItemStatus.PENDING }) {
            flushPendingCommandsAsync()
        }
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

    /** Queues and immediately attempts one-pass Lock-All (all or except_camera_gallery) with 6h expiry. */
    fun lockAll(mode: LockAllMode, source: String = "manual") {
        val resolved = if (mode == LockAllMode.NONE) LockAllMode.ALL else mode
        val kind = if (source == "schedule") CommandKind.NIGHT_LOCK else CommandKind.LOCK_ALL
        val label = when {
            source == "schedule" -> "Night Lock (${if (resolved == LockAllMode.EXCEPT_CAMERA_GALLERY) "except Camera + Gallery" else "all"})"
            resolved == LockAllMode.EXCEPT_CAMERA_GALLERY -> "Lock all except Camera + Gallery"
            else -> "Lock all now"
        }
        enqueueAndFlush(kind = kind, label = label) { reqId, expiresAtMs ->
            buildJsonObject {
                put("action", JsonPrimitive("lock_all"))
                put("mode", JsonPrimitive(resolved.wire))
                put("request_id", JsonPrimitive(reqId))
                put("expires_at_ms", JsonPrimitive(expiresAtMs))
                put("source", JsonPrimitive(source))
            }
        }
    }

    /** Queues and immediately attempts Unlock-to-Normal (restores exact pre-lock caps, keeps stores locked) with 6h expiry. */
    fun restoreNormal(source: String = "manual") {
        val kind = if (source == "schedule") CommandKind.MORNING_UNLOCK else CommandKind.RESTORE_NORMAL
        val label = if (source == "schedule") "Morning Unlock to normal" else "Unlock to normal"
        enqueueAndFlush(kind = kind, label = label) { reqId, expiresAtMs ->
            buildJsonObject {
                put("action", JsonPrimitive("restore_normal"))
                put("request_id", JsonPrimitive(reqId))
                put("expires_at_ms", JsonPrimitive(expiresAtMs))
                put("source", JsonPrimitive(source))
            }
        }
    }

    /** Grants today-only extra time (never mutates permanent daily caps); queued with min(4h, end-of-day) expiry. */
    fun grantExtraTime(targetKey: String, targetLabel: String, minutes: Int, durationMin: Int? = null) {
        val mins = minutes.coerceIn(1, 240)
        enqueueAndFlush(
            kind = CommandKind.EXTRA_TIME,
            label = "+${mins}m extra time for $targetLabel (today only)",
        ) { reqId, expiresAtMs ->
            buildJsonObject {
                put("action", JsonPrimitive("grant_extra_time"))
                put("target", JsonPrimitive(targetKey))
                put("minutes", JsonPrimitive(mins))
                durationMin?.let { put("duration_min", JsonPrimitive(it)) }
                put("request_id", JsonPrimitive(reqId))
                put("expires_at_ms", JsonPrimitive(expiresAtMs))
            }
        }
    }

    /** Queues daily night-lock / morning-unlock schedule update (default 23:30–06:00) with 24h expiry. */
    fun setLockSchedule(schedule: LockSchedule) {
        val summary = if (schedule.enabled) {
            "Schedule ${schedule.nightLockTime}–${schedule.morningUnlockTime} (${schedule.nightLockMode.wire})"
        } else {
            "Disable night-lock schedule"
        }
        enqueueAndFlush(kind = CommandKind.SET_SCHEDULE, label = summary) { reqId, expiresAtMs ->
            buildJsonObject {
                put("action", JsonPrimitive("set_schedule"))
                put("enabled", JsonPrimitive(schedule.enabled))
                put("night_lock_time", JsonPrimitive(schedule.nightLockTime))
                put("morning_unlock_time", JsonPrimitive(schedule.morningUnlockTime))
                put("mode", JsonPrimitive(schedule.nightLockMode.wire))
                put("days", JsonPrimitive(schedule.daysOfWeek.sorted().joinToString(",")))
                put("request_id", JsonPrimitive(reqId))
                put("expires_at_ms", JsonPrimitive(expiresAtMs))
            }
        }
    }

    fun retryPendingCommands() {
        sweepExpiredNow()
        flushPendingCommandsAsync()
    }

    fun cancelPendingCommand(id: String) {
        synchronized(queueLock) {
            val next = OfflineCommandQueue.cancel(_pendingCommands.value, id)
            _pendingCommands.value = next
            persistQueueLocked(next)
        }
    }

    fun clearFinishedQueueItems() {
        synchronized(queueLock) {
            val next = OfflineCommandQueue.clearFinished(_pendingCommands.value)
            _pendingCommands.value = next
            persistQueueLocked(next)
        }
    }

    fun blockApp(pkg: String) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = "Block $pkg",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("block"))
            put("package", JsonPrimitive(pkg))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun unblockApp(pkg: String, durationMin: Int? = null) = enqueueAndFlush(
        kind = CommandKind.UNBLOCK,
        label = if (durationMin != null) "Unlock $pkg (+${durationMin}m)" else "Unblock $pkg",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("unblock"))
            put("package", JsonPrimitive(pkg))
            durationMin?.let { put("duration_min", JsonPrimitive(it)) }
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun setAppLimit(pkg: String, minutes: Int) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = "Limit $pkg to ${minutes}m/day",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("set_limit"))
            put("package", JsonPrimitive(pkg))
            put("minutes", JsonPrimitive(minutes))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun setAppUnlimited(pkg: String) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = "Set $pkg unlimited",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("set_unlimited"))
            put("package", JsonPrimitive(pkg))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun moveAppGroup(pkg: String, group: AppGroup) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = "Move $pkg to ${group.wire}",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("move_group"))
            put("package", JsonPrimitive(pkg))
            put("group", JsonPrimitive(group.wire))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun setGroupLimit(group: AppGroup, minutes: Int?) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = "Set ${group.wire} limit to ${minutes?.let { "${it}m" } ?: "unlimited"}",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("set_group_limit"))
            put("group", JsonPrimitive(group.wire))
            put("minutes", JsonPrimitive(minutes ?: -1))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun setChildLockEnabled(enabled: Boolean) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = if (enabled) "Enable child app lock" else "Pause child app lock",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("set_enabled"))
            put("enabled", JsonPrimitive(enabled))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun setChildPin(pin: String) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = "Update child Owner PIN",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("set_pin"))
            put("pin", JsonPrimitive(pin))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun resetTodayUsage(pkg: String? = null) = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = if (pkg == null) "Reset today's usage" else "Reset usage for $pkg",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("reset_usage"))
            if (pkg == null) put("all", JsonPrimitive(true)) else put("package", JsonPrimitive(pkg))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    fun clearChildAlerts() = enqueueAndFlush(
        kind = CommandKind.MUTATION,
        label = "Clear child alerts",
    ) { reqId, expiresAtMs ->
        buildJsonObject {
            put("action", JsonPrimitive("clear_alerts"))
            put("request_id", JsonPrimitive(reqId))
            put("expires_at_ms", JsonPrimitive(expiresAtMs))
        }
    }

    private fun enqueueAndFlush(
        kind: CommandKind,
        label: String,
        buildParams: (reqId: String, expiresAtMs: Long) -> JsonObject,
    ) {
        val now = System.currentTimeMillis()
        val reqId = nextReqId()
        val schedule = _snapshot.value?.schedule ?: LockSchedule()
        val expiresAtMs = OfflineCommandQueue.defaultExpiryMs(kind, now, schedule)
        val item = PendingChildCommand(
            id = reqId,
            kind = kind,
            label = label,
            params = buildParams(reqId, expiresAtMs),
            createdAtMs = now,
            expiresAtMs = expiresAtMs,
        )
        synchronized(queueLock) {
            val next = OfflineCommandQueue.enqueue(_pendingCommands.value, item, now)
            _pendingCommands.value = next
            persistQueueLocked(next)
        }
        _statusNote.value = "Queued: $label"
        _error.value = null
        ensureRetryLoop()
        flushPendingCommandsAsync()
    }

    fun flushPendingCommandsAsync() {
        if (!flushingQueue.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (isActive) {
                    val now = System.currentTimeMillis()
                    sweepExpiredNow()
                    val next = synchronized(queueLock) { OfflineCommandQueue.nextDeliverable(_pendingCommands.value, now) }
                        ?: break
                    val svc = MuseLinkService.instance
                    if (svc == null) {
                        _statusNote.value = "Queued (${next.label}) — connect Muse on Home screen to deliver."
                        break
                    }
                    synchronized(queueLock) {
                        val updated = OfflineCommandQueue.markDelivering(_pendingCommands.value, next.id, now)
                        _pendingCommands.value = updated
                        persistQueueLocked(updated)
                    }
                    val prompt = ParentRelayPrompt.appLockAction(next.id, prefs.parentChildLabel.value, next.params)
                    val delivered = runRelayOnce(next.id, prompt, label = "Delivering: ${next.label}…", parseAsFrame = false)
                    val afterMs = System.currentTimeMillis()
                    if (delivered) {
                        val restoreFailedMsg = restoreFailureMessageIfAny(next.kind)
                        if (restoreFailedMsg != null) {
                            _error.value = restoreFailedMsg
                            synchronized(queueLock) {
                                val updated = OfflineCommandQueue.markRetryOrFail(
                                    _pendingCommands.value,
                                    next.id,
                                    restoreFailedMsg,
                                    afterMs,
                                    terminal = true,
                                )
                                _pendingCommands.value = updated
                                persistQueueLocked(updated)
                            }
                        } else {
                            val summary = buildAppliedSummary(next.kind)
                            synchronized(queueLock) {
                                val updated = OfflineCommandQueue.markApplied(_pendingCommands.value, next.id, summary)
                                _pendingCommands.value = updated
                                persistQueueLocked(updated)
                            }
                        }
                    } else {
                        val reason = _error.value ?: "Child offline — queued until reconnect"
                        val terminal = reason.contains("parent_mode_device", ignoreCase = true) ||
                            reason.contains("command_expired", ignoreCase = true)
                        synchronized(queueLock) {
                            val updated = OfflineCommandQueue.markRetryOrFail(_pendingCommands.value, next.id, reason, afterMs, terminal)
                            _pendingCommands.value = updated
                            persistQueueLocked(updated)
                        }
                        if (!terminal) {
                            _statusNote.value = "Child offline — queued (${next.label}) until reconnect"
                            ensureRetryLoop()
                            break
                        }
                    }
                }
            } finally {
                flushingQueue.set(false)
            }
        }
    }

    private fun restoreFailureMessageIfAny(kind: CommandKind): String? {
        if (kind != CommandKind.RESTORE_NORMAL && kind != CommandKind.MORNING_UNLOCK) return null
        val la = _snapshot.value?.lockAll ?: return null
        if (la.lastRestoreFailedCount <= 0) return null
        val sample = la.lastRestoreFailedPackages.take(5).joinToString(", ")
        return if (sample.isNotEmpty()) {
            "Restore incomplete: ${la.lastRestoreFailedCount} app(s) still suspended ($sample)"
        } else {
            "Restore incomplete: ${la.lastRestoreFailedCount} app(s) still suspended"
        }
    }

    private fun buildAppliedSummary(kind: CommandKind): String? {
        val snap = _snapshot.value ?: return null
        return when (kind) {
            CommandKind.LOCK_ALL, CommandKind.NIGHT_LOCK -> {
                val la = snap.lockAll
                if (la.totalCount > 0) "${la.blockedCount}/${la.totalCount} blocked (${la.failedCount} failed)" else "Locked"
            }
            CommandKind.RESTORE_NORMAL, CommandKind.MORNING_UNLOCK -> {
                val la = snap.lockAll
                "Restored ${la.lastRestoreRestoredCount} apps (${la.lastRestoreFailedCount} failed)"
            }
            else -> "Applied"
        }
    }

    private fun ensureRetryLoop() {
        if (retryLoopJob?.isActive == true) return
        retryLoopJob = scope.launch {
            var backoffMs = QUEUE_RETRY_MIN_MS
            while (isActive) {
                sweepExpiredNow()
                val hasPending = _pendingCommands.value.any { it.status == QueueItemStatus.PENDING }
                if (!hasPending) break
                delay(backoffMs)
                if (MuseLinkService.instance != null && !flushingQueue.get()) {
                    flushPendingCommandsAsync()
                }
                backoffMs = (backoffMs * 2).coerceAtMost(QUEUE_RETRY_MAX_MS)
            }
        }
    }

    private fun sweepExpiredNow() {
        val now = System.currentTimeMillis()
        synchronized(queueLock) {
            val swept = OfflineCommandQueue.sweepExpired(_pendingCommands.value, now)
            if (swept != _pendingCommands.value) {
                _pendingCommands.value = swept
                persistQueueLocked(swept)
            }
        }
    }

    private fun launchRelay(reqId: String, prompt: String, label: String, parseAsFrame: Boolean) {
        scope.launch { runRelayOnce(reqId, prompt, label, parseAsFrame) }
    }

    /** Returns true when satisfied by a push snapshot/frame or fallback JSON payload for [reqId]. */
    private suspend fun runRelayOnce(reqId: String, prompt: String, label: String, parseAsFrame: Boolean): Boolean {
        val svc = MuseLinkService.instance
        if (svc == null) {
            _error.value = "Press Start on the home screen first to connect to Muse."
            return false
        }
        _syncing.value = true
        _error.value = null
        _statusNote.value = label
        var ok = false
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
                        ok = true
                    } else if (outcome.replies.isNotEmpty()) {
                        outcome.replies.forEach { tryFallbackFromReply(reqId, it, parseAsFrame) }
                        if (reqId in satisfiedReqs) {
                            _statusNote.value = "Synced"
                            _error.value = null
                            ok = true
                        } else {
                            val lastReply = outcome.replies.last().take(140)
                            _error.value = "Child did not confirm ($lastReply)"
                        }
                    } else {
                        _error.value = "Child unreachable / timed out. Command stays queued."
                    }
                }
                is ParentRelayTurn.Outcome.Failed -> {
                    _error.value = when (outcome.reason) {
                        "not_connected", "session_not_ready" -> "Not connected to Muse yet."
                        else -> "Sync failed (${outcome.reason})"
                    }
                }
            }
        } finally {
            satisfiedReqs.remove(reqId)
            _syncing.value = false
        }
        return ok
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
            ?: return LinkResult.error("push_snapshot requires status_json/status or apps_json/apps")

        val prev = _snapshot.value
        val merged = if (decoded.apps.isEmpty() && prev != null && prev.apps.isNotEmpty()) {
            decoded.copy(apps = prev.apps)
        } else {
            decoded
        }
        recordChildSeen(maxOf(now, merged.lastSeenMs))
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
            ?: return LinkResult.error("push_frame requires jpeg_base64")
        val now = System.currentTimeMillis()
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
            capturedAtMs = now,
        )
        recordChildSeen(now)
        reqId?.let { satisfiedReqs += it }
        _error.value = null
        return LinkResult.ok(buildJsonObject { put("received", JsonPrimitive(true)) })
    }

    private fun handlePushAlert(params: JsonObject): JsonObject {
        val code = params["code"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return LinkResult.error("push_alert requires code")
        val now = System.currentTimeMillis()
        val message = params["message"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: code
        val epochMs = params["epoch_ms"]?.jsonPrimitive?.longOrNull ?: now
        val childName = params["child_name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: prefs.parentChildLabel.value
        val alert = AppLockAlert(code, message, epochMs)

        val current = _snapshot.value ?: ChildSnapshot(childName = childName, syncedAtMs = now, lastSeenMs = now)
        val updatedAlerts = (current.alerts + alert).takeLast(30)
        val updated = current.copy(alerts = updatedAlerts, syncedAtMs = now, lastSeenMs = now)
        _snapshot.value = updated
        prefs.saveParentSnapshotJson(ParentSyncJson.encodeSnapshot(updated).toString())
        recordChildSeen(now)
        notifyIfNewAlerts(childName, listOf(alert))
        if (_pendingCommands.value.any { it.status == QueueItemStatus.PENDING }) {
            flushPendingCommandsAsync()
        }
        return LinkResult.ok(buildJsonObject { put("notified", JsonPrimitive(true)) })
    }

    private fun handleChildOnline(params: JsonObject): JsonObject {
        val now = System.currentTimeMillis()
        val seenMs = params["last_seen_ms"]?.jsonPrimitive?.longOrNull?.coerceAtMost(now + 60_000L) ?: now
        val batteryPct = params["battery_pct"]?.jsonPrimitive?.intOrNull
        val charging = params["charging"]?.jsonPrimitive?.booleanOrNull
        val childName = params["child_name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: prefs.parentChildLabel.value
        recordChildSeen(maxOf(seenMs, now))

        val statusEl = ParentSyncJson.parseElementOrString(params["status_json"] ?: params["status"])
        val statusObj = statusEl as? JsonObject
        if (statusObj != null) {
            val decoded = ParentSyncJson.decodeSnapshot(statusObj, null, childNameFallback = childName, syncedAtMs = now)
            if (decoded != null) {
                val prev = _snapshot.value
                val merged = decoded.copy(
                    apps = if (decoded.apps.isEmpty() && prev != null) prev.apps else decoded.apps,
                    batteryPct = batteryPct ?: decoded.batteryPct ?: prev?.batteryPct,
                    charging = charging ?: decoded.charging ?: prev?.charging,
                    lastSeenMs = maxOf(seenMs, now),
                )
                applySnapshot(merged, reqId = null)
            }
        } else {
            val prev = _snapshot.value
            if (prev != null) {
                val updated = prev.copy(
                    lastSeenMs = maxOf(seenMs, now),
                    batteryPct = batteryPct ?: prev.batteryPct,
                    charging = charging ?: prev.charging,
                )
                _snapshot.value = updated
                prefs.saveParentSnapshotJson(ParentSyncJson.encodeSnapshot(updated).toString())
            }
        }

        val pendingCount = _pendingCommands.value.count { it.status == QueueItemStatus.PENDING }
        if (pendingCount > 0) {
            flushPendingCommandsAsync()
        }
        return LinkResult.ok(buildJsonObject {
            put("received", JsonPrimitive(true))
            put("pending_flushed", JsonPrimitive(pendingCount))
        })
    }

    private fun recordChildSeen(epochMs: Long) {
        if (epochMs <= _childLastSeenMs.value) return
        _childLastSeenMs.value = epochMs
        prefs.saveParentChildLastSeenMs(epochMs)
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
        val now = System.currentTimeMillis()
        if (parseAsFrame) {
            val b64 = obj["jpeg_base64"]?.jsonPrimitive?.content ?: obj["data_base64"]?.jsonPrimitive?.content
            if (!b64.isNullOrBlank()) {
                _frame.value = ChildScreenFrame(
                    jpegBase64 = b64,
                    width = obj["width"]?.jsonPrimitive?.intOrNull ?: 0,
                    height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0,
                    currentApp = obj["current_app"]?.jsonPrimitive?.content ?: _snapshot.value?.currentApp,
                    capturedAtMs = now,
                )
                recordChildSeen(now)
                satisfiedReqs += reqId
            }
            return
        }
        val decoded = ParentSyncJson.decodeSnapshot(
            statusObj = obj,
            appsEl = obj["apps"],
            childNameFallback = prefs.parentChildLabel.value,
            syncedAtMs = now,
        ) ?: return
        val prev = _snapshot.value
        val merged = if (decoded.apps.isEmpty() && prev != null && prev.apps.isNotEmpty()) {
            decoded.copy(apps = prev.apps)
        } else {
            decoded
        }
        recordChildSeen(now)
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

    private fun persistQueueLocked(queue: List<PendingChildCommand>) {
        prefs.saveParentPendingQueueJson(OfflineCommandQueue.encode(queue).toString())
    }

    private fun nextReqId(): String = UUID.randomUUID().toString().substring(0, 8)

    companion object {
        private val PARENT_RELAY_CHAT_UUID: UUID = UUID.fromString("4d757365-5061-4265-8e74-53796e630001")
        private const val LIVE_VIEW_INTERVAL_MS = 5_000L
        private const val QUEUE_RETRY_MIN_MS = 15_000L
        private const val QUEUE_RETRY_MAX_MS = 120_000L

        /**
         * Resolves the Night-Lock Schedule to display in Parent Mode: overlays the latest active queued
         * `SET_SCHEDULE` command onto [snapshot]'s schedule so enabling/editing persists across screen
         * navigation and app restarts even before the child device syncs back.
         */
        fun resolveDisplayedSchedule(
            snapshot: ChildSnapshot?,
            pendingCommands: List<PendingChildCommand>,
        ): Pair<LockSchedule, Boolean> {
            val base = snapshot?.schedule ?: LockSchedule()
            val pending = pendingCommands.lastOrNull { it.status.isActive && it.kind == CommandKind.SET_SCHEDULE }
                ?: return base to false
            val params = pending.params
            val enabled = params["enabled"]?.jsonPrimitive?.booleanOrNull ?: base.enabled
            val night = params["night_lock_time"]?.jsonPrimitive?.content
                ?.takeIf { LockSchedule.parseTimeMinutes(it) != null }
                ?: base.nightLockTime
            val morning = params["morning_unlock_time"]?.jsonPrimitive?.content
                ?.takeIf { LockSchedule.parseTimeMinutes(it) != null }
                ?: base.morningUnlockTime
            val modeRaw = params["mode"]?.jsonPrimitive?.content
            val mode = if (modeRaw != null) {
                LockAllMode.parse(modeRaw).takeIf { it != LockAllMode.NONE } ?: base.nightLockMode
            } else {
                base.nightLockMode
            }
            val daysRaw = params["days"]?.jsonPrimitive?.content
            val days = daysRaw?.split(',')
                ?.mapNotNull { it.trim().toIntOrNull()?.takeIf { d -> d in 1..7 } }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
                ?: base.daysOfWeek
            return base.copy(
                enabled = enabled,
                nightLockTime = night,
                morningUnlockTime = morning,
                nightLockMode = mode,
                daysOfWeek = days,
            ) to true
        }
    }
}
