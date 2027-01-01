// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import gg.neighbor.musedive.core.command.ChildPresencePolicy
import gg.neighbor.musedive.core.command.LockSchedule
import java.time.ZoneId

/**
 * Arms exact Doze-exempt alarms for:
 * - Local scheduled night-lock / morning-unlock (fires reliably even when offline)
 * - Child sleep keepalive ping (wakes CPU briefly every ~3 min when screen is off to keep Noise WebSocket online)
 */
object LockScheduleManager {
    const val ACTION_SCHEDULE_NIGHT_LOCK = "gg.neighbor.musedive.SCHEDULE_NIGHT_LOCK"
    const val ACTION_SCHEDULE_MORNING_UNLOCK = "gg.neighbor.musedive.SCHEDULE_MORNING_UNLOCK"
    const val ACTION_KEEPALIVE_PING = "gg.neighbor.musedive.KEEPALIVE_PING"

    private const val REQ_NIGHT_LOCK = 4301
    private const val REQ_MORNING_UNLOCK = 4302
    private const val REQ_KEEPALIVE = 4303
    const val KEEPALIVE_INTERVAL_MS = ChildPresencePolicy.HEARTBEAT_SLEEP_INTERVAL_MS

    fun syncScheduleAlarms(
        context: Context,
        schedule: LockSchedule,
        isParentDevice: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (isParentDevice || !schedule.enabled) {
            cancelScheduleAlarms(context)
            return
        }
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        schedule.nextTriggerEpochMs(isNightLock = true, nowMs = nowMs, zone = zone)?.let { atMs ->
            setExactWallAlarm(am, atMs, pending(context, ACTION_SCHEDULE_NIGHT_LOCK, REQ_NIGHT_LOCK))
        } ?: am.cancel(pending(context, ACTION_SCHEDULE_NIGHT_LOCK, REQ_NIGHT_LOCK))

        schedule.nextTriggerEpochMs(isNightLock = false, nowMs = nowMs, zone = zone)?.let { atMs ->
            setExactWallAlarm(am, atMs, pending(context, ACTION_SCHEDULE_MORNING_UNLOCK, REQ_MORNING_UNLOCK))
        } ?: am.cancel(pending(context, ACTION_SCHEDULE_MORNING_UNLOCK, REQ_MORNING_UNLOCK))
    }

    fun cancelScheduleAlarms(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pending(context, ACTION_SCHEDULE_NIGHT_LOCK, REQ_NIGHT_LOCK))
        am.cancel(pending(context, ACTION_SCHEDULE_MORNING_UNLOCK, REQ_MORNING_UNLOCK))
    }

    fun scheduleKeepalivePing(context: Context, delayMs: Long = KEEPALIVE_INTERVAL_MS) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        val pi = pending(context, ACTION_KEEPALIVE_PING, REQ_KEEPALIVE)
        if (canScheduleExact(am)) {
            val exactOk = runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }.isSuccess
            if (exactOk) return
        }
        runCatching { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi) }
    }

    fun cancelKeepalivePing(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pending(context, ACTION_KEEPALIVE_PING, REQ_KEEPALIVE))
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return canScheduleExact(am)
    }

    private fun setExactWallAlarm(am: AlarmManager, triggerAtMs: Long, pi: PendingIntent) {
        if (canScheduleExact(am)) {
            val exactOk = runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }.isSuccess
            if (exactOk) return
        }
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi) }
    }

    private fun canScheduleExact(am: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()

    private fun pending(context: Context, action: String, reqCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            reqCode,
            Intent(context.applicationContext, BootAndWatchdogReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
