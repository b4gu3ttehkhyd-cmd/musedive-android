// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class CommandKind(val wire: String) {
    LOCK_ALL("lock_all"),
    RESTORE_NORMAL("restore_normal"),
    UNBLOCK("unblock"),
    EXTRA_TIME("extra_time"),
    SET_SCHEDULE("set_schedule"),
    NIGHT_LOCK("night_lock"),
    MORNING_UNLOCK("morning_unlock"),
    MUTATION("mutation");

    companion object {
        fun parse(raw: String?): CommandKind =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() } ?: MUTATION
    }
}

enum class QueueItemStatus(val wire: String) {
    PENDING("pending"),
    DELIVERING("delivering"),
    APPLIED("applied"),
    FAILED("failed"),
    EXPIRED("expired"),
    CANCELLED("cancelled");

    val isActive: Boolean get() = this == PENDING || this == DELIVERING

    companion object {
        fun parse(raw: String?): QueueItemStatus =
            entries.firstOrNull { it.wire == raw?.trim()?.lowercase() } ?: PENDING
    }
}

/** One durable Parent -> Child command that survives offline periods and expires cleanly if stale. */
data class PendingChildCommand(
    val id: String,
    val kind: CommandKind,
    val label: String,
    val params: JsonObject,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val status: QueueItemStatus = QueueItemStatus.PENDING,
    val attempts: Int = 0,
    val lastAttemptMs: Long = 0L,
    val lastError: String? = null,
    val resultSummary: String? = null,
) {
    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs > 0L && nowMs >= expiresAtMs
}

/**
 * Pure-Kotlin durable command queue with conflict-supersede rules and expiry management:
 * - Newer `RESTORE_NORMAL` / `MORNING_UNLOCK` cancels pending `LOCK_ALL` / `NIGHT_LOCK`.
 * - Newer `LOCK_ALL` / `NIGHT_LOCK` supersedes older pending `LOCK_ALL` / `NIGHT_LOCK` / `RESTORE_NORMAL`.
 * - Newer `SET_SCHEDULE` supersedes older pending `SET_SCHEDULE`.
 * - `EXTRA_TIME` grants never supersede each other and carry unique `request_id`s for child idempotency.
 */
object OfflineCommandQueue {
    const val LOCK_UNLOCK_EXPIRY_MS = 6L * 3_600_000L
    const val EXTRA_TIME_MAX_EXPIRY_MS = 4L * 3_600_000L
    const val SCHEDULE_UPDATE_EXPIRY_MS = 24L * 3_600_000L
    const val MORNING_UNLOCK_EXPIRY_MS = 12L * 3_600_000L
    const val NIGHT_LOCK_FALLBACK_EXPIRY_MS = 10L * 3_600_000L
    private const val MAX_HISTORY = 24

    fun defaultExpiryMs(
        kind: CommandKind,
        nowMs: Long,
        schedule: LockSchedule = LockSchedule(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long = when (kind) {
        CommandKind.LOCK_ALL, CommandKind.RESTORE_NORMAL, CommandKind.UNBLOCK -> nowMs + LOCK_UNLOCK_EXPIRY_MS
        CommandKind.EXTRA_TIME -> minOf(nowMs + EXTRA_TIME_MAX_EXPIRY_MS, ExtraTimeState.endOfDayEpochMs(nowMs, zone))
        CommandKind.NIGHT_LOCK -> {
            val nextMorning = schedule.copy(enabled = true).nextTriggerEpochMs(isNightLock = false, nowMs = nowMs, zone = zone)
            nextMorning ?: (nowMs + NIGHT_LOCK_FALLBACK_EXPIRY_MS)
        }
        CommandKind.MORNING_UNLOCK -> nowMs + MORNING_UNLOCK_EXPIRY_MS
        CommandKind.SET_SCHEDULE, CommandKind.MUTATION -> nowMs + SCHEDULE_UPDATE_EXPIRY_MS
    }

    /** Adds [item] to [queue], superseding conflicting active commands and pruning old history. */
    fun enqueue(queue: List<PendingChildCommand>, item: PendingChildCommand, nowMs: Long): List<PendingChildCommand> {
        val swept = sweepExpired(queue, nowMs)
        val updated = swept.map { existing ->
            if (!existing.status.isActive) return@map existing
            val superseded = when (item.kind) {
                CommandKind.RESTORE_NORMAL, CommandKind.MORNING_UNLOCK ->
                    existing.kind in setOf(CommandKind.LOCK_ALL, CommandKind.NIGHT_LOCK, CommandKind.RESTORE_NORMAL, CommandKind.MORNING_UNLOCK)
                CommandKind.LOCK_ALL, CommandKind.NIGHT_LOCK ->
                    existing.kind in setOf(CommandKind.LOCK_ALL, CommandKind.NIGHT_LOCK, CommandKind.RESTORE_NORMAL, CommandKind.MORNING_UNLOCK)
                CommandKind.SET_SCHEDULE ->
                    existing.kind == CommandKind.SET_SCHEDULE
                else -> false
            }
            if (superseded) {
                existing.copy(status = QueueItemStatus.CANCELLED, lastError = "Superseded by newer ${item.label}")
            } else {
                existing
            }
        }
        return trimHistory(updated + item)
    }

    fun sweepExpired(queue: List<PendingChildCommand>, nowMs: Long): List<PendingChildCommand> =
        queue.map { cmd ->
            if (cmd.status.isActive && cmd.isExpiredAt(nowMs)) {
                cmd.copy(status = QueueItemStatus.EXPIRED, lastError = "Expired before child reconnected")
            } else {
                cmd
            }
        }

    fun nextDeliverable(queue: List<PendingChildCommand>, nowMs: Long): PendingChildCommand? =
        queue.firstOrNull { it.status == QueueItemStatus.PENDING && !it.isExpiredAt(nowMs) }

    fun markDelivering(queue: List<PendingChildCommand>, id: String, nowMs: Long): List<PendingChildCommand> =
        queue.map {
            if (it.id == id) it.copy(status = QueueItemStatus.DELIVERING, attempts = it.attempts + 1, lastAttemptMs = nowMs)
            else it
        }

    fun markApplied(queue: List<PendingChildCommand>, id: String, summary: String? = null): List<PendingChildCommand> =
        trimHistory(queue.map {
            if (it.id == id) it.copy(status = QueueItemStatus.APPLIED, lastError = null, resultSummary = summary ?: it.resultSummary)
            else it
        })

    /** Keeps item PENDING if still unexpired (so reconnect/backoff retries it), or marks FAILED/EXPIRED if terminal. */
    fun markRetryOrFail(
        queue: List<PendingChildCommand>,
        id: String,
        error: String,
        nowMs: Long,
        terminal: Boolean = false,
    ): List<PendingChildCommand> = trimHistory(queue.map {
        if (it.id != id) return@map it
        val nextStatus = when {
            terminal -> QueueItemStatus.FAILED
            it.isExpiredAt(nowMs) -> QueueItemStatus.EXPIRED
            else -> QueueItemStatus.PENDING
        }
        it.copy(status = nextStatus, lastError = error)
    })

    fun cancel(queue: List<PendingChildCommand>, id: String): List<PendingChildCommand> =
        trimHistory(queue.map {
            if (it.id == id && it.status.isActive) it.copy(status = QueueItemStatus.CANCELLED, lastError = "Cancelled by parent")
            else it
        })

    fun clearFinished(queue: List<PendingChildCommand>): List<PendingChildCommand> =
        queue.filter { it.status.isActive }

    fun encode(queue: List<PendingChildCommand>): JsonArray = JsonArray(queue.map { cmd ->
        buildJsonObject {
            put("id", JsonPrimitive(cmd.id))
            put("kind", JsonPrimitive(cmd.kind.wire))
            put("label", JsonPrimitive(cmd.label))
            put("params", cmd.params)
            put("created_at_ms", JsonPrimitive(cmd.createdAtMs))
            put("expires_at_ms", JsonPrimitive(cmd.expiresAtMs))
            put("status", JsonPrimitive(cmd.status.wire))
            put("attempts", JsonPrimitive(cmd.attempts))
            put("last_attempt_ms", JsonPrimitive(cmd.lastAttemptMs))
            cmd.lastError?.let { put("last_error", JsonPrimitive(it)) }
            cmd.resultSummary?.let { put("result_summary", JsonPrimitive(it)) }
        }
    })

    fun decode(el: JsonElement?): List<PendingChildCommand> {
        val arr = el as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            val id = o.strOrNull("id") ?: return@mapNotNull null
            val params = o["params"] as? JsonObject ?: return@mapNotNull null
            val rawStatus = QueueItemStatus.parse(o.strOrNull("status"))
            // Recover interrupted DELIVERING items back to PENDING after app restart.
            val status = if (rawStatus == QueueItemStatus.DELIVERING) QueueItemStatus.PENDING else rawStatus
            PendingChildCommand(
                id = id,
                kind = CommandKind.parse(o.strOrNull("kind")),
                label = o.strOrNull("label") ?: id,
                params = params,
                createdAtMs = o["created_at_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
                expiresAtMs = o["expires_at_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
                status = status,
                attempts = o["attempts"]?.jsonPrimitive?.intOrNull ?: 0,
                lastAttemptMs = o["last_attempt_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
                lastError = o.strOrNull("last_error"),
                resultSummary = o.strOrNull("result_summary"),
            )
        }
    }

    private fun trimHistory(queue: List<PendingChildCommand>): List<PendingChildCommand> {
        val active = queue.filter { it.status.isActive }
        val done = queue.filterNot { it.status.isActive }.takeLast((MAX_HISTORY - active.size).coerceAtLeast(4))
        return done + active
    }

    private fun JsonObject.strOrNull(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }
}
