// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive

import android.app.Application
import android.content.Context
import gg.neighbor.musedive.applock.AppLockController
import gg.neighbor.musedive.core.command.CommandTrace
import gg.neighbor.musedive.cue.Notifications
import gg.neighbor.musedive.link.PairingStore
import gg.neighbor.musedive.parent.ParentSyncController
import gg.neighbor.musedive.vdisplay.VirtualDisplayController
import kotlinx.coroutines.flow.MutableStateFlow

/** Process-wide state shared by the services and the UI (they run in one process). */
class MuseDiveApp : Application() {
    val prefs by lazy { AppPrefs(this) }
    val pairing by lazy { PairingStore(this) }
    val virtualDisplay by lazy { VirtualDisplayController(this) }
    val appLock by lazy { AppLockController(this) }
    val parentSync by lazy { ParentSyncController(this) }
    val status = AppStatus()

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        virtualDisplay.onServerConnected = {
            appLock.onServerConnected()
            if (prefs.agreed.value && prefs.shouldRun && !gg.neighbor.musedive.link.MuseLinkService.running.value) {
                gg.neighbor.musedive.link.MuseLinkService.start(this)
            }
            if (!prefs.parentMode.value && prefs.backgroundDisplay.value && !virtualDisplay.isActive) {
                virtualDisplay.start()
            }
        }
        virtualDisplay.onServerLost = { appLock.onServerLost(it) }
        val needsCleanRecovery = appLock.hasPendingCleanRemoval() || appLock.hasSuspendedPackages()
        val schedOn = !appLock.isParentDevice() && appLock.currentLockSchedule().enabled
        if ((!prefs.parentMode.value && appLock.isEnabled()) || needsCleanRecovery || schedOn) {
            virtualDisplay.ensureShellService()
        }
        if (needsCleanRecovery) {
            appLock.retryPendingCleanRemovalAsync()
        } else if (schedOn) {
            appLock.checkScheduleCatchUpAsync()
        }
    }
}

val Context.museDive: MuseDiveApp get() = applicationContext as MuseDiveApp

/** What the screens and notifications show. */
class AppStatus {
    sealed class Link {
        data object Off : Link()
        data object NotPaired : Link()
        data object Connecting : Link()
        data object Ready : Link()
        data class Retrying(val reason: String) : Link()
        data object PairAgain : Link()
    }

    val link = MutableStateFlow<Link>(Link.Off)
    /** Muse is acting on the phone: from its first command of a job until the finished notice. */
    val working = MutableStateFlow(false)
    /** A finished notice shown inside the app while it is in front, instead of a notification. */
    val banner = MutableStateFlow<Finish?>(null)
    val appInFront = MutableStateFlow(false)
    val trace = CommandTrace()
}

/** How Muse's work on the phone ended, as the in-app notice shows it. */
data class Finish(val ok: Boolean, val title: String, val body: String)
