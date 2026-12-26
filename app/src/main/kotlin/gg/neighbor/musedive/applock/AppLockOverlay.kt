// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen Accessibility overlay (`TYPE_ACCESSIBILITY_OVERLAY`, no extra SYSTEM_ALERT_WINDOW needed)
 * used both as the fallback lock shield when the embedded Shizuku server is offline and as the Owner PIN gate
 * for guarded Settings pages.
 */
class AppLockOverlay(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val wm by lazy { service.getSystemService(WindowManager::class.java) }
    private var rootView: View? = null

    fun showBlockedApp(appLabel: String, reasonText: String, hasOwnerPin: Boolean, onVerifyPin: (String) -> Boolean) {
        showInternal(
            title = "$appLabel is locked",
            subtitle = reasonText,
            allowPinUnlock = hasOwnerPin,
            onVerifyPin = onVerifyPin,
        )
    }

    fun showTamperPinGate(targetLabel: String, hasOwnerPin: Boolean, onVerifyPin: (String) -> Boolean) {
        showInternal(
            title = "Protected by MuseDive",
            subtitle = "Owner PIN required to open $targetLabel.",
            allowPinUnlock = hasOwnerPin,
            onVerifyPin = onVerifyPin,
        )
    }

    fun dismiss() {
        main.post { dismissNow() }
    }

    private fun showInternal(
        title: String,
        subtitle: String,
        allowPinUnlock: Boolean,
        onVerifyPin: (String) -> Boolean,
    ) {
        main.post {
            dismissNow()
            val dp = service.resources.displayMetrics.density
            fun d(v: Int) = (v * dp).toInt()

            val container = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.parseColor("#F2121216"))
                setPadding(d(28), d(40), d(28), d(40))
            }

            val titleView = TextView(service).apply {
                text = title
                textSize = 22f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            val subView = TextView(service).apply {
                text = subtitle
                textSize = 14f
                setTextColor(Color.parseColor("#C8C8D0"))
                gravity = Gravity.CENTER
                setPadding(0, d(10), 0, d(24))
            }
            container.addView(titleView)
            container.addView(subView)

            if (allowPinUnlock) {
                val pinInput = EditText(service).apply {
                    hint = "Owner PIN"
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#888894"))
                    gravity = Gravity.CENTER
                    setPadding(d(16), d(12), d(16), d(12))
                }
                val errView = TextView(service).apply {
                    textSize = 12f
                    setTextColor(Color.parseColor("#FF6B6B"))
                    gravity = Gravity.CENTER
                    setPadding(0, d(6), 0, d(12))
                }
                val unlockBtn = Button(service).apply {
                    text = "Unlock with Owner PIN (2 min)"
                    setOnClickListener {
                        val pin = pinInput.text?.toString()?.trim().orEmpty()
                        if (onVerifyPin(pin)) {
                            dismissNow()
                        } else {
                            errView.text = "Incorrect Owner PIN"
                            pinInput.setText("")
                        }
                    }
                }
                container.addView(pinInput, LinearLayout.LayoutParams(d(220), LinearLayout.LayoutParams.WRAP_CONTENT))
                container.addView(errView)
                container.addView(unlockBtn, LinearLayout.LayoutParams(d(240), LinearLayout.LayoutParams.WRAP_CONTENT))
            }

            val homeBtn = Button(service).apply {
                text = "Go Home"
                setOnClickListener {
                    dismissNow()
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                }
            }
            val homeParams = LinearLayout.LayoutParams(d(220), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = d(12)
            }
            container.addView(homeBtn, homeParams)

            val flags = if (allowPinUnlock) {
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT,
            )
            runCatching {
                wm.addView(container, lp)
                rootView = container
            }
        }
    }

    private fun dismissNow() {
        val current = rootView ?: return
        rootView = null
        runCatching { wm.removeViewImmediate(current) }
    }
}
