// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.cue

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.R
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.ui.MainActivity

/** Channels and the notifications MuseDive posts. */
object Notifications {
    const val CHANNEL_LINK = "link"
    const val CHANNEL_TALK = "talk"
    const val CHANNEL_RESULT = "result"
    const val CHANNEL_ALERT = "parent_alert"
    const val ID_LINK = 1
    const val ID_WORK = 2
    const val ID_RESULT = 3
    const val ID_PARENT_ALERT = 4

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_LINK, context.getString(R.string.channel_link), NotificationManager.IMPORTANCE_MIN),
            NotificationChannel(CHANNEL_TALK, context.getString(R.string.channel_talk), NotificationManager.IMPORTANCE_LOW)
                .apply { setSound(null, null) },
            NotificationChannel(CHANNEL_RESULT, context.getString(R.string.channel_result), NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(CHANNEL_ALERT, "Child Safety & Tamper Alerts", NotificationManager.IMPORTANCE_HIGH),
        ))
    }

    /** The foreground-service notification: link state and Stop action (hidden in Child Mode). */
    fun link(context: Context, link: AppStatus.Link): Notification {
        val title = context.getString(linkText(link))
        val reason = (link as? AppStatus.Link.Retrying)?.reason
        val isChild = runCatching { context.museDive.prefs.isChildRole() }.getOrDefault(false)
        return Notification.Builder(context, CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_talk)
            .setContentTitle(title)
            .apply {
                if (reason != null) setContentText(context.getString(R.string.link_retrying_reason, reason))
                if (!isChild) {
                    addAction(action(context, R.string.action_stop, MuseLinkService.pendingAction(context, MuseLinkService.ACTION_QUIT)))
                }
            }
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    fun working(context: Context): Notification = Notification.Builder(context, CHANNEL_TALK)
        .setSmallIcon(R.drawable.ic_talk)
        .setContentTitle(context.getString(R.string.work_working))
        .setContentText(context.getString(R.string.work_working_body))
        .setOngoing(true)
        .setContentIntent(openApp(context))
        .addAction(action(context, R.string.action_stop, MuseLinkService.pendingAction(context, MuseLinkService.ACTION_STOP_WORK)))
        .build()

    fun result(context: Context, title: String, body: String): Notification = Notification.Builder(context, CHANNEL_RESULT)
        .setSmallIcon(R.drawable.ic_talk)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setAutoCancel(true)
        .setTimeoutAfter(RESULT_TIMEOUT_MS)
        .setContentIntent(openApp(context))
        .build()

    fun parentAlert(context: Context, title: String, body: String): Notification = Notification.Builder(context, CHANNEL_ALERT)
        .setSmallIcon(R.drawable.ic_talk)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setAutoCancel(true)
        .setContentIntent(openApp(context))
        .build()

    fun linkText(link: AppStatus.Link) = when (link) {
        AppStatus.Link.Off -> R.string.link_off
        AppStatus.Link.NotPaired -> R.string.link_not_paired
        AppStatus.Link.Connecting -> R.string.link_connecting
        AppStatus.Link.Ready -> R.string.link_ready
        is AppStatus.Link.Retrying -> R.string.link_retrying
        AppStatus.Link.PairAgain -> R.string.link_pair_again
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 11, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(context: Context, label: Int, intent: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_talk), context.getString(label), intent).build()

    /** A result notice clears itself; the next job's notice replaces it anyway. */
    private const val RESULT_TIMEOUT_MS = 60_000L
}
