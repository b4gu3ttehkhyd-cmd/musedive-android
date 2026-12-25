// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as Params

internal class CursorMotion(
    val start: Long, private val x0: Float, private val y0: Float,
    val targetX: Float, val targetY: Float, private val travel: Long, val hold: Long,
    val swipe: Boolean = true, val secondTap: Long = 0,
) {
    private fun progress(now: Long): Float {
        val t = ((now - start).toFloat() / travel.coerceAtLeast(1)).coerceIn(0f, 1f)
        return if (swipe) t else 1 - (1 - t) * (1 - t) * (1 - t)
    }
    fun x(now: Long) = x0 + (targetX - x0) * progress(now)
    fun y(now: Long) = y0 + (targetY - y0) * progress(now)
    fun opacity(now: Long) = 1f - ((now - start - hold - FADE_DELAY_MS) / FADE_DURATION_MS.toFloat()).coerceIn(0f, 1f)
    val endTimeMs: Long get() = start + hold + FADE_DELAY_MS + FADE_DURATION_MS

    companion object {
        const val FADE_DELAY_MS = 140L
        const val FADE_DURATION_MS = 220L
    }
}

/** Only the service owns the overlay. Gesture dispatch never waits for the UI thread or an animation. */
class MuseCursor(private val service: PilotAccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val windows by lazy { service.getSystemService(WindowManager::class.java) }
    private var view: Pointer? = null
    private var motion: CursorMotion? = null
    private var frameTask: Runnable? = null
    private var cleanupTask: Runnable? = null

    fun tap(x: Float, y: Float, hold: Long, secondTap: Long = 0) {
        val start = SystemClock.uptimeMillis()
        main.post {
            val old = motion
            show(CursorMotion(start, old?.x(start) ?: x, old?.y(start) ?: y, x, y, TAP_TRAVEL_MS, hold, false, secondTap))
        }
    }

    fun swipe(x: Float, y: Float, endX: Float, endY: Float, duration: Long) {
        val start = SystemClock.uptimeMillis()
        main.post { show(CursorMotion(start, x, y, endX, endY, duration, duration)) }
    }

    private fun show(next: CursorMotion) {
        if (PilotAccessibilityService.current !== service) return
        cancelTimers()
        motion = next
        if (view == null) {
            val pointer = Pointer()
            val flags = Params.FLAG_NOT_TOUCHABLE or Params.FLAG_NOT_FOCUSABLE or
                Params.FLAG_LAYOUT_IN_SCREEN or Params.FLAG_LAYOUT_NO_LIMITS
            val params = Params(Params.MATCH_PARENT, Params.MATCH_PARENT,
                Params.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= 30) {
                    setFitInsetsTypes(0)
                    layoutInDisplayCutoutMode = Params.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            // Losing the service token during a transition must not fail the phone command.
            try {
                windows.addView(pointer, params)
                view = pointer
            } catch (_: WindowManager.BadTokenException) {
                motion = null
                return
            } catch (_: SecurityException) {
                motion = null
                return
            } catch (_: WindowManager.InvalidDisplayException) {
                motion = null
                return
            }
        }
        view?.apply {
            alpha = 1f
            visibility = View.VISIBLE
            invalidate()
        }

        val tick = object : Runnable {
            override fun run() {
                if (motion !== next) return
                val v = view ?: return
                val a = next.opacity(SystemClock.uptimeMillis())
                if (a <= 0f) {
                    removeOverlay()
                    return
                }
                v.alpha = a
                v.invalidate()
                main.postDelayed(this, FRAME_MS)
            }
        }
        val cleanup = Runnable {
            if (motion === next) removeOverlay()
        }
        frameTask = tick
        cleanupTask = cleanup
        val remaining = (next.endTimeMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        main.postDelayed(tick, FRAME_MS)
        main.postDelayed(cleanup, remaining + CLEANUP_MARGIN_MS)
    }

    fun clear() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeOverlay()
        } else {
            main.post(::removeOverlay)
        }
    }

    private fun cancelTimers() {
        frameTask?.let(main::removeCallbacks)
        cleanupTask?.let(main::removeCallbacks)
        frameTask = null
        cleanupTask = null
    }

    private fun removeOverlay() {
        cancelTimers()
        motion = null
        val current = view ?: return
        view = null
        current.alpha = 0f
        current.visibility = View.GONE
        runCatching { windows.removeViewImmediate(current) }
            .onFailure { runCatching { windows.removeView(current) } }
    }

    private inner class Pointer : View(service) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
        private val origin = IntArray(2)
        private val density = resources.displayMetrics.density
        private val arrow = Path().apply {
            moveTo(0f, 0f)
            lineTo(2.5f, 16f)
            lineTo(6.5f, 12f)
            lineTo(9.5f, 18.5f)
            lineTo(12.5f, 17f)
            lineTo(9.5f, 10.5f)
            lineTo(15f, 10f)
            close()
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isFocusable = false
        }

        override fun onDraw(canvas: Canvas) {
            val m = motion ?: return
            val now = SystemClock.uptimeMillis()
            if (m.opacity(now) <= 0f) return
            getLocationOnScreen(origin)
            canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
            canvas.scale(density, density)
            if (!m.swipe) {
                ripple(canvas, m, now - m.start)
                if (m.secondTap > 0) ripple(canvas, m, now - m.start - m.secondTap)
            }
            val x = m.x(now) / density
            val y = m.y(now) / density
            canvas.translate(x, y)
            canvas.scale(if (x + 17 > width / density) -1f else 1f, if (y + 20 > height / density) -1f else 1f)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f
            paint.color = Color.WHITE
            paint.alpha = 230
            canvas.drawPath(arrow, paint)
            paint.style = Paint.Style.FILL
            paint.color = CURSOR_BLACK
            paint.alpha = 255
            canvas.drawPath(arrow, paint)
        }

        private fun ripple(canvas: Canvas, m: CursorMotion, age: Long) {
            if (age !in 0..RIPPLE_MS) return
            val t = age / RIPPLE_MS.toFloat()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f - 0.8f * t
            paint.color = CURSOR_BLACK
            paint.alpha = (140 * (1 - t)).toInt()
            canvas.drawCircle(m.targetX / density, m.targetY / density, 3f + 11f * t * (2 - t), paint)
        }
    }

    private companion object {
        const val CURSOR_BLACK = 0xFF111111.toInt()
        const val TAP_TRAVEL_MS = 80L
        const val RIPPLE_MS = 180L
        const val FRAME_MS = 16L
        const val CLEANUP_MARGIN_MS = 32L
    }
}
