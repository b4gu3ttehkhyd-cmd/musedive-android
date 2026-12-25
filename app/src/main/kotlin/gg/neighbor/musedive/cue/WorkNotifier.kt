// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.cue

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import gg.neighbor.musedive.Finish
import gg.neighbor.musedive.R
import gg.neighbor.musedive.core.command.CommandListener
import gg.neighbor.musedive.core.cue.FinishNotice
import gg.neighbor.musedive.core.cue.WorkCue
import gg.neighbor.musedive.museDive

/**
 * "Muse is working…" while Muse acts on the phone, then a short notice with a sound when it has finished: Muse's
 * own last words, or "Done ✓" / "Stopped ✕" (DESIGN.md 9). In front of MuseDive itself, an in-app banner instead.
 */
class WorkNotifier(
    private val context: Context,
    private val onJobEvent: (started: Boolean, ok: Boolean) -> Unit = { _, _ -> },
) : CommandListener {
    private val cue = WorkCue()
    private var atWork = 0
    private val lock = Any()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val status = context.museDive.status

    init {
        // A restarted service has a new cue even if the process survived.
        status.working.value = false
    }

    override fun started(command: String): Unit = synchronized(lock) {
        if (!WorkCue.isJob(command)) {
            cue.invoked()
            return
        }
        atWork++
        val began = cue.begin(now()) == WorkCue.Event.Began
        status.working.value = true
        onJobEvent(true, true)
        if (began && canNotify()) {
            manager.cancel(Notifications.ID_RESULT)
            manager.notify(Notifications.ID_WORK, Notifications.working(context))
        }
    }

    override fun finished(command: String, ok: Boolean): Unit = synchronized(lock) {
        if (!WorkCue.isJob(command)) return
        atWork = (atWork - 1).coerceAtLeast(0)
        cue.end(now(), ok)
        onJobEvent(false, ok)
    }

    fun replied(text: String) = synchronized(lock) { cue.replied(now(), text) }

    /** Called about twice a second by the link service. */
    fun tick() {
        val event = synchronized(lock) {
            val result = cue.check(now(), atWork, status.talk.value) as? WorkCue.Event.Finished ?: return
            status.working.value = false
            manager.cancel(Notifications.ID_WORK)
            result
        }
        if (!WorkCue.maySound(status.talk.value)) return
        val (title, body) = when (val content = FinishNotice.content(event.ok, event.reply)) {
            is FinishNotice.Content.Reply -> context.getString(R.string.result_reply_title) to content.message
            is FinishNotice.Content.Mark -> if (content.ok) {
                context.getString(R.string.result_done) to context.getString(R.string.result_done_body)
            } else {
                context.getString(R.string.result_stopped) to context.getString(R.string.result_stopped_body)
            }
        }
        if (status.appInFront.value || !canNotify()) {
            status.banner.value = Finish(event.ok, title, body)
            if (!event.ok) Tones.finished()
        } else {
            manager.notify(Notifications.ID_RESULT, Notifications.result(context, title, body))
        }
    }

    /** The owner pressed Stop: the working notice goes at once. */
    fun stopped() = synchronized(lock) {
        status.working.value = false
        manager.cancel(Notifications.ID_WORK)
    }

    private fun canNotify() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun now() = SystemClock.uptimeMillis() / 1000.0
}
