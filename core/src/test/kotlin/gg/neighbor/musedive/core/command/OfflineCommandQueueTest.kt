// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class OfflineCommandQueueTest {
    private fun cmd(id: String, kind: CommandKind, createdAt: Long, expiresAt: Long) = PendingChildCommand(
        id = id,
        kind = kind,
        label = kind.wire,
        params = buildJsonObject { put("action", JsonPrimitive(kind.wire)) },
        createdAtMs = createdAt,
        expiresAtMs = expiresAt,
    )

    @Test
    fun defaultExpiriesMatchSpecification() {
        val zone = ZoneId.of("Asia/Hong_Kong")
        val now2200 = LocalDateTime.of(2026, 12, 29, 22, 0).atZone(zone).toInstant().toEpochMilli()
        val midnight = LocalDateTime.of(2026, 12, 30, 0, 0).atZone(zone).toInstant().toEpochMilli()
        val morning0600 = LocalDateTime.of(2026, 12, 30, 6, 0).atZone(zone).toInstant().toEpochMilli()

        assertEquals(now2200 + 6L * 3_600_000L, OfflineCommandQueue.defaultExpiryMs(CommandKind.LOCK_ALL, now2200, zone = zone))
        assertEquals(now2200 + 6L * 3_600_000L, OfflineCommandQueue.defaultExpiryMs(CommandKind.RESTORE_NORMAL, now2200, zone = zone))
        // Extra time at 22:00: min(4h -> 02:00, end-of-day -> 00:00) == midnight!
        assertEquals(midnight, OfflineCommandQueue.defaultExpiryMs(CommandKind.EXTRA_TIME, now2200, zone = zone))
        // Queued night lock at 22:00 expires at next 06:00 morning unlock!
        assertEquals(morning0600, OfflineCommandQueue.defaultExpiryMs(CommandKind.NIGHT_LOCK, now2200, LockSchedule(), zone = zone))
        assertEquals(now2200 + 24L * 3_600_000L, OfflineCommandQueue.defaultExpiryMs(CommandKind.SET_SCHEDULE, now2200, zone = zone))
    }

    @Test
    fun restoreNormalSupersedesPendingLockAllAndExtraTimeAccumulates() {
        var q = emptyList<PendingChildCommand>()
        q = OfflineCommandQueue.enqueue(q, cmd("c1", CommandKind.LOCK_ALL, 1_000L, 10_000L), 1_000L)
        q = OfflineCommandQueue.enqueue(q, cmd("c2", CommandKind.EXTRA_TIME, 1_500L, 10_000L), 1_500L)
        q = OfflineCommandQueue.enqueue(q, cmd("c3", CommandKind.EXTRA_TIME, 2_000L, 10_000L), 2_000L)
        q = OfflineCommandQueue.enqueue(q, cmd("c4", CommandKind.RESTORE_NORMAL, 2_500L, 10_000L), 2_500L)

        assertEquals(QueueItemStatus.CANCELLED, q.first { it.id == "c1" }.status)
        assertEquals(QueueItemStatus.PENDING, q.first { it.id == "c2" }.status)
        assertEquals(QueueItemStatus.PENDING, q.first { it.id == "c3" }.status)
        assertEquals(QueueItemStatus.PENDING, q.first { it.id == "c4" }.status)
    }

    @Test
    fun expiredItemsNeverDeliverAndDeliveringRecoversAfterRestart() {
        var q = listOf(
            cmd("old", CommandKind.LOCK_ALL, 1_000L, 2_000L),
            cmd("live", CommandKind.EXTRA_TIME, 1_500L, 50_000L),
        )
        q = OfflineCommandQueue.sweepExpired(q, 3_000L)
        assertEquals(QueueItemStatus.EXPIRED, q.first { it.id == "old" }.status)
        assertEquals("live", OfflineCommandQueue.nextDeliverable(q, 3_000L)?.id)

        q = OfflineCommandQueue.markDelivering(q, "live", 3_100L)
        val roundTripped = OfflineCommandQueue.decode(OfflineCommandQueue.encode(q))
        // Interrupted DELIVERING item recovers back to PENDING after process restart.
        assertEquals(QueueItemStatus.PENDING, roundTripped.first { it.id == "live" }.status)

        val done = OfflineCommandQueue.markApplied(roundTripped, "live", "Applied")
        assertNull(OfflineCommandQueue.nextDeliverable(done, 4_000L))
        assertTrue(done.first { it.id == "live" }.status == QueueItemStatus.APPLIED)
    }
}
