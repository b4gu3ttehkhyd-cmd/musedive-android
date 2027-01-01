// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive

import android.content.Context
import gg.neighbor.musedive.core.command.OwnerPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The owner's choices. Nothing secret lives here (pairing tokens are in [gg.neighbor.musedive.link.PairingStore]). */
class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _policy = MutableStateFlow(
        OwnerPolicy(prefs.getBoolean(PAUSED, false), prefs.getStringSet(BLOCKED, emptySet()).orEmpty().toSet()),
    )
    val policy: StateFlow<OwnerPolicy> = _policy.asStateFlow()

    private val _agreed = MutableStateFlow(prefs.getBoolean(AGREED, false))
    /** The prominent disclosure was accepted; no accessibility step comes before it. */
    val agreed: StateFlow<Boolean> = _agreed.asStateFlow()

    /** The owner pressed Start and has not stopped: the link comes back after a reboot. */
    var shouldRun: Boolean
        get() = prefs.getBoolean(SHOULD_RUN, false)
        set(value) = prefs.edit().putBoolean(SHOULD_RUN, value).apply()

    private val _backgroundDisplay = MutableStateFlow(prefs.getBoolean(BACKGROUND_DISPLAY, false))
    /** Run controlled apps on a hidden Shizuku virtual display instead of the real screen. */
    val backgroundDisplay: StateFlow<Boolean> = _backgroundDisplay.asStateFlow()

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

    fun setBackgroundDisplay(enabled: Boolean) {
        prefs.edit().putBoolean(BACKGROUND_DISPLAY, enabled).apply()
        _backgroundDisplay.value = enabled
    }

    fun loadAppLockPolicyJson(): String? = prefs.getString(APP_LOCK_POLICY, null)
    fun saveAppLockPolicyJson(json: String) {
        prefs.edit().putString(APP_LOCK_POLICY, json).commit()
    }

    fun loadAppLockUsageDate(): String? = prefs.getString(APP_LOCK_USAGE_DATE, null)
    fun loadAppLockUsageJson(): String? = prefs.getString(APP_LOCK_USAGE_JSON, null)
    fun saveAppLockUsage(date: String, json: String) =
        prefs.edit().putString(APP_LOCK_USAGE_DATE, date).putString(APP_LOCK_USAGE_JSON, json).apply()

    fun loadAppLockUsageBaselineJson(): String? = prefs.getString(APP_LOCK_USAGE_BASELINE_JSON, null)
    fun saveAppLockUsageBaselineJson(json: String) = prefs.edit().putString(APP_LOCK_USAGE_BASELINE_JSON, json).apply()

    fun loadSuspendedPackages(): Set<String> = prefs.getStringSet(APP_LOCK_SUSPENDED, emptySet()).orEmpty().toSet()
    fun saveSuspendedPackages(packages: Set<String>) {
        prefs.edit().putStringSet(APP_LOCK_SUSPENDED, packages.toSet()).commit()
    }

    fun loadPendingUnsuspend(): Set<String> = prefs.getStringSet(APP_LOCK_PENDING_UNSUSPEND, emptySet()).orEmpty().toSet()
    fun savePendingUnsuspend(packages: Set<String>) {
        prefs.edit().putStringSet(APP_LOCK_PENDING_UNSUSPEND, packages.toSet()).commit()
    }

    fun loadPendingCleanRemoval(): Boolean = prefs.getBoolean(APP_LOCK_PENDING_CLEAN_REMOVAL, false)
    fun savePendingCleanRemoval(pending: Boolean) {
        prefs.edit().putBoolean(APP_LOCK_PENDING_CLEAN_REMOVAL, pending).commit()
    }

    fun loadPendingCleanRemovalPackages(): Set<String> =
        prefs.getStringSet(APP_LOCK_PENDING_CLEAN_REMOVAL_PACKAGES, emptySet()).orEmpty().toSet()
    fun savePendingCleanRemovalPackages(packages: Set<String>) {
        prefs.edit().putStringSet(APP_LOCK_PENDING_CLEAN_REMOVAL_PACKAGES, packages.toSet()).commit()
    }

    private val _parentMode = MutableStateFlow(prefs.getBoolean(PARENT_MODE, false))
    /** Owner's Parent Mode: remotely monitor and control the child's MuseDive through Tofu/Muse. */
    val parentMode: StateFlow<Boolean> = _parentMode.asStateFlow()

    enum class DeviceRole(val wire: String) {
        UNSET("unset"),
        CHILD("child"),
        PARENT("parent");

        companion object {
            fun parse(raw: String?): DeviceRole = when (raw?.trim()?.lowercase()) {
                "child" -> CHILD
                "parent" -> PARENT
                else -> UNSET
            }
        }
    }

    private val _deviceRole = MutableStateFlow(loadInitialDeviceRole())
    /** Chosen role for this phone: UNSET shows the first-launch Child/Parent picker. */
    val deviceRole: StateFlow<DeviceRole> = _deviceRole.asStateFlow()

    private fun loadInitialDeviceRole(): DeviceRole {
        val stored = prefs.getString(DEVICE_ROLE, null)
        if (!stored.isNullOrBlank()) return DeviceRole.parse(stored)
        // Auto-migrate existing configured installs so upgrades don't lose their role.
        if (prefs.getBoolean(AGREED, false) || prefs.getBoolean(SHOULD_RUN, false) || prefs.getBoolean(PARENT_MODE, false)) {
            return if (prefs.getBoolean(PARENT_MODE, false)) DeviceRole.PARENT else DeviceRole.CHILD
        }
        return DeviceRole.UNSET
    }

    fun isChildRole(): Boolean = _deviceRole.value == DeviceRole.CHILD

    fun setDeviceRole(role: DeviceRole) {
        val isParent = role == DeviceRole.PARENT
        prefs.edit()
            .putString(DEVICE_ROLE, role.wire)
            .putBoolean(PARENT_MODE, isParent)
            .apply()
        _deviceRole.value = role
        _parentMode.value = isParent
    }

    fun hasParentPin(): Boolean =
        !prefs.getString(PARENT_PIN_HASH, null).isNullOrBlank() &&
            !prefs.getString(PARENT_PIN_SALT, null).isNullOrBlank()

    fun loadParentPinHash(): String? = prefs.getString(PARENT_PIN_HASH, null)
    fun loadParentPinSalt(): String? = prefs.getString(PARENT_PIN_SALT, null)
    fun saveParentPin(salt: String, hash: String) =
        prefs.edit().putString(PARENT_PIN_SALT, salt).putString(PARENT_PIN_HASH, hash).apply()

    private val _parentChildLabel = MutableStateFlow(prefs.getString(PARENT_CHILD_LABEL, DEFAULT_CHILD_LABEL) ?: DEFAULT_CHILD_LABEL)
    /** Friendly name of the child device targeted by Parent Mode sync prompts. */
    val parentChildLabel: StateFlow<String> = _parentChildLabel.asStateFlow()

    fun setParentMode(enabled: Boolean) {
        setDeviceRole(if (enabled) DeviceRole.PARENT else DeviceRole.CHILD)
    }

    fun setParentChildLabel(label: String) {
        val clean = label.trim().ifEmpty { DEFAULT_CHILD_LABEL }
        prefs.edit().putString(PARENT_CHILD_LABEL, clean).apply()
        _parentChildLabel.value = clean
    }

    fun loadParentSnapshotJson(): String? = prefs.getString(PARENT_SNAPSHOT_JSON, null)
    fun saveParentSnapshotJson(json: String) = prefs.edit().putString(PARENT_SNAPSHOT_JSON, json).apply()

    fun loadParentLastAlertMs(): Long = prefs.getLong(PARENT_LAST_ALERT_MS, 0L)
    fun saveParentLastAlertMs(ms: Long) = prefs.edit().putLong(PARENT_LAST_ALERT_MS, ms).apply()

    fun loadAppLockAlertsJson(): String? = prefs.getString(APP_LOCK_ALERTS, null)
    fun saveAppLockAlertsJson(json: String) = prefs.edit().putString(APP_LOCK_ALERTS, json).apply()

    fun loadPendingPushAlertsJson(): String? = prefs.getString(PENDING_PUSH_ALERTS, null)
    fun savePendingPushAlertsJson(json: String) = prefs.edit().putString(PENDING_PUSH_ALERTS, json).apply()

    fun loadLockAllStateJson(): String? = prefs.getString(APP_LOCK_LOCK_ALL_JSON, null)
    fun saveLockAllStateJson(json: String) {
        prefs.edit().putString(APP_LOCK_LOCK_ALL_JSON, json).commit()
    }

    fun loadLockScheduleJson(): String? = prefs.getString(APP_LOCK_SCHEDULE_JSON, null)
    fun saveLockScheduleJson(json: String) {
        prefs.edit().putString(APP_LOCK_SCHEDULE_JSON, json).commit()
    }

    fun loadExtraTimeJson(): String? = prefs.getString(APP_LOCK_EXTRA_TIME_JSON, null)
    fun saveExtraTimeJson(json: String) = prefs.edit().putString(APP_LOCK_EXTRA_TIME_JSON, json).apply()

    fun loadUsageFloorJson(): String? = prefs.getString(APP_LOCK_USAGE_FLOOR_JSON, null)
    fun saveUsageFloorJson(json: String) = prefs.edit().putString(APP_LOCK_USAGE_FLOOR_JSON, json).apply()

    fun loadAppliedRequestIds(): List<String> =
        prefs.getString(APP_LOCK_APPLIED_REQS, null)?.split(',')?.filter(String::isNotBlank).orEmpty()

    fun saveAppliedRequestIds(ids: List<String>) =
        prefs.edit().putString(APP_LOCK_APPLIED_REQS, ids.takeLast(50).joinToString(",")).apply()

    fun loadParentPendingQueueJson(): String? = prefs.getString(PARENT_PENDING_QUEUE_JSON, null)
    fun saveParentPendingQueueJson(json: String) {
        prefs.edit().putString(PARENT_PENDING_QUEUE_JSON, json).commit()
    }

    fun loadParentChildLastSeenMs(): Long = prefs.getLong(PARENT_CHILD_LAST_SEEN_MS, 0L)
    fun saveParentChildLastSeenMs(ms: Long) = prefs.edit().putLong(PARENT_CHILD_LAST_SEEN_MS, ms).apply()

    companion object {
        private const val PAUSED = "paused"
        private const val BLOCKED = "blocked_packages"
        private const val AGREED = "disclosure_agreed"
        private const val SHOULD_RUN = "should_run"
        private const val BACKGROUND_DISPLAY = "background_display"
        private const val APP_LOCK_POLICY = "app_lock_policy"
        private const val APP_LOCK_USAGE_DATE = "app_lock_usage_date"
        private const val APP_LOCK_USAGE_JSON = "app_lock_usage_json"
        private const val APP_LOCK_USAGE_BASELINE_JSON = "app_lock_usage_baseline_json"
        private const val APP_LOCK_USAGE_FLOOR_JSON = "app_lock_usage_floor_json"
        private const val APP_LOCK_SUSPENDED = "app_lock_suspended"
        private const val APP_LOCK_PENDING_UNSUSPEND = "app_lock_pending_unsuspend"
        private const val APP_LOCK_PENDING_CLEAN_REMOVAL = "app_lock_pending_clean_removal"
        private const val APP_LOCK_PENDING_CLEAN_REMOVAL_PACKAGES = "app_lock_pending_clean_removal_packages"
        private const val APP_LOCK_ALERTS = "app_lock_alerts"
        private const val PENDING_PUSH_ALERTS = "pending_push_alerts"
        private const val APP_LOCK_LOCK_ALL_JSON = "app_lock_lock_all_json"
        private const val APP_LOCK_SCHEDULE_JSON = "app_lock_schedule_json"
        private const val APP_LOCK_EXTRA_TIME_JSON = "app_lock_extra_time_json"
        private const val APP_LOCK_APPLIED_REQS = "app_lock_applied_reqs"
        private const val DEVICE_ROLE = "device_role"
        private const val PARENT_MODE = "parent_mode"
        private const val PARENT_PIN_HASH = "parent_pin_hash"
        private const val PARENT_PIN_SALT = "parent_pin_salt"
        private const val PARENT_CHILD_LABEL = "parent_child_label"
        private const val PARENT_SNAPSHOT_JSON = "parent_snapshot_json"
        private const val PARENT_LAST_ALERT_MS = "parent_last_alert_ms"
        private const val PARENT_PENDING_QUEUE_JSON = "parent_pending_queue_json"
        private const val PARENT_CHILD_LAST_SEEN_MS = "parent_child_last_seen_ms"
        const val DEFAULT_CHILD_LABEL = "Maeline's Mate 40 Pro"
    }
}
