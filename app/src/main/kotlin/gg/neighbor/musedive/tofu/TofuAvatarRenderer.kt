// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import gg.neighbor.musedive.avatar.MuseClock
import gg.neighbor.musedive.avatar.MuseLook
import gg.neighbor.musedive.avatar.MuseMode
import gg.neighbor.musedive.avatar.MusePose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Warm, expressive accent colour for Tofu's current look (never null). */
fun tofuAccent(
    look: MuseLook,
    continuousListening: Boolean = false,
    continuousMuted: Boolean = false,
    wakeStandby: Boolean = false,
): Color = when {
    continuousMuted && look.mode == MuseMode.IDLE -> Color(0xFFE0A458)
    continuousListening && look.mode == MuseMode.IDLE -> Color(0xFF4CD4A0)
    wakeStandby && look.mode == MuseMode.IDLE -> Color(0xFF69B8F7)
    look.working && look.mode == MuseMode.THINKING -> Color(0xFFFFB54D)
    else -> when (look.mode) {
        MuseMode.IDLE -> Color(0xFFFFA896)
        MuseMode.LISTENING -> Color(0xFF4CD4A0)
        MuseMode.THINKING -> Color(0xFFFFCA6B)
        MuseMode.SPEAKING -> Color(0xFFFF7DA3)
        MuseMode.BOOT -> Color(0xFF9AC8FF)
        MuseMode.ERROR -> Color(0xFFFF6B6B)
        MuseMode.OFF -> Color(0xFF8A8A96)
    }
}

fun tofuAccentArgb(
    look: MuseLook,
    continuousListening: Boolean = false,
    continuousMuted: Boolean = false,
    wakeStandby: Boolean = false,
): Int {
    val c = tofuAccent(look, continuousListening, continuousMuted, wakeStandby)
    return AndroidColor.argb(255, (c.red * 255).toInt(), (c.green * 255).toInt(), (c.blue * 255).toInt())
}

/**
 * Composable view of Tofu (or Jeffrey's imported custom avatar) for HomeScreen and Details preview.
 */
@Composable
fun TofuAvatar(
    look: MuseLook,
    modifier: Modifier = Modifier,
    still: Boolean = false,
    cheers: Int = 0,
    continuousListening: Boolean = false,
    continuousMuted: Boolean = false,
    wakeStandby: Boolean = false,
    customPack: CustomAvatarPack? = null,
    showPanelBackdrop: Boolean = true,
) {
    val frozen = still || !ValueAnimator.areAnimatorsEnabled()
    val renderer = remember { TofuAvatarRenderer() }
    val clock = remember { MuseClock() }
    val current by rememberUpdatedState(look)
    var frame by remember { mutableIntStateOf(0) }
    var pose by remember { mutableStateOfPose(MusePose.still(look)) }

    if (frozen) {
        pose = MusePose.still(look)
    } else {
        LaunchedEffect(cheers) {
            if (cheers != 0) clock.cheer(withFrameNanos { it } / 1_000_000_000.0)
        }
        LaunchedEffect(Unit) {
            while (true) {
                val time = withFrameNanos { it } / 1_000_000_000.0
                if (clock.hasFrame(time)) continue
                pose = clock.pose(current, time)
                frame++
            }
        }
    }

    Canvas(modifier) {
        @Suppress("UNUSED_EXPRESSION")
        frame // read to invalidate Canvas on each frame
        drawIntoCanvas { canvas ->
            renderer.draw(
                canvas = canvas.nativeCanvas,
                width = size.width,
                height = size.height,
                pose = pose,
                peeking = false,
                peekLeft = false,
                continuousListening = continuousListening,
                continuousMuted = continuousMuted,
                wakeStandby = wakeStandby,
                customPack = customPack,
                panelBackdrop = showPanelBackdrop,
            )
        }
    }
}

private fun mutableStateOfPose(initial: MusePose) = androidx.compose.runtime.mutableStateOf(initial)

/**
 * Lightweight pure-Canvas character renderer for Tofu (a cheerful girl assistant in a cozy normal outfit)
 * plus custom imported single images or sprite packs. Reused by both HomeScreen/Details and the floating overlay.
 */
class TofuAvatarRenderer {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val clipPath = Path()

    fun draw(
        canvas: Canvas,
        width: Float,
        height: Float,
        pose: MusePose,
        peeking: Boolean = false,
        peekLeft: Boolean = false,
        continuousListening: Boolean = false,
        continuousMuted: Boolean = false,
        wakeStandby: Boolean = false,
        customPack: CustomAvatarPack? = null,
        panelBackdrop: Boolean = false,
    ) {
        val side = minOf(width, height)
        if (side <= 0f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = side * 0.44f

        if (panelBackdrop) {
            paint.style = Paint.Style.FILL
            paint.color = AndroidColor.rgb(20, 21, 28)
            canvas.drawRect(0f, 0f, width, height, paint)
        }

        val activeListening = pose.mode == MuseMode.LISTENING || (continuousListening && pose.mode == MuseMode.IDLE && !continuousMuted)
        val inWakeStandby = wakeStandby && pose.mode == MuseMode.IDLE && !activeListening && !continuousMuted
        val t = pose.time.toDouble()

        // Outer soft status halo (listening / wake standby / speaking / thinking / muted)
        if (!peeking && (activeListening || inWakeStandby || pose.mode == MuseMode.SPEAKING || pose.mode == MuseMode.THINKING || continuousMuted)) {
            val haloPulse = when {
                activeListening -> (0.55f + 0.45f * sin(t * 2.0 * PI * 1.15).toFloat()).coerceIn(0f, 1f)
                inWakeStandby -> (0.28f + 0.25f * sin(t * 2.0 * PI * 0.55).toFloat()).coerceIn(0f, 1f)
                pose.mode == MuseMode.SPEAKING -> (0.35f + 0.65f * pose.level).coerceIn(0f, 1f)
                else -> (0.4f + 0.3f * sin(t * 2.0 * PI * 0.8).toFloat()).coerceIn(0f, 1f)
            }
            val accent = tofuAccentArgb(
                MuseLook(pose.mode, pose.working, pose.level),
                continuousListening = continuousListening,
                continuousMuted = continuousMuted,
                wakeStandby = inWakeStandby,
            )
            paint.style = Paint.Style.FILL
            paint.color = withAlpha(accent, (40 + 56 * haloPulse).toInt())
            canvas.drawCircle(cx, cy, r * (1.03f + 0.08f * haloPulse), paint)
        }

        // Circular portrait medallion with soft cream/warm background
        canvas.save()
        if (peeking) {
            val shiftX = if (peekLeft) -side * 0.24f else side * 0.24f
            canvas.translate(shiftX, 0f)
        }

        val dimAlpha = if (pose.mode == MuseMode.OFF) 165 else 255
        paint.style = Paint.Style.FILL
        paint.color = if (pose.mode == MuseMode.OFF) AndroidColor.argb(dimAlpha, 42, 44, 54)
        else AndroidColor.argb(246, 255, 248, 242)
        canvas.drawCircle(cx, cy, r, paint)

        // Subtle inner rim
        stroke.strokeWidth = (side * 0.025f).coerceAtLeast(1.5f)
        stroke.color = if (activeListening) AndroidColor.argb(225, 76, 212, 160)
        else if (inWakeStandby) AndroidColor.argb(215, 105, 184, 247)
        else if (continuousMuted && pose.mode == MuseMode.IDLE) AndroidColor.argb(220, 224, 164, 88)
        else if (pose.mode == MuseMode.SPEAKING) AndroidColor.argb(230, 255, 125, 163)
        else AndroidColor.argb(190, 240, 218, 206)
        canvas.drawCircle(cx, cy, r - stroke.strokeWidth * 0.5f, stroke)

        // Clip inside medallion for character / custom image
        clipPath.reset()
        clipPath.addCircle(cx, cy, r - stroke.strokeWidth, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)

        val breath = sin(t * 2.0 * PI * 0.45).toFloat()
        val hop = -pose.happy * side * 0.06f
        val talkBounce = if (pose.mode == MuseMode.SPEAKING) -pose.level * side * 0.018f else 0f
        val bobY = breath * side * 0.012f + hop + talkBounce

        if (customPack != null) {
            drawCustomAvatar(canvas, cx, cy, r, pose, bobY, customPack)
        } else {
            drawBuiltInTofu(canvas, cx, cy + bobY, r, pose, t, activeListening)
        }

        canvas.restore() // end clip

        // Thinking dots above right side
        if (!peeking && pose.mode == MuseMode.THINKING) {
            for (i in 0..2) {
                val bounce = abs(sin(t * 4.2 - i * 0.7)).toFloat()
                paint.style = Paint.Style.FILL
                paint.color = if (pose.working) AndroidColor.rgb(255, 181, 77) else AndroidColor.rgb(255, 210, 118)
                canvas.drawCircle(
                    cx + r * (0.48f + i * 0.16f),
                    cy - r * (0.64f + bounce * 0.10f),
                    r * 0.075f,
                    paint,
                )
            }
        }

        // Clear hands-free listening / wake-standby / muted badge at bottom-right
        if (!peeking && (activeListening || inWakeStandby || continuousMuted)) {
            val badgeR = r * 0.24f
            val bx = cx + r * 0.68f
            val by = cy + r * 0.66f
            paint.style = Paint.Style.FILL
            paint.color = AndroidColor.rgb(24, 26, 34)
            canvas.drawCircle(bx, by, badgeR * 1.15f, paint)
            paint.color = when {
                continuousMuted && pose.mode == MuseMode.IDLE -> AndroidColor.rgb(224, 164, 88)
                inWakeStandby -> AndroidColor.rgb(105, 184, 247)
                else -> AndroidColor.rgb(76, 212, 160)
            }
            canvas.drawCircle(bx, by, badgeR * 0.92f, paint)

            // Tiny microphone glyph inside badge
            paint.color = AndroidColor.rgb(20, 24, 30)
            val mw = badgeR * 0.34f
            val mh = badgeR * 0.52f
            rect.set(bx - mw, by - mh * 0.78f, bx + mw, by + mh * 0.32f)
            canvas.drawRoundRect(rect, mw, mw, paint)
            stroke.color = AndroidColor.rgb(20, 24, 30)
            stroke.strokeWidth = (badgeR * 0.16f).coerceAtLeast(1.2f)
            rect.set(bx - mw * 1.45f, by - mh * 0.15f, bx + mw * 1.45f, by + mh * 0.65f)
            canvas.drawArc(rect, 0f, 180f, false, stroke)
            canvas.drawLine(bx, by + mh * 0.65f, bx, by + mh * 0.95f, stroke)

            if (continuousMuted && pose.mode == MuseMode.IDLE) {
                stroke.color = AndroidColor.rgb(180, 36, 36)
                stroke.strokeWidth = (badgeR * 0.22f).coerceAtLeast(1.5f)
                canvas.drawLine(bx - badgeR * 0.6f, by - badgeR * 0.6f, bx + badgeR * 0.6f, by + badgeR * 0.6f, stroke)
            }
        }

        canvas.restore()
    }

    private fun drawCustomAvatar(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        pose: MusePose,
        bobY: Float,
        pack: CustomAvatarPack,
    ) {
        val frame = selectCustomFrame(pack, pose)
        val scaleBoost = if (pack.isSingleImage && pose.mode == MuseMode.SPEAKING) 1f + pose.level * 0.045f else 1f
        val drawR = r * scaleBoost
        val bmpAspect = frame.width.toFloat() / frame.height.coerceAtLeast(1)
        val drawW: Float
        val drawH: Float
        if (bmpAspect >= 1f) {
            drawH = drawR * 2f
            drawW = drawH * bmpAspect
        } else {
            drawW = drawR * 2f
            drawH = drawW / bmpAspect
        }
        rect.set(cx - drawW * 0.5f, cy + bobY - drawH * 0.5f, cx + drawW * 0.5f, cy + bobY + drawH * 0.5f)
        bitmapPaint.alpha = if (pose.mode == MuseMode.OFF) 150 else 255
        canvas.drawBitmap(frame, null, rect, bitmapPaint)

        // Subtle mouth-level sparkle bar at bottom for single-image imports while speaking
        if (pack.isSingleImage && pose.mode == MuseMode.SPEAKING) {
            paint.style = Paint.Style.FILL
            paint.color = AndroidColor.argb(190, 255, 125, 163)
            val barW = r * (0.28f + 0.42f * pose.level)
            val barH = r * 0.09f
            rect.set(cx - barW * 0.5f, cy + r * 0.68f, cx + barW * 0.5f, cy + r * 0.68f + barH)
            canvas.drawRoundRect(rect, barH, barH, paint)
        }
    }

    private fun drawBuiltInTofu(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        pose: MusePose,
        t: Double,
        activeListening: Boolean,
    ) {
        val tilt = when (pose.mode) {
            MuseMode.LISTENING -> 3.5f * sin(t * 2.2).toFloat()
            MuseMode.THINKING -> -5f
            MuseMode.SPEAKING -> 2.2f * sin(t * 4.5).toFloat()
            MuseMode.IDLE -> 1.4f * sin(t * 1.1).toFloat()
            else -> 0f
        }
        canvas.save()
        canvas.rotate(tilt, cx, cy + r * 0.25f)

        // Soft warm background blush gradient-like circle inside portrait
        paint.style = Paint.Style.FILL
        paint.color = if (activeListening) AndroidColor.rgb(232, 252, 244)
        else if (pose.mode == MuseMode.SPEAKING) AndroidColor.rgb(255, 240, 245)
        else AndroidColor.rgb(255, 246, 238)
        canvas.drawCircle(cx, cy, r * 1.05f, paint)

        // 1. Back hair (warm chestnut bob reaching shoulders)
        val hairDark = AndroidColor.rgb(92, 60, 48)
        val hairMid = AndroidColor.rgb(122, 82, 64)
        val hairLight = AndroidColor.rgb(164, 118, 94)

        paint.color = hairDark
        rect.set(cx - r * 0.68f, cy - r * 0.68f, cx + r * 0.68f, cy + r * 0.66f)
        canvas.drawRoundRect(rect, r * 0.56f, r * 0.52f, paint)

        // 2. Normal everyday outfit: cozy cream cardigan over soft sage/sky collared tee
        val cardigan = AndroidColor.rgb(246, 233, 214)
        val cardiganShade = AndroidColor.rgb(225, 206, 182)
        val innerShirt = AndroidColor.rgb(184, 224, 212)
        val collarWhite = AndroidColor.rgb(255, 253, 249)

        // Shoulders / cardigan body
        paint.color = cardigan
        rect.set(cx - r * 0.78f, cy + r * 0.44f, cx + r * 0.78f, cy + r * 1.24f)
        canvas.drawRoundRect(rect, r * 0.46f, r * 0.46f, paint)

        // Cardigan subtle outline
        stroke.color = cardiganShade
        stroke.strokeWidth = (r * 0.03f).coerceAtLeast(1f)
        canvas.drawRoundRect(rect, r * 0.46f, r * 0.46f, stroke)

        // Inner pastel tee V-opening
        path.reset()
        path.moveTo(cx - r * 0.28f, cy + r * 0.46f)
        path.lineTo(cx, cy + r * 0.92f)
        path.lineTo(cx + r * 0.28f, cy + r * 0.46f)
        path.close()
        paint.color = innerShirt
        canvas.drawPath(path, paint)

        // Cute rounded collar petals
        paint.color = collarWhite
        path.reset()
        path.moveTo(cx - r * 0.26f, cy + r * 0.44f)
        path.quadTo(cx - r * 0.22f, cy + r * 0.64f, cx - r * 0.03f, cy + r * 0.58f)
        path.lineTo(cx - r * 0.10f, cy + r * 0.44f)
        path.close()
        canvas.drawPath(path, paint)

        path.reset()
        path.moveTo(cx + r * 0.26f, cy + r * 0.44f)
        path.quadTo(cx + r * 0.22f, cy + r * 0.64f, cx + r * 0.03f, cy + r * 0.58f)
        path.lineTo(cx + r * 0.10f, cy + r * 0.44f)
        path.close()
        canvas.drawPath(path, paint)

        // Small cute bow/tie accent at collar
        paint.color = AndroidColor.rgb(245, 146, 152)
        canvas.drawCircle(cx, cy + r * 0.60f, r * 0.055f, paint)

        // 3. Neck & head (warm soft skin)
        val skin = AndroidColor.rgb(255, 228, 208)
        val skinShade = AndroidColor.rgb(242, 206, 184)
        paint.color = skinShade
        rect.set(cx - r * 0.13f, cy + r * 0.28f, cx + r * 0.13f, cy + r * 0.54f)
        canvas.drawRoundRect(rect, r * 0.08f, r * 0.08f, paint)

        // Ears
        paint.color = skin
        canvas.drawCircle(cx - r * 0.49f, cy + r * 0.04f, r * 0.10f, paint)
        canvas.drawCircle(cx + r * 0.49f, cy + r * 0.04f, r * 0.10f, paint)

        // Face oval
        paint.color = skin
        rect.set(cx - r * 0.49f, cy - r * 0.52f, cx + r * 0.49f, cy + r * 0.42f)
        canvas.drawOval(rect, paint)

        // 4. Cheek blush
        paint.color = AndroidColor.argb(if (pose.mode == MuseMode.SPEAKING) 135 else 95, 255, 148, 158)
        rect.set(cx - r * 0.37f, cy + r * 0.08f, cx - r * 0.19f, cy + r * 0.19f)
        canvas.drawOval(rect, paint)
        rect.set(cx + r * 0.19f, cy + r * 0.08f, cx + r * 0.37f, cy + r * 0.19f)
        canvas.drawOval(rect, paint)

        // 5. Eyes (periodic natural blink + state expressions)
        val blinkPhase = (t % 3.6)
        val blinking = pose.mode == MuseMode.IDLE && blinkPhase in 3.38..3.52
        val eyeY = cy - r * 0.03f
        val eyeDx = r * 0.21f
        val eyeR = r * 0.105f
        val pupilShiftX = if (pose.mode == MuseMode.THINKING) r * 0.035f else 0f
        val pupilShiftY = if (pose.mode == MuseMode.THINKING) -r * 0.025f else 0f

        when {
            pose.mode == MuseMode.OFF -> {
                // Sleeping curved lashes
                stroke.color = hairDark
                stroke.strokeWidth = (r * 0.042f).coerceAtLeast(1.5f)
                rect.set(cx - eyeDx - eyeR, eyeY - eyeR * 0.4f, cx - eyeDx + eyeR, eyeY + eyeR * 0.7f)
                canvas.drawArc(rect, 15f, 150f, false, stroke)
                rect.set(cx + eyeDx - eyeR, eyeY - eyeR * 0.4f, cx + eyeDx + eyeR, eyeY + eyeR * 0.7f)
                canvas.drawArc(rect, 15f, 150f, false, stroke)
            }
            blinking || pose.happy > 0.35f -> {
                // Happy / blinking curved upward arcs
                stroke.color = hairDark
                stroke.strokeWidth = (r * 0.046f).coerceAtLeast(1.5f)
                rect.set(cx - eyeDx - eyeR, eyeY - eyeR * 0.35f, cx - eyeDx + eyeR, eyeY + eyeR * 0.85f)
                canvas.drawArc(rect, 195f, 150f, false, stroke)
                rect.set(cx + eyeDx - eyeR, eyeY - eyeR * 0.35f, cx + eyeDx + eyeR, eyeY + eyeR * 0.85f)
                canvas.drawArc(rect, 195f, 150f, false, stroke)
            }
            else -> {
                val eyeScaleY = if (activeListening) 1.12f else 1.0f
                for (sign in intArrayOf(-1, 1)) {
                    val ex = cx + sign * eyeDx
                    // Eye white
                    paint.color = AndroidColor.WHITE
                    rect.set(ex - eyeR * 1.05f, eyeY - eyeR * 1.05f * eyeScaleY, ex + eyeR * 1.05f, eyeY + eyeR * 1.05f * eyeScaleY)
                    canvas.drawOval(rect, paint)
                    // Iris (warm dark cocoa-amber)
                    paint.color = AndroidColor.rgb(74, 52, 46)
                    val ir = eyeR * 0.86f
                    canvas.drawCircle(ex + pupilShiftX, eyeY + pupilShiftY, ir, paint)
                    // Lower iris warm catchlight
                    paint.color = AndroidColor.rgb(156, 112, 92)
                    canvas.drawCircle(ex + pupilShiftX, eyeY + pupilShiftY + ir * 0.38f, ir * 0.42f, paint)
                    // Bright anime sparkle highlights
                    paint.color = AndroidColor.WHITE
                    canvas.drawCircle(ex + pupilShiftX - ir * 0.32f, eyeY + pupilShiftY - ir * 0.32f, ir * 0.30f, paint)
                    canvas.drawCircle(ex + pupilShiftX + ir * 0.28f, eyeY + pupilShiftY + ir * 0.22f, ir * 0.14f, paint)
                    // Upper lash line
                    stroke.color = hairDark
                    stroke.strokeWidth = (r * 0.042f).coerceAtLeast(1.5f)
                    rect.set(ex - eyeR * 1.12f, eyeY - eyeR * 1.12f * eyeScaleY, ex + eyeR * 1.12f, eyeY + eyeR * 0.9f * eyeScaleY)
                    canvas.drawArc(rect, 198f, 144f, false, stroke)
                }
            }
        }

        // Eyebrows (expressive for error/thinking/listening)
        stroke.color = hairMid
        stroke.strokeWidth = (r * 0.028f).coerceAtLeast(1.1f)
        val browY = eyeY - eyeR * 1.55f
        if (pose.mode == MuseMode.ERROR) {
            canvas.drawLine(cx - eyeDx - eyeR * 0.7f, browY + r * 0.03f, cx - eyeDx + eyeR * 0.5f, browY - r * 0.03f, stroke)
            canvas.drawLine(cx + eyeDx - eyeR * 0.5f, browY - r * 0.03f, cx + eyeDx + eyeR * 0.7f, browY + r * 0.03f, stroke)
        } else {
            val lift = if (activeListening) -r * 0.03f else 0f
            canvas.drawLine(cx - eyeDx - eyeR * 0.65f, browY + lift, cx - eyeDx + eyeR * 0.55f, browY - r * 0.015f + lift, stroke)
            canvas.drawLine(cx + eyeDx - eyeR * 0.55f, browY - r * 0.015f + lift, cx + eyeDx + eyeR * 0.65f, browY + lift, stroke)
        }

        // 6. Animated Mouth (idle smile, speaking lip-sync, listening attentive, thinking, error)
        val mouthY = cy + r * 0.22f
        when (pose.mode) {
            MuseMode.SPEAKING -> {
                val open = (0.18f + 0.82f * pose.level).coerceIn(0.15f, 1.0f)
                val mw = r * (0.12f + 0.05f * open)
                val mh = r * (0.04f + 0.13f * open)
                // Warm open mouth
                paint.color = AndroidColor.rgb(188, 84, 96)
                rect.set(cx - mw, mouthY - mh * 0.45f, cx + mw, mouthY + mh * 0.85f)
                canvas.drawRoundRect(rect, mh, mh, paint)
                // Cute pink tongue hint when open wide
                if (open > 0.42f) {
                    paint.color = AndroidColor.rgb(245, 146, 158)
                    rect.set(cx - mw * 0.62f, mouthY + mh * 0.18f, cx + mw * 0.62f, mouthY + mh * 0.82f)
                    canvas.drawOval(rect, paint)
                }
                // Upper lip outline
                stroke.color = AndroidColor.rgb(138, 70, 74)
                stroke.strokeWidth = (r * 0.028f).coerceAtLeast(1.1f)
                canvas.drawLine(cx - mw * 0.9f, mouthY - mh * 0.35f, cx + mw * 0.9f, mouthY - mh * 0.35f, stroke)
            }
            MuseMode.LISTENING -> {
                // Cheerful attentive slight open smile
                stroke.color = AndroidColor.rgb(150, 82, 84)
                stroke.strokeWidth = (r * 0.036f).coerceAtLeast(1.3f)
                rect.set(cx - r * 0.11f, mouthY - r * 0.05f, cx + r * 0.11f, mouthY + r * 0.09f)
                canvas.drawArc(rect, 12f, 156f, false, stroke)
            }
            MuseMode.THINKING -> {
                // Cute curious small "o" mouth
                paint.color = AndroidColor.rgb(212, 114, 120)
                canvas.drawCircle(cx + r * 0.02f, mouthY + r * 0.02f, r * 0.052f, paint)
            }
            MuseMode.ERROR -> {
                // Small surprised worried mouth
                stroke.color = AndroidColor.rgb(150, 82, 84)
                stroke.strokeWidth = (r * 0.034f).coerceAtLeast(1.3f)
                rect.set(cx - r * 0.09f, mouthY, cx + r * 0.09f, mouthY + r * 0.10f)
                canvas.drawArc(rect, 200f, 140f, false, stroke)
            }
            MuseMode.OFF -> {
                // Peaceful tiny resting smile
                stroke.color = AndroidColor.rgb(156, 98, 98)
                stroke.strokeWidth = (r * 0.03f).coerceAtLeast(1.2f)
                canvas.drawLine(cx - r * 0.07f, mouthY + r * 0.02f, cx + r * 0.07f, mouthY + r * 0.02f, stroke)
            }
            else -> {
                // Cheerful idle smile
                stroke.color = AndroidColor.rgb(152, 82, 84)
                stroke.strokeWidth = (r * 0.036f).coerceAtLeast(1.3f)
                rect.set(cx - r * 0.12f, mouthY - r * 0.06f, cx + r * 0.12f, mouthY + r * 0.08f)
                canvas.drawArc(rect, 16f, 148f, false, stroke)
            }
        }

        // 7. Front hair (soft bangs, side framing locks, hair highlight, cute white tofu hairclip!)
        paint.color = hairMid
        // Top crown dome
        rect.set(cx - r * 0.56f, cy - r * 0.68f, cx + r * 0.56f, cy + r * 0.08f)
        canvas.drawArc(rect, 180f, 180f, true, paint)

        // Side locks framing cheeks
        path.reset()
        path.moveTo(cx - r * 0.56f, cy - r * 0.30f)
        path.quadTo(cx - r * 0.58f, cy + r * 0.28f, cx - r * 0.42f, cy + r * 0.46f)
        path.quadTo(cx - r * 0.38f, cy + r * 0.10f, cx - r * 0.43f, cy - r * 0.28f)
        path.close()
        canvas.drawPath(path, paint)

        path.reset()
        path.moveTo(cx + r * 0.56f, cy - r * 0.30f)
        path.quadTo(cx + r * 0.58f, cy + r * 0.28f, cx + r * 0.42f, cy + r * 0.46f)
        path.quadTo(cx + r * 0.38f, cy + r * 0.10f, cx + r * 0.43f, cy - r * 0.28f)
        path.close()
        canvas.drawPath(path, paint)

        // Soft parted bangs
        path.reset()
        path.moveTo(cx - r * 0.48f, cy - r * 0.34f)
        path.quadTo(cx - r * 0.30f, cy - r * 0.10f, cx - r * 0.16f, cy - r * 0.22f)
        path.quadTo(cx - r * 0.04f, cy - r * 0.08f, cx + r * 0.10f, cy - r * 0.24f)
        path.quadTo(cx + r * 0.28f, cy - r * 0.08f, cx + r * 0.48f, cy - r * 0.32f)
        path.lineTo(cx + r * 0.46f, cy - r * 0.52f)
        path.lineTo(cx - r * 0.46f, cy - r * 0.52f)
        path.close()
        canvas.drawPath(path, paint)

        // Hair highlight ribbon
        stroke.color = withAlpha(hairLight, 150)
        stroke.strokeWidth = (r * 0.045f).coerceAtLeast(1.5f)
        rect.set(cx - r * 0.36f, cy - r * 0.54f, cx + r * 0.36f, cy - r * 0.24f)
        canvas.drawArc(rect, 205f, 130f, false, stroke)

        // Cute tiny white tofu-cube hairclip on her left side!
        val clipX = cx + r * 0.34f
        val clipY = cy - r * 0.32f
        canvas.save()
        canvas.rotate(14f, clipX, clipY)
        paint.color = AndroidColor.rgb(255, 253, 248)
        rect.set(clipX - r * 0.11f, clipY - r * 0.065f, clipX + r * 0.11f, clipY + r * 0.065f)
        canvas.drawRoundRect(rect, r * 0.035f, r * 0.035f, paint)
        stroke.color = AndroidColor.rgb(232, 202, 186)
        stroke.strokeWidth = (r * 0.02f).coerceAtLeast(1f)
        canvas.drawRoundRect(rect, r * 0.035f, r * 0.035f, stroke)
        // Tiny smiling dots on the tofu clip
        paint.color = AndroidColor.rgb(122, 82, 64)
        canvas.drawCircle(clipX - r * 0.035f, clipY, r * 0.014f, paint)
        canvas.drawCircle(clipX + r * 0.035f, clipY, r * 0.014f, paint)
        canvas.restore()

        // Cute subtle ahoge (top hair sprout) swaying gently
        val sway = (cos(t * 2.1) * r * 0.04).toFloat()
        stroke.color = hairMid
        stroke.strokeWidth = (r * 0.04f).coerceAtLeast(1.4f)
        path.reset()
        path.moveTo(cx, cy - r * 0.66f)
        path.quadTo(cx + r * 0.08f + sway, cy - r * 0.84f, cx + r * 0.18f + sway, cy - r * 0.72f)
        canvas.drawPath(path, stroke)

        canvas.restore()
    }

    private fun selectCustomFrame(pack: CustomAvatarPack, pose: MusePose): Bitmap {
        val list = when (pose.mode) {
            MuseMode.SPEAKING -> pack.talk.ifEmpty { pack.idle }
            MuseMode.LISTENING -> pack.listen.ifEmpty { pack.idle }
            MuseMode.THINKING -> pack.think.ifEmpty { pack.idle }
            MuseMode.OFF -> pack.off.ifEmpty { pack.idle }
            MuseMode.ERROR -> pack.error.ifEmpty { pack.idle }
            else -> {
                val blinking = pack.blink.isNotEmpty() && (pose.time.toDouble() % 3.6) in 3.38..3.52
                if (blinking) pack.blink else pack.idle
            }
        }
        if (list.size <= 1) return list.first()
        val index = if (pose.mode == MuseMode.SPEAKING && pack.talk.size > 1) {
            ((pose.level * (list.size - 1) + 0.5f).toInt()).coerceIn(0, list.lastIndex)
        } else {
            ((pose.time * pack.fps).toInt().coerceAtLeast(0)) % list.size
        }
        return list[index]
    }

    private fun withAlpha(argb: Int, alpha: Int): Int =
        (argb and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
}
