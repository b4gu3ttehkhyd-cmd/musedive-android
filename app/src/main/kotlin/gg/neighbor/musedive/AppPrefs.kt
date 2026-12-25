// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive

import android.content.Context
import java.util.UUID
import gg.neighbor.musedive.core.command.OwnerPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The owner's choices. Nothing secret lives here (pairing tokens are in [gg.neighbor.musedive.link.PairingStore]). */
class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var setupStep: String?
        get() = prefs.getString("setup_step", null)
        set(value) = prefs.edit().putString("setup_step", value).apply()

    // Persist before sending the first note so a process restart cannot split the conversation.
    @Synchronized
    fun voiceChat(): UUID? {
        val key = "voice_side_chat"
        val saved = prefs.getString(key, null)
        if (saved != null) return runCatching { UUID.fromString(saved) }.getOrNull()
            ?.takeIf { it.version() == 4 && it.variant() == 2 && it.toString() == saved }
        val id = UUID.randomUUID()
        return id.takeIf { prefs.edit().putString(key, id.toString()).commit() }
    }

    private val resident = MutableStateFlow(prefs.getBoolean("resident", true))
    val showAvatar = resident.asStateFlow()

    fun setAvatar(value: Boolean) {
        prefs.edit().putBoolean("resident", value).apply()
        resident.value = value
    }

    private val _policy = MutableStateFlow(
        OwnerPolicy(prefs.getBoolean(PAUSED, false), prefs.getStringSet(BLOCKED, emptySet()).orEmpty().toSet()),
    )
    val policy: StateFlow<OwnerPolicy> = _policy.asStateFlow()

    private val _agreed = MutableStateFlow(prefs.getBoolean(AGREED, false))
    /** The prominent disclosure was accepted; no accessibility step comes before it. */
    val agreed: StateFlow<Boolean> = _agreed.asStateFlow()

    /** The owner pressed Start and has not quit: the link comes back after a reboot. */
    var shouldRun: Boolean
        get() = prefs.getBoolean(SHOULD_RUN, false)
        set(value) = prefs.edit().putBoolean(SHOULD_RUN, value).apply()

    fun setPaused(paused: Boolean) {
        prefs.edit().putBoolean(PAUSED, paused).apply()
        _policy.value = _policy.value.copy(paused = paused)
    }

    fun setBlocked(packages: Set<String>) {
        prefs.edit().putStringSet(BLOCKED, packages).apply()
        _policy.value = _policy.value.copy(blockedPackages = packages)
    }

    fun setAgreed(agreed: Boolean) {
        prefs.edit().putBoolean(AGREED, agreed).apply()
        _agreed.value = agreed
    }

    // --- Tofu Edition: avatar, voice, and continuous conversation preferences ---

    private val _avatarMode = MutableStateFlow(prefs.getString(AVATAR_MODE, AVATAR_TOFU) ?: AVATAR_TOFU)
    val avatarMode: StateFlow<String> = _avatarMode.asStateFlow()

    private val _avatarLabel = MutableStateFlow(prefs.getString(AVATAR_LABEL, "Tofu") ?: "Tofu")
    val avatarLabel: StateFlow<String> = _avatarLabel.asStateFlow()

    private val _avatarRevision = MutableStateFlow(0)
    val avatarRevision: StateFlow<Int> = _avatarRevision.asStateFlow()

    fun setAvatarSelection(mode: String, label: String = if (mode == AVATAR_TOFU) "Tofu" else _avatarLabel.value) {
        prefs.edit().putString(AVATAR_MODE, mode).putString(AVATAR_LABEL, label).apply()
        _avatarMode.value = mode
        _avatarLabel.value = label
        _avatarRevision.value++
    }

    private val _voiceMode = MutableStateFlow(prefs.getString(VOICE_MODE, VOICE_NEURAL) ?: VOICE_NEURAL)
    val voiceMode: StateFlow<String> = _voiceMode.asStateFlow()

    private val _voicePreset = MutableStateFlow(prefs.getString(VOICE_PRESET, DEFAULT_VOICE_PRESET) ?: DEFAULT_VOICE_PRESET)
    val voicePreset: StateFlow<String> = _voicePreset.asStateFlow()

    private val _customVoiceLabel = MutableStateFlow(prefs.getString(CUSTOM_VOICE_LABEL, "") ?: "")
    val customVoiceLabel: StateFlow<String> = _customVoiceLabel.asStateFlow()

    private val _voiceSpeed = MutableStateFlow(prefs.getFloat(VOICE_SPEED, DEFAULT_VOICE_SPEED).coerceIn(MIN_SPEED, MAX_SPEED))
    val voiceSpeed: StateFlow<Float> = _voiceSpeed.asStateFlow()

    private val _voicePitch = MutableStateFlow(prefs.getFloat(VOICE_PITCH, DEFAULT_VOICE_PITCH).coerceIn(MIN_PITCH, MAX_PITCH))
    val voicePitch: StateFlow<Float> = _voicePitch.asStateFlow()

    fun setVoiceMode(mode: String) {
        prefs.edit().putString(VOICE_MODE, mode).apply()
        _voiceMode.value = mode
    }

    fun setVoicePreset(preset: String) {
        prefs.edit().putString(VOICE_PRESET, preset).apply()
        _voicePreset.value = preset
    }

    fun setCustomVoice(label: String, select: Boolean = true) {
        val edit = prefs.edit().putString(CUSTOM_VOICE_LABEL, label)
        if (select) edit.putString(VOICE_MODE, VOICE_CUSTOM)
        edit.apply()
        _customVoiceLabel.value = label
        if (select) _voiceMode.value = VOICE_CUSTOM
    }

    fun setVoiceSpeed(speed: Float) {
        val clamped = speed.coerceIn(MIN_SPEED, MAX_SPEED)
        prefs.edit().putFloat(VOICE_SPEED, clamped).apply()
        _voiceSpeed.value = clamped
    }

    fun setVoicePitch(pitch: Float) {
        val clamped = pitch.coerceIn(MIN_PITCH, MAX_PITCH)
        prefs.edit().putFloat(VOICE_PITCH, clamped).apply()
        _voicePitch.value = clamped
    }

    fun resetVoiceToBuiltIn() {
        prefs.edit()
            .putString(VOICE_MODE, VOICE_NEURAL)
            .putString(VOICE_PRESET, DEFAULT_VOICE_PRESET)
            .putFloat(VOICE_SPEED, DEFAULT_VOICE_SPEED)
            .putFloat(VOICE_PITCH, DEFAULT_VOICE_PITCH)
            .apply()
        _voiceMode.value = VOICE_NEURAL
        _voicePreset.value = DEFAULT_VOICE_PRESET
        _voiceSpeed.value = DEFAULT_VOICE_SPEED
        _voicePitch.value = DEFAULT_VOICE_PITCH
    }

    private val _continuousMode = MutableStateFlow(prefs.getBoolean(CONTINUOUS_MODE, false))
    val continuousMode: StateFlow<Boolean> = _continuousMode.asStateFlow()

    private val _continuousMuted = MutableStateFlow(prefs.getBoolean(CONTINUOUS_MUTED, false))
    val continuousMuted: StateFlow<Boolean> = _continuousMuted.asStateFlow()

    private val _wakePhraseEnabled = MutableStateFlow(prefs.getBoolean(WAKE_PHRASE_ENABLED, true))
    val wakePhraseEnabled: StateFlow<Boolean> = _wakePhraseEnabled.asStateFlow()

    private val _wakeSensitivity = MutableStateFlow(prefs.getString(WAKE_SENSITIVITY, WAKE_MEDIUM) ?: WAKE_MEDIUM)
    val wakeSensitivity: StateFlow<String> = _wakeSensitivity.asStateFlow()

    fun setContinuousMode(enabled: Boolean) {
        prefs.edit().putBoolean(CONTINUOUS_MODE, enabled).apply()
        _continuousMode.value = enabled
        if (!enabled) setContinuousMuted(false)
    }

    fun setContinuousMuted(muted: Boolean) {
        prefs.edit().putBoolean(CONTINUOUS_MUTED, muted).apply()
        _continuousMuted.value = muted
    }

    fun setWakePhraseEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(WAKE_PHRASE_ENABLED, enabled).apply()
        _wakePhraseEnabled.value = enabled
    }

    fun setWakeSensitivity(level: String) {
        val safe = if (level in setOf(WAKE_LOW, WAKE_MEDIUM, WAKE_HIGH)) level else WAKE_MEDIUM
        prefs.edit().putString(WAKE_SENSITIVITY, safe).apply()
        _wakeSensitivity.value = safe
    }

    companion object {
        const val AVATAR_TOFU = "tofu"
        const val AVATAR_CUSTOM = "custom"
        const val VOICE_NEURAL = "neural"
        const val VOICE_CUSTOM = "custom"
        const val VOICE_SYSTEM = "system"
        const val DEFAULT_VOICE_PRESET = "F1"
        const val DEFAULT_VOICE_SPEED = 1.05f
        const val DEFAULT_VOICE_PITCH = 1.04f
        const val MIN_SPEED = 0.6f
        const val MAX_SPEED = 1.6f
        const val MIN_PITCH = 0.6f
        const val MAX_PITCH = 1.6f
        const val WAKE_LOW = "low"
        const val WAKE_MEDIUM = "medium"
        const val WAKE_HIGH = "high"

        private const val PAUSED = "paused"
        private const val BLOCKED = "blocked_packages"
        private const val AGREED = "disclosure_agreed"
        private const val SHOULD_RUN = "should_run"
        private const val AVATAR_MODE = "tofu_avatar_mode"
        private const val AVATAR_LABEL = "tofu_avatar_label"
        private const val VOICE_MODE = "tofu_voice_mode"
        private const val VOICE_PRESET = "tofu_voice_preset"
        private const val CUSTOM_VOICE_LABEL = "tofu_custom_voice_label"
        private const val VOICE_SPEED = "tofu_voice_speed"
        private const val VOICE_PITCH = "tofu_voice_pitch"
        private const val CONTINUOUS_MODE = "tofu_continuous_mode"
        private const val CONTINUOUS_MUTED = "tofu_continuous_muted"
        private const val WAKE_PHRASE_ENABLED = "tofu_wake_phrase_enabled"
        private const val WAKE_SENSITIVITY = "tofu_wake_sensitivity"
    }
}
