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
import gg.neighbor.musedive.core.cue.TalkPhase
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.talk.TalkActivity
import gg.neighbor.musedive.ui.MainActivity

/** Channels and the notifications MuseDive posts (DESIGN.md 9). */
object Notifications {
    const val CHANNEL_LINK = "link"
    const val CHANNEL_TALK = "talk"
    const val CHANNEL_RESULT = "result"
    const val ID_LINK = 1
    const val ID_WORK = 2
    const val ID_RESULT = 3

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL_LINK, context.getString(R.string.channel_link), NotificationManager.IMPORTANCE_MIN),
            NotificationChannel(CHANNEL_TALK, context.getString(R.string.channel_talk), NotificationManager.IMPORTANCE_LOW)
                .apply { setSound(null, null) },
            NotificationChannel(CHANNEL_RESULT, context.getString(R.string.channel_result), NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    /** The foreground-service notification: link state, hands-free status, Talk/Mute, Pause/Resume and Quit. */
    fun link(
        context: Context,
        link: AppStatus.Link,
        paused: Boolean,
        phase: TalkPhase,
        continuous: AppStatus.ContinuousState = AppStatus.ContinuousState.OFF,
    ): Notification {
        val title = when {
            phase != TalkPhase.IDLE -> context.getString(talkText(phase))
            paused -> context.getString(R.string.link_paused)
            continuous == AppStatus.ContinuousState.WAKE_STANDBY -> context.getString(R.string.continuous_wake_standby)
            continuous == AppStatus.ContinuousState.LISTENING -> context.getString(R.string.continuous_listening)
            continuous == AppStatus.ContinuousState.MUTED -> context.getString(R.string.continuous_muted)
            continuous == AppStatus.ContinuousState.BLOCKED_APP -> context.getString(R.string.continuous_blocked_app)
            else -> context.getString(linkText(link))
        }
        val reason = (link as? AppStatus.Link.Retrying)?.reason
        val firstAction = when {
            phase == TalkPhase.ANSWERING -> action(
                context,
                R.string.action_interrupt,
                MuseLinkService.pendingAction(context, MuseLinkService.ACTION_INTERRUPT),
            )
            continuous != AppStatus.ContinuousState.OFF && !paused -> {
                val isMuted = continuous == AppStatus.ContinuousState.MUTED
                action(
                    context,
                    if (isMuted) R.string.action_unmute else R.string.action_mute,
                    MuseLinkService.pendingAction(context, MuseLinkService.ACTION_TOGGLE_MUTE),
                )
            }
            else -> action(context, R.string.action_talk, talkIntent(context))
        }
        return Notification.Builder(context, CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_talk)
            .setContentTitle(title)
            .apply { if (reason != null) setContentText(context.getString(R.string.link_retrying_reason, reason)) }
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(firstAction)
            .addAction(action(context, if (paused) R.string.action_resume else R.string.action_pause,
                MuseLinkService.pendingAction(context, if (paused) MuseLinkService.ACTION_RESUME else MuseLinkService.ACTION_PAUSE)))
            .addAction(action(context, R.string.action_quit, MuseLinkService.pendingAction(context, MuseLinkService.ACTION_QUIT)))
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

    fun linkText(link: AppStatus.Link) = when (link) {
        AppStatus.Link.Off -> R.string.link_off
        AppStatus.Link.NotPaired -> R.string.link_not_paired
        AppStatus.Link.Connecting -> R.string.link_connecting
        AppStatus.Link.Ready -> R.string.link_ready
        is AppStatus.Link.Retrying -> R.string.link_retrying
        AppStatus.Link.PairAgain -> R.string.link_pair_again
    }

    fun talkText(phase: TalkPhase) = when (phase) {
        TalkPhase.IDLE -> R.string.talk_idle
        TalkPhase.PREPARING -> R.string.talk_preparing
        TalkPhase.LISTENING -> R.string.talk_listening
        TalkPhase.SENDING -> R.string.talk_sending
        TalkPhase.THINKING -> R.string.talk_thinking
        TalkPhase.ANSWERING -> R.string.talk_answering
    }

    /** Through the invisible TalkActivity, which can also take the microphone after a reboot. */
    fun talkIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 10, Intent(context, TalkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 11, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(context: Context, label: Int, intent: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_talk), context.getString(label), intent).build()

    /** A result notice clears itself; the next job's notice replaces it anyway. */
    private const val RESULT_TIMEOUT_MS = 60_000L
}
