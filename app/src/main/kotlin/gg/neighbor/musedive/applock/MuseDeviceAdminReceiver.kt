// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import gg.neighbor.musedive.museDive

/**
 * Minimal Device Administrator that blocks uninstalling MuseDive without the Owner PIN.
 * Not a Device Owner — activates with a normal prompt and requires no factory reset.
 */
class MuseDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        context.museDive.appLock.clearDeviceAdminActivation()
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        val lock = context.museDive.appLock
        if (!lock.isOwnerUnlocked()) {
            lock.recordAlert("tamper_attempt:device_admin_disable", "Someone tried to deactivate MuseDive Device Admin.")
        }
        return "MuseDive uninstall protection is active. Use the Owner PIN inside MuseDive to remove it cleanly."
    }

    override fun onDisabled(context: Context, intent: Intent) {
        val lock = context.museDive.appLock
        if (!lock.isOwnerUnlocked()) {
            lock.recordAlert("device_admin_disabled", "MuseDive Device Admin was deactivated without Owner PIN.")
        }
    }

    companion object {
        fun component(context: Context): ComponentName =
            ComponentName(context.applicationContext, MuseDeviceAdminReceiver::class.java)
    }
}
