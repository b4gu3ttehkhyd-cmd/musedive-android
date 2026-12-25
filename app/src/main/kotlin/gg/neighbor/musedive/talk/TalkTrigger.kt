// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.content.Context
import android.content.Intent
import gg.neighbor.musedive.link.MuseLinkService

/** Every talk trigger lands here: the floating avatar, the accessibility button, the notification, Assist. */
object TalkTrigger {
    /**
     * Straight to the running service when it already holds the microphone (the screen stays as it is); otherwise
     * through the invisible [TalkActivity], which may start the microphone because it is, briefly, on screen.
     */
    fun press(context: Context) {
        val service = MuseLinkService.instance
        if (service != null && MuseLinkService.micReady.value) {
            service.talk.press()
        } else {
            context.startActivity(intent(context))
        }
    }

    fun interrupt(context: Context) {
        val service = MuseLinkService.instance
        if (service != null && MuseLinkService.micReady.value) {
            service.talk.interruptAndListen()
        } else {
            press(context)
        }
    }

    fun intent(context: Context): Intent = Intent(context, TalkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
