// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.content.Context
import android.graphics.Point as AndroidPoint
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import gg.neighbor.musedive.core.command.Point
import gg.neighbor.musedive.vdisplay.VirtualDisplayController

/**
 * The target display (system bars included), in pixels and dp; Muse's coordinates are dp. Read from the
 * DisplayManager, or from the active virtual display when Background Display mode is enabled.
 */
class DisplayInfo(
    private val context: Context,
    private val activeVirtual: () -> VirtualDisplayController? = { null },
) {
    fun density(): Float = activeVirtual()?.let { vd ->
        metricsFor(vd.activeDisplayId.value)?.density ?: vd.density
    } ?: metrics().density

    fun sizePx(): AndroidPoint = activeVirtual()?.let { vd ->
        metricsFor(vd.activeDisplayId.value)?.let { AndroidPoint(it.widthPixels, it.heightPixels) }
            ?: AndroidPoint(vd.widthPx, vd.heightPx)
    } ?: metrics().let { AndroidPoint(it.widthPixels, it.heightPixels) }

    fun sizeDp(): Point {
        val px = sizePx()
        val d = density().toDouble()
        return Point(px.x / d, px.y / d)
    }

    fun sizeDpFor(displayId: Int, fallbackVirtual: VirtualDisplayController? = null): Point {
        val m = metricsFor(displayId)
        if (m != null) return Point(m.widthPixels / m.density.toDouble(), m.heightPixels / m.density.toDouble())
        if (displayId == Display.DEFAULT_DISPLAY) {
            val def = metrics()
            if (def.density > 0f) return Point(def.widthPixels / def.density.toDouble(), def.heightPixels / def.density.toDouble())
            return Point(0.0, 0.0)
        }
        return fallbackVirtual?.let { Point(it.widthPx / it.density.toDouble(), it.heightPx / it.density.toDouble()) }
            ?: Point(0.0, 0.0)
    }

    fun toPx(dp: Double): Float = (dp * density()).toFloat()

    private fun metricsFor(displayId: Int?): DisplayMetrics? {
        if (displayId == null) return null
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId) ?: return null
        return DisplayMetrics().also {
            @Suppress("DEPRECATION")
            display.getRealMetrics(it)
        }.takeIf { it.widthPixels > 0 && it.heightPixels > 0 && it.density > 0f }
    }

    private fun metrics(): DisplayMetrics {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return DisplayMetrics().also {
            @Suppress("DEPRECATION")
            display.getRealMetrics(it)
        }
    }
}
