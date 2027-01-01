// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import gg.neighbor.musedive.applock.AppLockOverlay
import gg.neighbor.musedive.applock.SettingsGuard
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive

/**
 * MuseDive's hands and eyes on Android. Watches for payment windows, times the settle wait, enforces
 * the Settings-page anti-tamper guard + overlay fallback lock shield, and self-heals MuseLinkService.
 */
class PilotAccessibilityService : AccessibilityService() {
    val cursor = MuseCursor(this)
    private val lockOverlay by lazy { AppLockOverlay(this) }
    private val watchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val watchdogTick = object : Runnable {
        override fun run() {
            if (current !== this@PilotAccessibilityService) return
            ensureLinkRunning()
            museDive.appLock.checkScheduleCatchUpIfDue()
            watchdogHandler.postDelayed(this, PERIODIC_WATCHDOG_MS)
        }
    }
    @Volatile var lastEventMs: Long = 0
        private set
    @Volatile private var lastWatchdogCheckMs: Long = 0
    @Volatile private var lastTamperBounceMs: Long = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        PaymentStop.dismiss(this)
        current = this
        lastEventMs = SystemClock.uptimeMillis()
        // Accessibility services are started by the system after a reboot and may start the link from the background.
        ensureLinkRunning(recordAlert = false)
        watchdogHandler.removeCallbacks(watchdogTick)
        watchdogHandler.postDelayed(watchdogTick, PERIODIC_WATCHDOG_MS)
        museDive.appLock.reconcileAsync()
    }

    /** Immediately restarts MuseLinkService if it should be running (AccessibilityService is FGS-exempt). */
    fun ensureLinkRunning(recordAlert: Boolean = true, delayedCheckMs: Long = 0L) {
        val prefs = museDive.prefs
        if (prefs.agreed.value && prefs.shouldRun && !MuseLinkService.running.value) {
            if (recordAlert && !museDive.appLock.isParentDevice()) {
                museDive.appLock.recordAlert("service_restarted", "MuseLinkService restarted by Accessibility watchdog.")
            }
            MuseLinkService.start(this)
        }
        if (delayedCheckMs > 0L) {
            watchdogHandler.postDelayed({ ensureLinkRunning(recordAlert = true) }, delayedCheckMs)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = SystemClock.uptimeMillis()
        lastEventMs = now
        if (current !== this || event == null) return

        // Accessibility watchdog: restart MuseLinkService if it was swiped/killed while shouldRun is true.
        if (now - lastWatchdogCheckMs >= WATCHDOG_CHECK_MS) {
            lastWatchdogCheckMs = now
            ensureLinkRunning()
        }

        if (PaymentStop.matches(event.eventType, event.packageName)) {
            // Preserve shouldRun so the owner can restart the link by re-enabling accessibility.
            disableSelf()
            clear()
            stopService(Intent(this, MuseLinkService::class.java))
            runCatching { PaymentStop.remind(this) }
            return
        }

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        val lock = museDive.appLock
        if (lock.isParentDevice()) {
            lockOverlay.dismiss()
            return
        }

        // Clear Device Admin activation grace immediately once the user leaves MuseDive & Settings (e.g. Home).
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg != packageName &&
            !SettingsGuard.isGuardedHostPackage(pkg)
        ) {
            lock.clearDeviceAdminActivation()
        }

        // 1. Settings-page anti-tamper guard (blocks uninstall, force-stop, Device Admin, Accessibility & overlay escape).
        if (lock.isEnabled() && !lock.isOwnerUnlocked() && SettingsGuard.isGuardedHostPackage(pkg)) {
            if (lock.isDeviceAdminActivationAllowed()) return
            val evText = event.text.joinToString(" ")
            val tamper = runCatching { SettingsGuard.detectTamperTarget(pkg, rootInActiveWindow, evText) }.getOrNull()
            if (tamper != null && now - lastTamperBounceMs >= 800L) {
                lastTamperBounceMs = now
                lock.recordAlert("tamper_attempt:$tamper", "Blocked attempt to open $tamper for MuseDive.")
                performGlobalAction(GLOBAL_ACTION_HOME)
                lockOverlay.showTamperPinGate(
                    targetLabel = tamper.replace('_', ' '),
                    hasOwnerPin = lock.hasOwnerPin(),
                    onVerifyPin = lock::verifyOwnerPin,
                )
                return
            }
        }

        // 2. App-lock foreground tracking & Accessibility overlay fallback when embedded server is offline or suspension failed.
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val decision = lock.onForegroundApp(pkg)
            if (decision != null && decision.locked && (!museDive.virtualDisplay.isServerConnected || lock.isOverlayBlocked(pkg))) {
                enforceOverlayBlock(pkg, lock.labelFor(pkg), lock.reasonLabel(decision))
            } else if (decision == null && !SettingsGuard.isGuardedHostPackage(pkg)) {
                lockOverlay.dismiss()
            }
        }
    }

    fun enforceOverlayBlock(packageName: String, label: String, reason: String) {
        val lock = museDive.appLock
        if (lock.isParentDevice()) return
        performGlobalAction(GLOBAL_ACTION_HOME)
        lockOverlay.showBlockedApp(
            appLabel = label,
            reasonText = reason,
            hasOwnerPin = lock.hasOwnerPin(),
            onVerifyPin = lock::verifyOwnerPin,
        )
    }

    override fun onInterrupt() {
        cursor.clear()
        lockOverlay.dismiss()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        val lock = museDive.appLock
        if (lock.isEnabled() && !lock.isOwnerUnlocked()) {
            lock.recordAlert("accessibility_disabled", "MuseDive Accessibility service was turned off without Owner PIN.")
        }
        clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        val lock = museDive.appLock
        if (current === this && lock.isEnabled() && !lock.isOwnerUnlocked()) {
            lock.recordAlert("accessibility_disabled", "MuseDive Accessibility service was stopped without Owner PIN.")
        }
        clear()
        super.onDestroy()
    }

    private fun clear() {
        watchdogHandler.removeCallbacksAndMessages(null)
        cursor.clear()
        lockOverlay.dismiss()
        if (current === this) current = null
    }

    companion object {
        private const val WATCHDOG_CHECK_MS = 3_000L
        private const val PERIODIC_WATCHDOG_MS = 5_000L

        /** The connected service, or null while the owner has it turned off. */
        @Volatile var current: PilotAccessibilityService? = null
            private set
    }
}
