// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import gg.neighbor.musedive.tofu.ControlSpeechPolicy
import gg.neighbor.musedive.tofu.SpeechGate
import gg.neighbor.musedive.tofu.WakePhraseListener
import gg.neighbor.musedive.tofu.WakeSensitivity
import java.util.UUID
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
 * - Optional continuous hands-free conversation mode:
 *   - With wake phrase ON: waits in WAKE_STANDBY for "hey Tofu", then enters active hands-free conversation
 *     where Jeffrey can speak follow-ups without repeating "hey Tofu" until paused/muted/stopped or 45s of quiet.
 *   - With wake phrase OFF: listens directly with AEC, media-aware VAD, and on-device SpeechGate verification.
 *   - Barge-in: while Tofu is speaking in hands-free mode, keeps listening with hardware AEC; as soon as Jeffrey
 *     speaks, cuts TTS off immediately, discards the rest of that reply, and sends what he said without repeating.
 *   - Tapping Tofu or Stop/Interrupt while she is speaking cuts her off instantly and goes right back to listening.
 *   - Never listens while paused, muted, or while a privacy-excluded app is on screen.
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
    private val wakeListener = WakePhraseListener(context)
    private val speechGate = SpeechGate(context)
    val speaker = ReplySpeaker(context)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val listenFocus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        .build()
    private val turns = AtomicInteger(0)
    private var turn: Job? = null
    @Volatile private var activeTurnJob: Job? = null
    private var continuousJob: Job? = null
    @Volatile private var manualTurnActive = false
    @Volatile private var conversationActive = false
    @Volatile private var lastConversationActivityMs = 0L
    @Volatile private var interruptedToListen = false
    @Volatile private var turnActedOnTablet = false
    @Volatile private var turnCommandFailed = false
    @Volatile private var currentTurnSpeakGen = 0
    @Volatile private var manualListenStartedMs = 0L
    @Volatile private var lastPressMs = 0L
    @Volatile private var wakeUnavailableNotified = false
    @Volatile private var lastReplySpokenMs = 0L

    init {
        startContinuousWatcher()
    }

    /** Called by WorkNotifier whenever a tablet-control phone.* job starts or finishes. */
    fun onTabletCommandEvent(started: Boolean, ok: Boolean) {
        turnActedOnTablet = true
        if (!ok) {
            turnCommandFailed = true
        } else if (started && isSpeaking()) {
            // If Muse started speaking a brief confirmation right before executing a non-question control action, cut it off silently.
            val shouldSpeak = ControlSpeechPolicy.shouldSpeakReply(
                heardText = status.heard.value,
                replyText = status.reply.value,
                actedOnTablet = true,
                commandFailedOrBlocked = turnCommandFailed,
            )
            if (!shouldSpeak) {
                currentTurnSpeakGen = speaker.interrupt()
                if (status.talk.value == TalkPhase.ANSWERING) status.talk.value = TalkPhase.THINKING
            }
        }
    }

    fun isSpeaking(): Boolean = status.talk.value == TalkPhase.ANSWERING || speaker.speaking.value

    fun press() {
        val now = SystemClock.uptimeMillis()
        if (isSpeaking()) {
            lastPressMs = now
            interruptAndListen()
            return
        }
        // Ignore rapid bounce taps so a single tap on Tofu never immediately stops recording and sends silence.
        if (now - lastPressMs < PRESS_DEBOUNCE_MS) return
        lastPressMs = now

        // If hands-free / barge-in listening already has speech in progress, tapping Tofu finishes and sends it now.
        if (!manualTurnActive && (status.talk.value == TalkPhase.LISTENING || recorder.hasContinuousSpeech())) {
            recorder.finishContinuousNow()
            return
        }

        when (TalkPress.action(status.talk.value)) {
            TalkPress.Action.SEND_NOW -> {
                // Finish an active manual recording immediately once it has actually been listening for >450ms;
                // never treat a tap during PREPARING as "send now".
                if (manualTurnActive &&
                    status.talk.value == TalkPhase.LISTENING &&
                    manualListenStartedMs > 0L &&
                    now - manualListenStartedMs >= MIN_MANUAL_SEND_MS
                ) {
                    recorder.finishNow()
                } else if (!manualTurnActive) {
                    startTurn()
                }
            }
            TalkPress.Action.START_LISTENING, TalkPress.Action.NEW_TURN -> startTurn()
        }
    }

    /**
     * Cuts Tofu's voice off instantly, throws away the rest of the current reply,
     * and goes right back to listening (hands-free if continuous mode is active, else press-Talk).
     */
    fun interruptAndListen() {
        turns.incrementAndGet()
        speaker.interrupt()
        activeTurnJob?.cancel()
        activeTurnJob = null
        turn?.cancel()
        turn = null
        manualTurnActive = false
        audio.abandonAudioFocusRequest(listenFocus)

        val policy = prefs.policy.value
        val canResumeContinuous = prefs.continuousMode.value &&
            prefs.agreed.value &&
            !policy.paused &&
            !prefs.continuousMuted.value &&
            !isBlockedAppVisible(policy.blockedPackages)

        if (canResumeContinuous) {
            interruptedToListen = true
            conversationActive = true
            lastConversationActivityMs = SystemClock.uptimeMillis()
            status.talk.value = TalkPhase.IDLE
            status.micLevel.value = 0f
        } else {
            status.talk.value = TalkPhase.IDLE
            startTurn()
        }
    }

    /** Stops any active spoken turn, ends an active wake conversation, and silences TTS immediately. */
    fun stopSpeakingAndTurn() {
        conversationActive = false
        interruptedToListen = false
        turns.incrementAndGet()
        recorder.finishNow()
        speaker.interrupt()
        activeTurnJob?.cancel()
        activeTurnJob = null
        turn?.cancel()
        turn = null
        manualTurnActive = false
        status.talk.value = TalkPhase.IDLE
        status.micLevel.value = 0f
    }

    fun shutdown() {
        conversationActive = false
        interruptedToListen = false
        continuousJob?.cancel()
        activeTurnJob?.cancel()
        turn?.cancel()
        speaker.shutdown()
        status.continuousState.value = ContinuousState.OFF
        status.micLevel.value = 0f
    }

    private fun startTurn() {
        turns.incrementAndGet()
        speaker.interrupt()
        activeTurnJob?.cancel()
        activeTurnJob = null
        turn?.cancel()
        val id = turns.incrementAndGet()
        manualTurnActive = true
        turn = scope.launch {
            try {
                runManualTurn(id)
                if (prefs.continuousMode.value) {
                    conversationActive = true
                    lastConversationActivityMs = SystemClock.uptimeMillis()
                }
            } finally {
                manualTurnActive = false
                audio.abandonAudioFocusRequest(listenFocus)
                if (turns.get() == id) status.talk.value = TalkPhase.IDLE
            }
        }
    }

    private suspend fun runManualTurn(id: Int) {
        status.talk.value = TalkPhase.PREPARING
        status.heard.value = ""
        manualListenStartedMs = 0L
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
        manualListenStartedMs = SystemClock.uptimeMillis()
        val note = try {
            recorder.record()
        } finally {
            manualListenStartedMs = 0L
        } ?: return tell(R.string.talk_no_mic)
        audio.abandonAudioFocusRequest(listenFocus)
        if (!note.heardSpeech) return tell(R.string.talk_nothing_heard)
        val speakGen = speaker.interrupt()
        sendAndSpeak(id, speakGen, live, node, chat, note.pcm)
    }

    private fun startContinuousWatcher() {
        continuousJob?.cancel()
        continuousJob = scope.launch {
            var pendingUtterance: VoiceRecorder.CapturedUtterance? = null
            var pendingSkipGate = false
            while (isActive) {
                var skipGate = false
                val utteranceToSend: VoiceRecorder.CapturedUtterance? = if (pendingUtterance != null) {
                    val queued = pendingUtterance
                    skipGate = pendingSkipGate
                    pendingUtterance = null
                    pendingSkipGate = false
                    queued
                } else {
                    val gate = evaluateContinuousGate()
                    status.continuousState.value = gate
                    when (gate) {
                        ContinuousState.WAKE_STANDBY -> {
                            val wake = wakeListener.awaitWakePhrase(
                                sensitivity = { WakeSensitivity.fromPref(prefs.wakeSensitivity.value) },
                                shouldContinue = { evaluateContinuousGate() == ContinuousState.WAKE_STANDBY },
                                recentReply = { recentReplyForEchoCheck() },
                                onLevel = { level -> status.micLevel.value = level },
                            )
                            when (wake) {
                                is WakePhraseListener.Result.Detected -> {
                                    wakeUnavailableNotified = false
                                    conversationActive = true
                                    lastConversationActivityMs = SystemClock.uptimeMillis()
                                    status.continuousState.value = ContinuousState.LISTENING
                                    Tones.listen()
                                    if (wake.followUpPcm != null) {
                                        skipGate = true
                                        VoiceRecorder.CapturedUtterance(wake.followUpPcm, duringMedia = false)
                                    } else {
                                        // Let the single wake chime finish completely before opening active listening.
                                        delay(WAKE_CHIME_SETTLE_MS)
                                        null
                                    }
                                }
                                WakePhraseListener.Result.Unavailable -> {
                                    // Fail quietly once instead of looping chimes: switch to direct hands-free listening.
                                    conversationActive = true
                                    lastConversationActivityMs = SystemClock.uptimeMillis()
                                    status.continuousState.value = ContinuousState.LISTENING
                                    if (!wakeUnavailableNotified) {
                                        wakeUnavailableNotified = true
                                        tell(R.string.wake_unavailable_fallback)
                                    }
                                    null
                                }
                                WakePhraseListener.Result.Cancelled -> {
                                    delay(CONTINUOUS_POLL_MS)
                                    null
                                }
                            }
                        }
                        ContinuousState.LISTENING -> {
                            interruptedToListen = false
                            var speechDetected = false
                            var timedOutQuietly = false
                            val captured = recorder.listenContinuous(
                                useEchoCancellation = true,
                                isAssistantSpeaking = { speaker.playingAudio.value || isSpeaking() },
                                isAssistantAudioActive = { speaker.playingAudio.value },
                                isMediaPlaying = { isMediaPlaybackActive() },
                                isChimePlaying = { Tones.isRecentlyPlaying() },
                                shouldContinue = {
                                    if (evaluateContinuousGate() != ContinuousState.LISTENING) return@listenContinuous false
                                    if (prefs.wakePhraseEnabled.value && !wakeUnavailableNotified && !speechDetected) {
                                        val idleMs = SystemClock.uptimeMillis() - lastConversationActivityMs
                                        if (idleMs >= CONVERSATION_IDLE_TIMEOUT_MS) {
                                            timedOutQuietly = true
                                            return@listenContinuous false
                                        }
                                    }
                                    true
                                },
                                onLevel = { level -> status.micLevel.value = level },
                                onSpeechStarted = {
                                    speechDetected = true
                                    lastConversationActivityMs = SystemClock.uptimeMillis()
                                    if (!manualTurnActive && status.talk.value == TalkPhase.IDLE) {
                                        status.talk.value = TalkPhase.LISTENING
                                    }
                                },
                                onSpeechCleared = {
                                    speechDetected = false
                                    if (!manualTurnActive && status.talk.value == TalkPhase.LISTENING) {
                                        status.talk.value = TalkPhase.IDLE
                                    }
                                },
                            )
                            if (timedOutQuietly) {
                                conversationActive = false
                                if (!manualTurnActive && status.talk.value == TalkPhase.LISTENING) {
                                    status.talk.value = TalkPhase.IDLE
                                }
                                continue
                            }
                            if (captured == null || captured.pcm.isEmpty()) {
                                if (!manualTurnActive && status.talk.value == TalkPhase.LISTENING) {
                                    status.talk.value = TalkPhase.IDLE
                                }
                                delay(CONTINUOUS_POLL_MS)
                                continue
                            }
                            captured
                        }
                        else -> {
                            status.micLevel.value = 0f
                            delay(CONTINUOUS_POLL_MS)
                            null
                        }
                    }
                }

                if (utteranceToSend == null || utteranceToSend.pcm.isEmpty()) continue
                if (!canListenForBargeIn()) {
                    if (!manualTurnActive) status.talk.value = TalkPhase.IDLE
                    continue
                }

                if (!skipGate && !utteranceToSend.userRequestedSend) {
                    val mediaNow = utteranceToSend.duringMedia || isMediaPlaybackActive()
                    val accepted = speechGate.shouldSend(
                        pcm = utteranceToSend.pcm,
                        mediaPlaying = mediaNow,
                        recentReply = recentReplyForEchoCheck(),
                    )
                    if (!accepted) {
                        if (!manualTurnActive && status.talk.value == TalkPhase.LISTENING) {
                            status.talk.value = TalkPhase.IDLE
                        }
                        continue
                    }
                }

                val live = session()?.takeIf { it.isRegistered }
                val node = nodeId()
                val chat = prefs.voiceChat()
                if (live == null || node == null || chat == null) {
                    if (!manualTurnActive) status.talk.value = TalkPhase.IDLE
                    delay(CONTINUOUS_POLL_MS)
                    continue
                }

                val id = turns.incrementAndGet()
                val speakGen = speaker.interrupt()
                activeTurnJob?.cancel()
                val replyJob = scope.launch {
                    try {
                        sendAndSpeak(id, speakGen, live, node, chat, utteranceToSend.pcm)
                    } finally {
                        if (turns.get() == id) {
                            status.talk.value = TalkPhase.IDLE
                            lastConversationActivityMs = SystemClock.uptimeMillis()
                        }
                    }
                }
                activeTurnJob = replyJob

                // Monitor the turn: wait until audio is actually playing (plus brief AEC settle) before listening for barge-in,
                // so AEC calibrates against live playback instead of pre-synthesis silence.
                var bargeInTriggered = false
                while (isActive && replyJob.isActive) {
                    if (!canListenForBargeIn()) {
                        status.continuousState.value = evaluateContinuousGate()
                        delay(BARGE_IN_POLL_MS)
                        continue
                    }
                    if (!speaker.playingAudio.value) {
                        delay(BARGE_IN_POLL_MS)
                        continue
                    }
                    delay(BARGE_IN_AUDIO_SETTLE_MS)
                    if (!replyJob.isActive || !speaker.playingAudio.value || !canListenForBargeIn()) continue
                    status.continuousState.value = ContinuousState.LISTENING
                    val bargeCaptured = recorder.listenContinuous(
                        useEchoCancellation = true,
                        isAssistantSpeaking = { speaker.playingAudio.value || isSpeaking() },
                        isAssistantAudioActive = { speaker.playingAudio.value },
                        isMediaPlaying = { isMediaPlaybackActive() },
                        isChimePlaying = { Tones.isRecentlyPlaying() },
                        shouldContinue = {
                            canListenForBargeIn() && (replyJob.isActive || bargeInTriggered)
                        },
                        onLevel = { level -> status.micLevel.value = level },
                        onSpeechStarted = {
                            if (!bargeInTriggered) {
                                bargeInTriggered = true
                                cancelActiveReplyForBargeIn(replyJob)
                            }
                        },
                        onSpeechCleared = {
                            if (bargeInTriggered && !manualTurnActive && status.talk.value == TalkPhase.LISTENING) {
                                status.talk.value = TalkPhase.IDLE
                            }
                        },
                    )
                    if (bargeInTriggered && bargeCaptured != null && bargeCaptured.pcm.isNotEmpty() && canListenForBargeIn()) {
                        pendingUtterance = bargeCaptured
                        pendingSkipGate = bargeCaptured.userRequestedSend
                        break
                    }
                    if (bargeInTriggered) {
                        // Barge-in cut her off, but no usable utterance completed (e.g. muted/paused mid-sentence).
                        if (!manualTurnActive && status.talk.value == TalkPhase.LISTENING) {
                            status.talk.value = TalkPhase.IDLE
                        }
                        break
                    }
                }

                if (activeTurnJob === replyJob) activeTurnJob = null
                if (pendingUtterance == null && !interruptedToListen && !bargeInTriggered) {
                    lastConversationActivityMs = SystemClock.uptimeMillis()
                    delay(POST_SPEECH_COOLDOWN_MS)
                }
            }
        }
    }

    private fun cancelActiveReplyForBargeIn(replyJob: Job) {
        turns.incrementAndGet()
        speaker.interrupt()
        replyJob.cancel()
        lastConversationActivityMs = SystemClock.uptimeMillis()
        if (!manualTurnActive) status.talk.value = TalkPhase.LISTENING
    }

    private fun canListenForBargeIn(): Boolean {
        if (!prefs.continuousMode.value) return false
        val policy = prefs.policy.value
        if (policy.paused || !prefs.agreed.value) return false
        if (prefs.continuousMuted.value) return false
        if (!recorder.permitted() || !MuseLinkService.micReady.value) return false
        if (isBlockedAppVisible(policy.blockedPackages)) return false
        if (manualTurnActive || session()?.isRegistered != true) return false
        return true
    }

    private fun evaluateContinuousGate(): ContinuousState {
        if (!prefs.continuousMode.value) {
            conversationActive = false
            wakeUnavailableNotified = false
            return ContinuousState.OFF
        }
        val policy = prefs.policy.value
        if (policy.paused || !prefs.agreed.value) {
            conversationActive = false
            return ContinuousState.PAUSED
        }
        if (prefs.continuousMuted.value) {
            conversationActive = false
            return ContinuousState.MUTED
        }
        if (!recorder.permitted() || !MuseLinkService.micReady.value) return ContinuousState.WAITING_MIC
        if (isBlockedAppVisible(policy.blockedPackages)) {
            conversationActive = false
            return ContinuousState.BLOCKED_APP
        }
        if (manualTurnActive || activeTurnJob?.isActive == true || speaker.speaking.value || session()?.isRegistered != true) {
            return ContinuousState.WAITING_MIC
        }
        if (prefs.wakePhraseEnabled.value && !wakeUnavailableNotified && !conversationActive) {
            return ContinuousState.WAKE_STANDBY
        }
        return ContinuousState.LISTENING
    }

    private fun isBlockedAppVisible(blocked: Set<String>): Boolean {
        if (blocked.isEmpty()) return false
        val visible = runCatching { phone.visiblePackages() }.getOrDefault(emptySet())
        return visible.any { it in blocked }
    }

    /** True when another app is playing reels, video, music, or game audio (excludes Tofu's own USAGE_ASSISTANT TTS). */
    private fun isMediaPlaybackActive(): Boolean {
        val externalConfig = runCatching {
            audio.activePlaybackConfigurations.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
            }
        }.getOrDefault(false)
        if (externalConfig) return true
        return !speaker.playingAudio.value && !isSpeaking() && audio.isMusicActive
    }

    private fun recentReplyForEchoCheck(): String {
        val last = lastReplySpokenMs
        if (last <= 0L || SystemClock.uptimeMillis() - last > ECHO_REPLY_WINDOW_MS) return ""
        return status.reply.value
    }

    private suspend fun sendAndSpeak(
        id: Int,
        speakGen: Int,
        live: GadgetSession,
        node: String,
        chat: UUID,
        pcm: ShortArray,
    ) {
        turnActedOnTablet = false
        turnCommandFailed = false
        currentTurnSpeakGen = speakGen
        var spokeAnyReply = false
        status.talk.value = TalkPhase.SENDING
        status.heard.value = ""
        val outcome = VoiceTurn(
            session = live,
            onHeard = { heard ->
                if (turns.get() != id) return@VoiceTurn
                status.heard.value = heard
                if (status.talk.value == TalkPhase.SENDING) status.talk.value = TalkPhase.THINKING
            },
            onReply = { text ->
                if (turns.get() != id) return@VoiceTurn
                status.reply.value = text
                onReply(text)
                val shouldSpeak = ControlSpeechPolicy.shouldSpeakReply(
                    heardText = status.heard.value,
                    replyText = text,
                    actedOnTablet = turnActedOnTablet || status.working.value,
                    commandFailedOrBlocked = turnCommandFailed,
                )
                if (shouldSpeak) {
                    spokeAnyReply = true
                    lastReplySpokenMs = SystemClock.uptimeMillis()
                    status.talk.value = TalkPhase.ANSWERING
                    speaker.enqueue(scope, text, currentTurnSpeakGen)
                }
            },
        ).run(chat, node, pcm)
        if (turns.get() != id) return
        if (outcome is VoiceTurn.Outcome.Failed) tell(R.string.talk_failed)
        if (!spokeAnyReply) return
        // Wait accurately until every queued sentence finishes playing (or until interrupted).
        speaker.awaitIdle(currentTurnSpeakGen)
        lastReplySpokenMs = SystemClock.uptimeMillis()
    }

    private fun tell(message: Int) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        /** A press right after Start may come before the link is up. */
        const val CONNECT_WAIT_MS = 10_000L
        const val POLL_MS = 200L
        const val CONTINUOUS_POLL_MS = 250L
        const val BARGE_IN_POLL_MS = 100L
        const val BARGE_IN_AUDIO_SETTLE_MS = 350L
        const val PRESS_DEBOUNCE_MS = 400L
        const val MIN_MANUAL_SEND_MS = 450L
        const val WAKE_CHIME_SETTLE_MS = 450L
        const val POST_SPEECH_COOLDOWN_MS = 650L
        const val ECHO_REPLY_WINDOW_MS = 20_000L
        /** Quiet inactivity timeout before returning from active hands-free chat to "hey Tofu" standby. */
        const val CONVERSATION_IDLE_TIMEOUT_MS = 45_000L
    }
}
