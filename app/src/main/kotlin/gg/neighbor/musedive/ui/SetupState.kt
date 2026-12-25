// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import gg.neighbor.musedive.a11y.PilotAccessibilityService
import gg.neighbor.musedive.museDive

/** Essential setup state read live from the system and pairing store. */
data class SetupState(
    val agreed: Boolean,
    val accessibility: Boolean,
    val paired: Boolean,
) {
    /** Enough for Muse to control the device in the background. */
    val essentials: Boolean get() = agreed && accessibility && paired

    companion object {
        fun read(context: Context): SetupState = SetupState(
            agreed = context.museDive.prefs.agreed.value,
            accessibility = accessibilityOn(context),
            paired = context.museDive.pairing.paired.value,
        )

        fun accessibilityOn(context: Context): Boolean {
            if (PilotAccessibilityService.current != null) return true
            val ours = ComponentName(context, PilotAccessibilityService::class.java)
            return context.getSystemService(AccessibilityManager::class.java)
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo.serviceInfo.let { s -> ComponentName(s.packageName, s.name) } == ours }
        }
    }
}

/** Settings screens the controller opens. */
object SettingsLinks {
    fun accessibility() = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    fun appInfo(context: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))

    fun open(context: Context, intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }
}
