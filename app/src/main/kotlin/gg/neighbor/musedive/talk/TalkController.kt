// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import gg.neighbor.musedive.AppStatus.ContinuousState
import gg.neighbor.musedive.R
import gg.neighbor.musedive.a11y.AccessibilityPhone
import gg.neighbor.musedive.core.cue.TalkPhase
import gg.neighbor.musedive.core.cue.TalkPress
import gg.neighbor.musedive.core.link.GadgetSession
import gg.neighbor.musedive.core.link.VoiceTurn
import gg.neighbor.musedive.cue.Tones
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Spoken turns with Tofu/Muse:
 * - Existing press-Talk mode (avatar tap, Home button, notification, Assist) works unchanged.
 * - Optional continuous hands-free conversation mode listens with VAD in the background while using other apps,
 *   never listening while paused, muted, speaking, or while a privacy-excluded app is on screen.
 */
class TalkController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val session: () -> GadgetSession?,
    private val nodeId: () -> String?,
    private val onReply: (String) -> Unit,
) {
    private val app = context.museDive
    private val status = app.status
    private val prefs = app.prefs
    private val phone = AccessibilityPhone(context)
    private val recorder = VoiceRecorder(context)
    val speaker = ReplySpeaker(context)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val listenFocus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        .build()
    private val turns = AtomicInteger(0)
    private var turn: Job? = null
    private var continuousJob: Job? = null
    @Volatile private var manualTurnActive = false

    init {
        startContinuousWatcher()
    }

    fun press() {
        when (TalkPress.action(status.talk.value)) {
            TalkPress.Action.SEND_NOW -> recorder.finishNow()
            TalkPress.Action.START_LISTENING, TalkPress.Action.NEW_TURN -> startTurn()
        }
    }

    /** Stops any active spoken turn or TTS reply immediately (used by Stop/Pause/Mute). */
    fun stopSpeakingAndTurn() {
        recorder.finishNow()
        speaker.stop()
        turn?.cancel()
        manualTurnActive = false
        status.talk.value = TalkPhase.IDLE
        status.micLevel.value = 0f
    }

    fun shutdown() {
        continuousJob?.cancel()
        turn?.cancel()
        speaker.shutdown()
        status.continuousState.value = ContinuousState.OFF
        status.micLevel.value = 0f
    }

    private fun startTurn() {
        speaker.stop()
        turn?.cancel()
        val id = turns.incrementAndGet()
        manualTurnActive = true
        turn = scope.launch {
            try {
                runManualTurn(id)
            } finally {
                manualTurnActive = false
                audio.abandonAudioFocusRequest(listenFocus)
                if (turns.get() == id) status.talk.value = TalkPhase.IDLE
            }
        }
    }

    private suspend fun runManualTurn(id: Int) {
        status.talk.value = TalkPhase.PREPARING
        if (!recorder.permitted()) return tell(R.string.talk_no_mic)
        val live = withTimeoutOrNull(CONNECT_WAIT_MS) {
            while (session()?.isRegistered != true) delay(POLL_MS)
            session()
        }
        val node = nodeId()
        if (live == null || node == null) return tell(R.string.talk_not_connected)
        val chat = prefs.voiceChat() ?: return tell(R.string.talk_failed)
        audio.requestAudioFocus(listenFocus)
        Tones.listen()
        status.talk.value = TalkPhase.LISTENING
        val note = recorder.record() ?: return tell(R.string.talk_no_mic)
        audio.abandonAudioFocusRequest(listenFocus)
        if (!note.heardSpeech) return tell(R.string.talk_nothing_heard)
        sendAndSpeak(id, live, node, chat, note.pcm)
    }

    private fun startContinuousWatcher() {
        continuousJob?.cancel()
        continuousJob = scope.launch {
            while (isActive) {
                val gate = evaluateContinuousGate()
                status.continuousState.value = gate
                if (gate != ContinuousState.LISTENING) {
                    status.micLevel.value = 0f
                    delay(CONTINUOUS_POLL_MS)
                    continue
                }
                val pcm = recorder.listenContinuous(
                    shouldContinue = {
                        evaluateContinuousGate() == ContinuousState.LISTENING
                    },
                    onLevel = { level -> status.micLevel.value = level },
                    onSpeechStarted = {
                        if (!manualTurnActive && status.talk.value == TalkPhase.IDLE) {
                            status.talk.value = TalkPhase.LISTENING
                        }
                    },
                )
                if (pcm == null || pcm.isEmpty()) {
                    if (!manualTurnActive && status.talk.value == TalkPhase.LISTENING) {
                        status.talk.value = TalkPhase.IDLE
                    }
                    delay(CONTINUOUS_POLL_MS)
                    continue
                }
                // Re-check privacy and mute right before sending.
                if (evaluateContinuousGate() != ContinuousState.LISTENING) {
                    if (!manualTurnActive) status.talk.value = TalkPhase.IDLE
                    continue
                }
                val live = session()?.takeIf { it.isRegistered }
                val node = nodeId()
                val chat = prefs.voiceChat()
                if (live != null && node != null && chat != null) {
                    val id = turns.incrementAndGet()
                    try {
                        sendAndSpeak(id, live, node, chat, pcm)
                    } finally {
                        if (turns.get() == id) status.talk.value = TalkPhase.IDLE
                    }
                    // Brief post-speech cooldown so Tofu's own tail echo cannot trigger VAD.
                    delay(POST_SPEECH_COOLDOWN_MS)
                } else {
                    if (!manualTurnActive) status.talk.value = TalkPhase.IDLE
                    delay(CONTINUOUS_POLL_MS)
                }
            }
        }
    }

    private fun evaluateContinuousGate(): ContinuousState {
        if (!prefs.continuousMode.value) return ContinuousState.OFF
        val policy = prefs.policy.value
        if (policy.paused || !prefs.agreed.value) return ContinuousState.PAUSED
        if (prefs.continuousMuted.value) return ContinuousState.MUTED
        if (!recorder.permitted() || !MuseLinkService.micReady.value) return ContinuousState.WAITING_MIC
        if (isBlockedAppVisible(policy.blockedPackages)) return ContinuousState.BLOCKED_APP
        if (manualTurnActive || speaker.speaking.value || session()?.isRegistered != true) {
            return ContinuousState.WAITING_MIC
        }
        return ContinuousState.LISTENING
    }

    private fun isBlockedAppVisible(blocked: Set<String>): Boolean {
        if (blocked.isEmpty()) return false
        val visible = runCatching { phone.visiblePackages() }.getOrDefault(emptySet())
        return visible.any { it in blocked }
    }

    private suspend fun sendAndSpeak(
        id: Int,
        live: GadgetSession,
        node: String,
        chat: java.util.UUID,
        pcm: ShortArray,
    ) {
        status.talk.value = TalkPhase.SENDING
        status.heard.value = ""
        val outcome = VoiceTurn(
            session = live,
            onHeard = { heard ->
                status.heard.value = heard
                if (turns.get() == id && status.talk.value == TalkPhase.SENDING) status.talk.value = TalkPhase.THINKING
            },
            onReply = { text ->
                status.reply.value = text
                onReply(text)
                if (turns.get() == id) status.talk.value = TalkPhase.ANSWERING
                scope.launch { speaker.speak(text) }
            },
        ).run(chat, node, pcm)
        if (outcome is VoiceTurn.Outcome.Failed) tell(R.string.talk_failed)
        // Let the last reply be heard to the end before the turn is over.
        delay(SPEECH_START_MS)
        speaker.speaking.first { !it }
    }

    private fun tell(message: Int) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        /** A press right after Start may come before the link is up. */
        const val CONNECT_WAIT_MS = 10_000L
        const val POLL_MS = 200L
        const val CONTINUOUS_POLL_MS = 250L
        const val POST_SPEECH_COOLDOWN_MS = 400L
        /** Text-to-speech takes a moment to report that it started speaking. */
        const val SPEECH_START_MS = 500L
    }
}
