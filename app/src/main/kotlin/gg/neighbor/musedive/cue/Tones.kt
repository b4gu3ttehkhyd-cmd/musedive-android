// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.cue

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Short system tones: the start of listening and a finished job when no notification can be shown. */
object Tones {
    @Volatile private var lastPlayedUptimeMs: Long = 0L

    fun listen() = play(ToneGenerator.TONE_PROP_BEEP, 150)

    fun finished() = play(ToneGenerator.TONE_PROP_ACK, 200)

    /** True while an app chime is playing or within its short acoustic decay tail. */
    fun isRecentlyPlaying(windowMs: Long = 400L): Boolean {
        val last = lastPlayedUptimeMs
        return last > 0L && (SystemClock.uptimeMillis() - last) < windowMs
    }

    private fun play(tone: Int, ms: Int) {
        lastPlayedUptimeMs = SystemClock.uptimeMillis()
        runCatching {
            val generator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, VOLUME)
            generator.startTone(tone, ms)
            Handler(Looper.getMainLooper()).postDelayed({ generator.release() }, ms + 100L)
        }
    }

    /** 0–100; 60 is clearly audible without startling. */
    private const val VOLUME = 60
}
