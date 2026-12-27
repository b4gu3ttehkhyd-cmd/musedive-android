// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import gg.neighbor.musedive.a11y.AppLauncher
import gg.neighbor.musedive.a11y.PilotAccessibilityService
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockActions
import gg.neighbor.musedive.core.command.AppLockAlert
import gg.neighbor.musedive.core.command.AppLockClassifier
import gg.neighbor.musedive.core.command.AppLockDecision
import gg.neighbor.musedive.core.command.AppLockEvaluator
import gg.neighbor.musedive.core.command.AppLockJson
import gg.neighbor.musedive.core.command.AppLockPolicy
import gg.neighbor.musedive.core.command.AppLockRule
import gg.neighbor.musedive.core.command.AppOverrideMode
import gg.neighbor.musedive.core.command.ChildRelayPrompt
import gg.neighbor.musedive.core.command.InstalledAppMeta
import gg.neighbor.musedive.core.command.OwnerPinCrypto
import gg.neighbor.musedive.core.command.Params
import gg.neighbor.musedive.core.link.LinkResult
import gg.neighbor.musedive.core.link.ParentRelayTurn
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Child app-lock engine: auto-groups Games & Social with shared daily pools, YouTube 20 min/day default,
 * new-install auto-join, embedded Shizuku `pm suspend` + Accessibility overlay fallback, UID 2000 watchdog
 * coordination, Owner PIN maintenance window & clean removal, and tamper alerts in `device.health`.
 */
class AppLockController(context: Context) : AppLockActions {
    private val app = context.applicationContext
    private val museApp by lazy { app.museDive }
    private val prefs by lazy { museApp.prefs }
    private val vd by lazy { museApp.virtualDisplay }
    private val launcher = AppLauncher(app)
    private val worker = Executors.newSingleThreadExecutor()
    private val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushingAlerts = AtomicBoolean(false)
    private val lock = Any()

    private var policy: AppLockPolicy
    private var usageDate: String
    private val usageByPackage = linkedMapOf<String, Int>()
    private val usageBaselineByPackage = linkedMapOf<String, Int>()
    private val suspendedPackages = linkedSetOf<String>()
    private val pendingUnsuspend = linkedSetOf<String>()
    private val overlayBlockedPackages = linkedSetOf<String>()
    private val alerts = ArrayDeque<AppLockAlert>()
    private val pendingPushAlerts = ArrayDeque<AppLockAlert>()
    private val lastPushMsByCode = hashMapOf<String, Long>()

    @Volatile private var currentFrontPackage: String? = null
    @Volatile private var ownerUnlockedUntilMs: Long = 0L
    @Volatile private var deviceAdminActivationUntilMs: Long = 0L
    @Volatile private var lastA11yRebindAttemptMs: Long = 0L
    @Volatile private var lastUsageStatsSyncMs: Long = 0L
    @Volatile private var usageStatsActive: Boolean = false
    @Volatile private var lastTimeRequestMs: Long = 0L
    @Volatile private var consecutivePinFailures: Int = 0
    @Volatile private var ticksSinceFlush: Int = 0
    @Volatile private var cachedInstalled: List<InstalledAppMeta> = emptyList()
    @Volatile private var cachedInstalledAtMs: Long = 0L

    init {
        policy = runCatching {
            val raw = prefs.loadAppLockPolicyJson()
            if (raw.isNullOrBlank()) AppLockPolicy()
            else AppLockJson.decodePolicy(Json.parseToJsonElement(raw).jsonObject)
        }.getOrElse { AppLockPolicy() }

        usageDate = prefs.loadAppLockUsageDate() ?: todayStr()
        runCatching {
            val rawUsage = prefs.loadAppLockUsageJson()
            if (!rawUsage.isNullOrBlank()) {
                val obj = Json.parseToJsonElement(rawUsage).jsonObject
                for ((k, v) in obj) {
                    v.jsonPrimitive.intOrNull?.let { if (it > 0) usageByPackage[k] = it }
                }
            }
        }
        if (usageDate == todayStr()) {
            runCatching {
                val rawBase = prefs.loadAppLockUsageBaselineJson()
                if (!rawBase.isNullOrBlank()) {
                    val obj = Json.parseToJsonElement(rawBase).jsonObject
                    for ((k, v) in obj) {
                        v.jsonPrimitive.intOrNull?.let { if (it > 0) usageBaselineByPackage[k] = it }
                    }
                }
            }
        }
        suspendedPackages += prefs.loadSuspendedPackages()
        pendingUnsuspend += prefs.loadPendingUnsuspend()
        runCatching {
            val rawAlerts = prefs.loadAppLockAlertsJson()
            if (!rawAlerts.isNullOrBlank()) {
                AppLockJson.decodeAlerts(Json.parseToJsonElement(rawAlerts)).takeLast(MAX_ALERTS).forEach(alerts::addLast)
            }
        }
        runCatching {
            val rawPending = prefs.loadPendingPushAlertsJson()
            if (!rawPending.isNullOrBlank()) {
                AppLockJson.decodeAlerts(Json.parseToJsonElement(rawPending)).takeLast(MAX_PENDING_PUSH).forEach(pendingPushAlerts::addLast)
            }
        }
    }

    fun isParentDevice(): Boolean =
        prefs.parentMode.value || prefs.deviceRole.value == gg.neighbor.musedive.AppPrefs.DeviceRole.PARENT

    fun isEnabled(): Boolean = !isParentDevice() && synchronized(lock) { policy.enabled }

    fun shouldHideFromRecents(): Boolean =
        prefs.isChildRole() && !isParentDevice() && synchronized(lock) { policy.hideFromRecents }

    fun hasSuspendedPackages(): Boolean = synchronized(lock) { suspendedPackages.isNotEmpty() || pendingUnsuspend.isNotEmpty() }

    /** Immediately stops watchdog, clears local counters/overlays, and unsuspends any local apps when entering Parent Mode. */
    fun onSwitchedToParentMode() {
        reconcileAsync()
    }

    fun hasOwnerPin(): Boolean = synchronized(lock) { !policy.ownerPinHash.isNullOrBlank() }

    fun isOwnerUnlocked(): Boolean = System.currentTimeMillis() < ownerUnlockedUntilMs

    fun isDeviceAdminActive(): Boolean {
        val dpm = app.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isAdminActive(MuseDeviceAdminReceiver.component(app))
    }

    /** Temporarily permits Android's Device Admin activation prompt while Device Admin is not yet active. */
    fun allowDeviceAdminActivation() {
        if (!isDeviceAdminActive()) {
            deviceAdminActivationUntilMs = System.currentTimeMillis() + 60_000L
        }
    }

    fun clearDeviceAdminActivation() {
        deviceAdminActivationUntilMs = 0L
    }

    fun isDeviceAdminActivationAllowed(): Boolean =
        !isDeviceAdminActive() && System.currentTimeMillis() < deviceAdminActivationUntilMs

    data class LocalSummary(
        val enabled: Boolean,
        val gamesLimitMin: Int?,
        val gamesUsedSec: Int,
        val socialLimitMin: Int?,
        val socialUsedSec: Int,
        val youtubeLimitMin: Int?,
        val youtubeMode: AppOverrideMode,
        val youtubeUsedSec: Int,
        val alerts: List<AppLockAlert>,
    )

    fun hasUsageStatsPermission(): Boolean = UsageStatsReader.hasPermission(app)

    fun readLocalSummary(): LocalSummary {
        syncUsageFromSystem(force = false)
        val detected = installedMap()
        return synchronized(lock) {
            val ytRule = policy.rules[AppLockPolicy.YOUTUBE_PACKAGE]
            LocalSummary(
                enabled = policy.enabled,
                gamesLimitMin = policy.gamesLimitMinutes,
                gamesUsedSec = AppLockEvaluator.groupUsedSeconds(AppGroup.GAMES, usageByPackage, detected, policy),
                socialLimitMin = policy.socialLimitMinutes,
                socialUsedSec = AppLockEvaluator.groupUsedSeconds(AppGroup.SOCIAL, usageByPackage, detected, policy),
                youtubeLimitMin = ytRule?.dailyLimitMinutes,
                youtubeMode = ytRule?.mode ?: AppOverrideMode.INHERIT,
                youtubeUsedSec = usageByPackage[AppLockPolicy.YOUTUBE_PACKAGE] ?: 0,
                alerts = alerts.toList(),
            )
        }
    }

    data class ChildTimeItem(
        val key: String,
        val label: String,
        val usedSec: Int,
        val limitMin: Int?,
        val blocked: Boolean,
        val isGroup: Boolean,
    ) {
        val remainingSec: Int?
            get() = limitMin?.let { (it * 60 - usedSec).coerceAtLeast(0) }
    }

    data class ChildTimeSummary(
        val enabled: Boolean,
        val pools: List<ChildTimeItem>,
        val limitedApps: List<ChildTimeItem>,
        val requestTargets: List<ChildTimeItem>,
    )

    fun readChildTimeSummary(): ChildTimeSummary {
        syncUsageFromSystem(force = false)
        val installed = scanInstalledApps(force = false)
        val detected = installed.associate { it.packageName to it.detectedGroup }
        val labels = installed.associate { it.packageName to it.label }
        return synchronized(lock) {
            val gamesUsed = AppLockEvaluator.groupUsedSeconds(AppGroup.GAMES, usageByPackage, detected, policy)
            val socialUsed = AppLockEvaluator.groupUsedSeconds(AppGroup.SOCIAL, usageByPackage, detected, policy)
            val gamesItem = ChildTimeItem(
                key = "group:games",
                label = "Games",
                usedSec = gamesUsed,
                limitMin = policy.gamesLimitMinutes,
                blocked = policy.gamesLimitMinutes == 0,
                isGroup = true,
            )
            val socialItem = ChildTimeItem(
                key = "group:social",
                label = "Social Media",
                usedSec = socialUsed,
                limitMin = policy.socialLimitMinutes,
                blocked = policy.socialLimitMinutes == 0,
                isGroup = true,
            )
            val pools = listOf(gamesItem, socialItem)

            val limited = mutableListOf<ChildTimeItem>()
            val blocked = mutableListOf<ChildTimeItem>()
            for ((pkg, rule) in policy.rules) {
                val appLabel = labels[pkg] ?: if (pkg == AppLockPolicy.YOUTUBE_PACKAGE) "YouTube" else pkg.substringAfterLast('.')
                val used = usageByPackage[pkg] ?: 0
                when (rule.mode) {
                    AppOverrideMode.LIMIT -> {
                        limited += ChildTimeItem(
                            key = pkg,
                            label = appLabel,
                            usedSec = used,
                            limitMin = rule.dailyLimitMinutes,
                            blocked = (rule.dailyLimitMinutes ?: 0) <= 0,
                            isGroup = false,
                        )
                    }
                    AppOverrideMode.BLOCK -> {
                        blocked += ChildTimeItem(
                            key = pkg,
                            label = appLabel,
                            usedSec = used,
                            limitMin = 0,
                            blocked = true,
                            isGroup = false,
                        )
                    }
                    else -> Unit
                }
            }
            val sortedLimited = limited.sortedBy { it.label.lowercase() }
            val sortedBlocked = blocked.sortedBy { it.label.lowercase() }.take(12)
            ChildTimeSummary(
                enabled = policy.enabled,
                pools = pools,
                limitedApps = sortedLimited,
                requestTargets = pools + sortedLimited + sortedBlocked,
            )
        }
    }

    /** Sets the 4–8 digit Owner PIN directly from local setup UI. */
    fun setOwnerPin(pin: String): Boolean {
        val trimmed = pin.trim()
        if (trimmed.length !in 4..8 || !trimmed.all(Char::isDigit)) return false
        val salt = OwnerPinCrypto.createSaltHex()
        val hash = OwnerPinCrypto.hashPin(trimmed, salt)
        synchronized(lock) {
            policy = policy.copy(ownerPinSalt = salt, ownerPinHash = hash)
            persistPolicyLocked()
        }
        return true
    }

    /** Grants a temporary Owner maintenance window (e.g. right after setting up a new Child device). */
    fun grantOwnerMaintenanceWindow(durationMs: Long = OWNER_MAINTENANCE_MS) {
        ownerUnlockedUntilMs = System.currentTimeMillis() + durationMs
        syncWatchdogAsync()
    }

    /**
     * Sends a child's "Request More Time" message to the parent via the live Muse/Tofu session.
     * Returns null on success or a plain-language message if offline or in cooldown.
     */
    suspend fun sendTimeRequest(
        targetKey: String,
        targetLabel: String,
        minutes: Int,
        note: String,
    ): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val waitSec = ((TIME_REQUEST_COOLDOWN_MS - (now - lastTimeRequestMs)) / 1000L).toInt()
        if (waitSec > 0) {
            return@withContext "Please wait ${waitSec}s before sending another request."
        }
        val svc = MuseLinkService.instance
            ?: return@withContext "Not connected right now. Ask your parent directly."
        val prompt = ChildRelayPrompt.timeRequest(
            targetKey = targetKey,
            targetLabel = targetLabel,
            minutes = minutes.coerceIn(5, 120),
            note = note,
            epochMs = now,
        )
        val outcome = svc.sendParentRelay(
            chatId = CHILD_ALERT_CHAT_UUID,
            message = prompt,
            isSatisfied = { false },
            onReply = {},
        )
        when (outcome) {
            is ParentRelayTurn.Outcome.Completed -> {
                lastTimeRequestMs = System.currentTimeMillis()
                null
            }
            is ParentRelayTurn.Outcome.Failed -> {
                "Could not reach parent right now (${outcome.reason})."
            }
        }
    }

    fun verifyOwnerPin(pin: String): Boolean {
        val trimmed = pin.trim()
        val ok = synchronized(lock) {
            OwnerPinCrypto.verifyPin(trimmed, policy.ownerPinSalt, policy.ownerPinHash)
        }
        if (ok) {
            consecutivePinFailures = 0
            ownerUnlockedUntilMs = System.currentTimeMillis() + OWNER_MAINTENANCE_MS
            syncWatchdogAsync()
            return true
        }
        consecutivePinFailures++
        if (consecutivePinFailures >= 3) {
            consecutivePinFailures = 0
            recordAlert("owner_pin_failed", "3 failed Owner PIN attempts.")
        }
        return false
    }

    fun lockOwnerSession() {
        ownerUnlockedUntilMs = 0L
        syncWatchdogAsync()
    }

    data class CleanRemovalResult(
        val ok: Boolean,
        val serverWasOffline: Boolean = false,
        val remainingSuspendedCount: Int = 0,
    )

    /**
     * PIN-gated clean removal flow for the owner: awaits UID 2000 watchdog stop + full unsuspension of
     * every MuseDive-suspended app BEFORE deactivating Device Admin so nothing stays blocked after uninstall.
     */
    suspend fun prepareCleanRemovalSuspend(pin: String?): CleanRemovalResult = withContext(Dispatchers.IO) {
        if (!isParentDevice() && hasOwnerPin() && (pin == null || !verifyOwnerPin(pin))) {
            return@withContext CleanRemovalResult(ok = false)
        }
        ownerUnlockedUntilMs = System.currentTimeMillis() + 10 * 60_000L
        val knownSuspended: List<String>
        val hadSuspended: Boolean
        synchronized(lock) {
            policy = policy.copy(enabled = false, hideFromRecents = false)
            hadSuspended = suspendedPackages.isNotEmpty() || pendingUnsuspend.isNotEmpty()
            knownSuspended = (suspendedPackages + pendingUnsuspend + policy.rules.keys + AppLockPolicy.YOUTUBE_PACKAGE).distinct()
            overlayBlockedPackages.clear()
            persistPolicyLocked()
        }
        val serverUp = vd.isServerConnected
        if (serverUp) {
            runCatching { vd.configureWatchdog(false, app.packageName, "", "", emptyList()) }
            runCatching { vd.unsuspendAll(knownSuspended) }
            synchronized(lock) {
                suspendedPackages.clear()
                pendingUnsuspend.clear()
                persistSuspensionStateLocked()
            }
        }
        runCatching {
            val dpm = app.getSystemService(DevicePolicyManager::class.java)
            val comp = MuseDeviceAdminReceiver.component(app)
            if (dpm?.isAdminActive(comp) == true) dpm.removeActiveAdmin(comp)
        }
        val remaining = synchronized(lock) { (suspendedPackages + pendingUnsuspend).size }
        CleanRemovalResult(
            ok = true,
            serverWasOffline = !serverUp && hadSuspended,
            remainingSuspendedCount = remaining,
        )
    }

    /** Synchronous wrapper retained for callers that cannot suspend. */
    fun prepareCleanRemoval(pin: String?): Boolean {
        if (!isParentDevice() && hasOwnerPin() && (pin == null || !verifyOwnerPin(pin))) return false
        ownerUnlockedUntilMs = System.currentTimeMillis() + 10 * 60_000L
        val toUnsuspend: List<String>
        synchronized(lock) {
            policy = policy.copy(enabled = false, hideFromRecents = false)
            toUnsuspend = (suspendedPackages + pendingUnsuspend + policy.rules.keys + AppLockPolicy.YOUTUBE_PACKAGE).distinct()
            suspendedPackages.clear()
            pendingUnsuspend.clear()
            overlayBlockedPackages.clear()
            persistAllLocked()
        }
        worker.execute {
            runCatching { vd.configureWatchdog(false, app.packageName, "", "", emptyList()) }
            runCatching { vd.unsuspendAll(toUnsuspend) }
        }
        runCatching {
            val dpm = app.getSystemService(DevicePolicyManager::class.java)
            val comp = MuseDeviceAdminReceiver.component(app)
            if (dpm?.isAdminActive(comp) == true) dpm.removeActiveAdmin(comp)
        }
        return true
    }

    fun recordAlert(code: String, message: String) {
        var shouldFlush = false
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val last = alerts.lastOrNull()
            if (last != null && last.code == code && now - last.epochMs < 5_000L) return
            val alert = AppLockAlert(code, message, now)
            if (alerts.size >= MAX_ALERTS) alerts.removeFirst()
            alerts.addLast(alert)
            prefs.saveAppLockAlertsJson(AppLockJson.encodeAlerts(alerts.toList()).toString())

            if (!prefs.parentMode.value && !isOwnerUnlocked() && isPushWorthyAlert(code)) {
                val lastPush = lastPushMsByCode[code] ?: 0L
                if (now - lastPush >= ALERT_PUSH_COOLDOWN_MS) {
                    lastPushMsByCode[code] = now
                    if (pendingPushAlerts.size >= MAX_PENDING_PUSH) pendingPushAlerts.removeFirst()
                    pendingPushAlerts.addLast(alert)
                    prefs.savePendingPushAlertsJson(AppLockJson.encodeAlerts(pendingPushAlerts.toList()).toString())
                    shouldFlush = true
                }
            }
        }
        if (shouldFlush) flushPendingPushAlertsAsync()
    }

    fun flushPendingPushAlertsAsync() {
        if (prefs.parentMode.value) return
        if (!flushingAlerts.compareAndSet(false, true)) return
        relayScope.launch {
            try {
                while (true) {
                    val next = synchronized(lock) { pendingPushAlerts.firstOrNull() } ?: break
                    val svc = MuseLinkService.instance ?: break
                    val prompt = ChildRelayPrompt.tamperAlert(next.code, next.message, next.epochMs)
                    val outcome = svc.sendParentRelay(
                        chatId = CHILD_ALERT_CHAT_UUID,
                        message = prompt,
                        isSatisfied = { false },
                        onReply = {},
                    )
                    if (outcome is ParentRelayTurn.Outcome.Completed) {
                        synchronized(lock) {
                            if (pendingPushAlerts.firstOrNull() == next) {
                                pendingPushAlerts.removeFirst()
                                prefs.savePendingPushAlertsJson(AppLockJson.encodeAlerts(pendingPushAlerts.toList()).toString())
                            }
                        }
                    } else {
                        break
                    }
                }
            } finally {
                flushingAlerts.set(false)
            }
        }
    }

    private fun isPushWorthyAlert(code: String): Boolean =
        code.startsWith("tamper_attempt") ||
            code == "accessibility_disabled" ||
            code == "device_admin_disabled" ||
            code == "shizuku_server_died" ||
            code == "owner_pin_failed" ||
            code == "recents_swiped" ||
            code == "force_stop_recovered" ||
            code == "a11y_reasserted" ||
            code == "a11y_reassert_failed"

    fun onServerConnected() {
        reconcileAsync()
        maybeRebindAccessibilityAsync()
    }

    /**
     * Self-heals Huawei HarmonyOS "Settings ON but service unbound" state via UID 2000 without manual toggle.
     * Rate-limited to once per 30s so it never loops.
     */
    fun maybeRebindAccessibilityAsync() {
        if (isParentDevice() || !vd.isServerConnected || PilotAccessibilityService.current != null) return
        val needsHeal = gg.neighbor.musedive.ui.SetupState.accessibilityNeedsRebind(app) ||
            (isEnabled() && !isOwnerUnlocked())
        if (!needsHeal) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastA11yRebindAttemptMs < A11Y_REBIND_COOLDOWN_MS) return
        lastA11yRebindAttemptMs = now
        val a11yComp = ComponentName(app.packageName, PilotAccessibilityService::class.java.name).flattenToShortString()
        worker.execute {
            if (PilotAccessibilityService.current == null && vd.isServerConnected) {
                vd.rebindAccessibility(a11yComp)
            }
        }
    }

    fun onServerLost(reason: String) {
        recordAlert("shizuku_server_died", "Embedded/Shizuku server stopped ($reason); switched to Accessibility overlay fallback.")
        recordAlert("lock_degraded_to_overlay", "New app locks will use Accessibility overlay until server is restarted via ADB.")
    }

    fun onPackageInstalled(packageName: String) {
        if (isParentDevice() || packageName == app.packageName) return
        cachedInstalledAtMs = 0L // Force refresh of installed app list.
        worker.execute {
            if (isParentDevice()) return@execute
            val installed = scanInstalledApps(force = true)
            val meta = installed.firstOrNull { it.packageName == packageName }
            val detected = meta?.detectedGroup ?: classifyInstalledPackage(packageName)
            val decision = synchronized(lock) {
                val detectedMap = installed.associate { it.packageName to it.detectedGroup } + (packageName to detected)
                AppLockEvaluator.evaluate(packageName, detected, policy, usageByPackage, detectedMap, System.currentTimeMillis(), protectedPackages())
            }
            if (decision.locked) {
                enforceLockOnPackage(packageName)
            }
            syncWatchdogLockedOrAsync()
        }
    }

    /**
     * Called immediately from [PilotAccessibilityService.onAccessibilityEvent] when front package changes.
     * Returns the lock decision if the app is currently locked (so the service can show overlay fallback).
     */
    fun onForegroundApp(packageName: String): AppLockDecision? {
        currentFrontPackage = packageName
        if (isParentDevice()) return null
        val decision = evaluatePackage(packageName)
        if (!decision.locked) {
            synchronized(lock) { overlayBlockedPackages.remove(packageName) }
            return null
        }
        // Try OS suspend asynchronously if server is connected; immediately return decision for overlay fallback.
        if (vd.isServerConnected) {
            worker.execute { enforceLockOnPackage(packageName) }
        } else {
            synchronized(lock) { overlayBlockedPackages += packageName }
        }
        return decision
    }

    /** Called every ~1 second by MuseLinkService to track usage, roll midnight, and drain UID 2000 watchdog events. */
    fun tickOneSecond() {
        if (isParentDevice()) return
        val nowMs = System.currentTimeMillis()
        checkMidnightRollover()

        if (PilotAccessibilityService.current == null && vd.isServerConnected) {
            maybeRebindAccessibilityAsync()
        }

        // Authoritative sync from Android UsageStatsManager every ~10s so limits fire even across Accessibility gaps.
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        if (nowElapsed - lastUsageStatsSyncMs >= USAGE_STATS_SYNC_INTERVAL_MS) {
            lastUsageStatsSyncMs = nowElapsed
            worker.execute {
                if (isParentDevice()) return@execute
                if (syncUsageFromSystem(force = true)) {
                    val desiredLocked = computeAllLockedPackages()
                    val needsEnforce = synchronized(lock) {
                        desiredLocked.any { it !in suspendedPackages && it !in overlayBlockedPackages }
                    }
                    if (needsEnforce) {
                        reconcileNow()
                    }
                    val activeFront = currentFrontPackage
                    if (!vd.isServerConnected && activeFront != null && activeFront in desiredLocked) {
                        val dec = evaluatePackage(activeFront)
                        if (dec.locked) {
                            PilotAccessibilityService.current?.enforceOverlayBlock(activeFront, labelFor(activeFront), reasonLabel(dec))
                        }
                    }
                }
            }
        }

        // Drain events from UID 2000 shell watchdog into device.health alerts.
        if (vd.isServerConnected && ticksSinceFlush % 5 == 0) {
            worker.execute {
                val events = vd.drainWatchdogEvents()
                for (code in events) {
                    recordAlert(code, "UID 2000 watchdog event: $code")
                }
            }
        }

        val pm = app.getSystemService(PowerManager::class.java)
        val km = app.getSystemService(KeyguardManager::class.java)
        val screenActive = pm?.isInteractive == true && km?.isKeyguardLocked != true
        val front = currentFrontPackage
        if (screenActive && !front.isNullOrBlank() && front != app.packageName && front !in protectedPackages()) {
            val newlyLocked: AppLockDecision? = synchronized(lock) {
                if (isParentDevice() || !policy.enabled) return@synchronized null
                val prev = usageByPackage[front] ?: 0
                usageByPackage[front] = prev + 1
                ticksSinceFlush++
                if (ticksSinceFlush >= 15) {
                    ticksSinceFlush = 0
                    persistUsageLocked()
                }
                val detected = installedMap()
                val det = detected[front] ?: AppLockClassifier.classify(front, -1)
                val dec = AppLockEvaluator.evaluate(front, det, policy, usageByPackage, detected, nowMs, protectedPackages())
                if (dec.locked) dec else null
            }
            if (newlyLocked != null) {
                worker.execute {
                    val lockedNow = if (newlyLocked.isGroupLimit) {
                        computeAllLockedPackages()
                    } else {
                        setOf(front)
                    }
                    for (pkg in lockedNow) enforceLockOnPackage(pkg)
                    syncWatchdogLockedOrAsync()
                }
                if (!vd.isServerConnected) {
                    synchronized(lock) { overlayBlockedPackages += front }
                    PilotAccessibilityService.current?.enforceOverlayBlock(front, labelFor(front), reasonLabel(newlyLocked))
                }
            }
        }
    }

    fun flushUsageNow() {
        synchronized(lock) { persistUsageLocked() }
    }

    fun reconcileAsync() {
        worker.execute { reconcileNow() }
    }

    fun labelFor(packageName: String): String =
        scanInstalledApps(force = false).firstOrNull { it.packageName == packageName }?.label ?: packageName

    fun reasonLabel(decision: AppLockDecision): String = when {
        decision.reason == "blocked_by_owner" -> "Blocked by owner."
        decision.isGroupLimit -> "${decision.group.wire.replaceFirstChar(Char::uppercase)} shared daily limit (${decision.limitMinutes} min) reached."
        decision.limitMinutes != null -> "Daily limit (${decision.limitMinutes} min) reached."
        else -> "Locked by MuseDive."
    }

    override suspend fun handleAppLock(params: Params): JsonObject = withContext(Dispatchers.IO) {
        val action = params.string("action")?.trim()?.lowercase()
            ?: return@withContext LinkResult.error("phone.app_lock requires action")

        if (isParentDevice()) {
            return@withContext when (action) {
                "status" -> LinkResult.ok(buildStatusJson(extra = mapOf("parent_mode" to JsonPrimitive(true))))
                "unsuspend_all" -> {
                    reconcileNow()
                    LinkResult.ok(buildStatusJson(extra = mapOf("parent_mode" to JsonPrimitive(true))))
                }
                "clear_alerts" -> {
                    synchronized(lock) {
                        alerts.clear()
                        prefs.saveAppLockAlertsJson("[]")
                    }
                    LinkResult.ok(buildStatusJson(extra = mapOf("parent_mode" to JsonPrimitive(true))))
                }
                else -> LinkResult.error("parent_mode_device: this device is in Parent Mode and does not enforce local app limits.")
            }
        }

        when (action) {
            "status" -> LinkResult.ok(buildStatusJson())
            "snapshot" -> {
                val appsObj = buildAppsListJson(onlyGamesSocial = false)
                val frontLabel = currentFrontPackage?.let(::labelFor)
                LinkResult.ok(
                    buildStatusJson(
                        extra = mapOf(
                            "current_app_label" to (frontLabel?.let(::JsonPrimitive) ?: JsonNull),
                            "apps" to (appsObj["apps"] ?: JsonArray(emptyList())),
                        ),
                    ),
                )
            }
            "list_apps" -> {
                val cat = params.string("category")?.trim()?.lowercase() ?: "games_social"
                LinkResult.ok(buildAppsListJson(onlyGamesSocial = cat != "all"))
            }
            "block" -> {
                val pkg = resolveTargetPackage(params) ?: return@withContext LinkResult.error("package or name is required")
                if (isProtected(pkg)) return@withContext LinkResult.error("protected_package: cannot lock $pkg")
                updateRule(pkg) { it.copy(mode = AppOverrideMode.BLOCK, tempUnlockUntilMs = null) }
                reconcileNow()
                LinkResult.ok(buildStatusJson(extra = mapOf("updated_package" to JsonPrimitive(pkg), "mode" to JsonPrimitive("block"))))
            }
            "unblock" -> {
                val pkg = resolveTargetPackage(params) ?: return@withContext LinkResult.error("package or name is required")
                val durMin = params.int("duration_min")?.takeIf { it > 0 }
                if (durMin != null) {
                    val until = System.currentTimeMillis() + durMin * 60_000L
                    updateRule(pkg) { it.copy(tempUnlockUntilMs = until) }
                } else {
                    updateRule(pkg) {
                        val nextMode = if (it.mode == AppOverrideMode.BLOCK) AppOverrideMode.INHERIT else it.mode
                        it.copy(mode = nextMode, tempUnlockUntilMs = null)
                    }
                }
                reconcileNow()
                LinkResult.ok(buildStatusJson(extra = mapOf("updated_package" to JsonPrimitive(pkg))))
            }
            "set_limit" -> {
                val pkg = resolveTargetPackage(params) ?: return@withContext LinkResult.error("package or name is required")
                if (isProtected(pkg)) return@withContext LinkResult.error("protected_package: cannot limit $pkg")
                val mins = params.int("minutes")
                if (mins == null || mins < 0) {
                    updateRule(pkg) { it.copy(mode = AppOverrideMode.UNLIMITED, dailyLimitMinutes = null, tempUnlockUntilMs = null) }
                } else {
                    updateRule(pkg) { it.copy(mode = AppOverrideMode.LIMIT, dailyLimitMinutes = mins, tempUnlockUntilMs = null) }
                }
                reconcileNow()
                LinkResult.ok(buildStatusJson(extra = mapOf("updated_package" to JsonPrimitive(pkg), "minutes" to (mins?.let(::JsonPrimitive) ?: JsonNull))))
            }
            "set_unlimited" -> {
                val pkg = resolveTargetPackage(params) ?: return@withContext LinkResult.error("package or name is required")
                updateRule(pkg) { it.copy(mode = AppOverrideMode.UNLIMITED, dailyLimitMinutes = null, tempUnlockUntilMs = null) }
                reconcileNow()
                LinkResult.ok(buildStatusJson(extra = mapOf("updated_package" to JsonPrimitive(pkg), "mode" to JsonPrimitive("unlimited"))))
            }
            "set_group_limit" -> {
                val group = AppGroup.parse(params.string("group"))
                    ?: return@withContext LinkResult.error("group must be games or social")
                if (group == AppGroup.UNGROUPED) return@withContext LinkResult.error("ungrouped apps are unlimited by default; use set_limit per app")
                val rawMins = params.int("minutes")
                val limit = rawMins?.takeIf { it >= 0 }
                synchronized(lock) {
                    policy = when (group) {
                        AppGroup.GAMES -> policy.copy(gamesLimitMinutes = limit)
                        AppGroup.SOCIAL -> policy.copy(socialLimitMinutes = limit)
                        AppGroup.UNGROUPED -> policy
                    }
                    persistPolicyLocked()
                }
                reconcileNow()
                LinkResult.ok(buildStatusJson(extra = mapOf("group" to JsonPrimitive(group.wire), "minutes" to (limit?.let(::JsonPrimitive) ?: JsonNull))))
            }
            "move_group" -> {
                val pkg = resolveTargetPackage(params) ?: return@withContext LinkResult.error("package or name is required")
                val group = AppGroup.parse(params.string("group"))
                    ?: return@withContext LinkResult.error("group must be games, social, or ungrouped")
                if (group != AppGroup.UNGROUPED && isProtected(pkg)) return@withContext LinkResult.error("protected_package: cannot move $pkg into $group")
                updateRule(pkg) { it.copy(manualGroup = group, mode = AppOverrideMode.INHERIT, tempUnlockUntilMs = null) }
                reconcileNow()
                LinkResult.ok(buildStatusJson(extra = mapOf("updated_package" to JsonPrimitive(pkg), "group" to JsonPrimitive(group.wire))))
            }
            "reset_usage" -> {
                val all = params.flag("all") == true
                val pm = app.getSystemService(PowerManager::class.java)
                val km = app.getSystemService(KeyguardManager::class.java)
                val screenActive = pm?.isInteractive == true && km?.isKeyguardLocked != true
                val sysSnap = UsageStatsReader.readTodayForegroundSeconds(app, System.currentTimeMillis(), screenActive)
                synchronized(lock) {
                    if (all) {
                        usageByPackage.clear()
                        usageBaselineByPackage.clear()
                        if (sysSnap.granted) {
                            for ((pkg, sec) in sysSnap.secondsByPackage) {
                                if (sec > 0) usageBaselineByPackage[pkg] = sec
                            }
                        }
                    } else {
                        val pkg = resolveTargetPackage(params) ?: return@withContext LinkResult.error("specify package/name or all=true")
                        usageByPackage.remove(pkg)
                        if (sysSnap.granted) {
                            val curSys = sysSnap.secondsByPackage[pkg] ?: 0
                            if (curSys > 0) usageBaselineByPackage[pkg] = curSys else usageBaselineByPackage.remove(pkg)
                        }
                    }
                    persistUsageLocked()
                }
                reconcileNow()
                LinkResult.ok(buildStatusJson())
            }
            "set_enabled" -> {
                val enabled = params.flag("enabled") ?: return@withContext LinkResult.error("enabled boolean is required")
                synchronized(lock) {
                    policy = policy.copy(enabled = enabled)
                    persistPolicyLocked()
                }
                reconcileNow()
                LinkResult.ok(buildStatusJson())
            }
            "set_hide_recents" -> {
                val enabled = params.flag("enabled") ?: return@withContext LinkResult.error("enabled boolean is required")
                synchronized(lock) {
                    policy = policy.copy(hideFromRecents = enabled)
                    persistPolicyLocked()
                }
                LinkResult.ok(buildStatusJson())
            }
            "set_pin" -> {
                val pin = params.string("pin")?.trim().orEmpty()
                if (pin.length !in 4..8 || !pin.all(Char::isDigit)) {
                    return@withContext LinkResult.error("pin must be 4 to 8 digits")
                }
                val salt = OwnerPinCrypto.createSaltHex()
                val hash = OwnerPinCrypto.hashPin(pin, salt)
                synchronized(lock) {
                    policy = policy.copy(ownerPinSalt = salt, ownerPinHash = hash)
                    persistPolicyLocked()
                }
                LinkResult.ok(buildJsonObject { put("pin_set", JsonPrimitive(true)) })
            }
            "clear_alerts" -> {
                synchronized(lock) {
                    alerts.clear()
                    prefs.saveAppLockAlertsJson("[]")
                }
                LinkResult.ok(buildStatusJson())
            }
            else -> LinkResult.error("unknown app_lock action: $action")
        }
    }

    override fun appLockHealthJson(): JsonObject? =
        if (prefs.parentMode.value) null else buildStatusJson(compact = true)

    private fun buildStatusJson(compact: Boolean = false, extra: Map<String, JsonElement> = emptyMap()): JsonObject {
        if (!compact) {
            syncUsageFromSystem(force = true)
        } else {
            syncUsageFromSystem(force = false)
        }
        val serverConnected = vd.isServerConnected
        val a11yOn = PilotAccessibilityService.current != null
        val usageGranted = hasUsageStatsPermission()
        val enforcement = when {
            !isEnabled() -> "off"
            serverConnected -> "shizuku_suspend"
            a11yOn -> "overlay_fallback"
            else -> "degraded_no_a11y"
        }
        val serverState = when {
            vd.isEmbeddedServer -> "embedded_running"
            serverConnected -> "shizuku_running"
            else -> "dead_needs_adb"
        }
        val detected = installedMap()
        return synchronized(lock) {
            val gamesUsed = AppLockEvaluator.groupUsedSeconds(AppGroup.GAMES, usageByPackage, detected, policy)
            val socialUsed = AppLockEvaluator.groupUsedSeconds(AppGroup.SOCIAL, usageByPackage, detected, policy)
            val map = linkedMapOf<String, JsonElement>(
                "enabled" to JsonPrimitive(policy.enabled),
                "enforcement" to JsonPrimitive(enforcement),
                "embedded_server_state" to JsonPrimitive(serverState),
                "usage_stats_granted" to JsonPrimitive(usageGranted),
                "usage_source" to JsonPrimitive(if (usageGranted) "usage_stats" else "a11y_fallback"),
                "device_admin_active" to JsonPrimitive(isDeviceAdminActive()),
                "owner_pin_set" to JsonPrimitive(!policy.ownerPinHash.isNullOrBlank()),
                "hide_from_recents" to JsonPrimitive(policy.hideFromRecents),
                "date" to JsonPrimitive(usageDate),
                "current_app" to (currentFrontPackage?.let(::JsonPrimitive) ?: JsonNull),
                "adb_start_command" to JsonPrimitive(vd.adbStartCommand),
                "groups" to buildJsonObject {
                    put("games", buildJsonObject {
                        put("limit_min", policy.gamesLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
                        put("used_sec", JsonPrimitive(gamesUsed))
                    })
                    put("social", buildJsonObject {
                        put("limit_min", policy.socialLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
                        put("used_sec", JsonPrimitive(socialUsed))
                    })
                },
                "suspended_packages" to JsonArray(suspendedPackages.map(::JsonPrimitive)),
                "overlay_blocked_packages" to JsonArray(overlayBlockedPackages.map(::JsonPrimitive)),
                "pending_unsuspend" to JsonArray(pendingUnsuspend.map(::JsonPrimitive)),
                "alerts" to AppLockJson.encodeAlerts(alerts.toList()),
            )
            if (!compact) {
                map["usage_sec"] = JsonObject(usageByPackage.mapValues { JsonPrimitive(it.value) })
                map["rules"] = AppLockJson.encodePolicy(policy)["rules"]!!
            }
            map.putAll(extra)
            JsonObject(map)
        }
    }

    private fun buildAppsListJson(onlyGamesSocial: Boolean): JsonObject {
        syncUsageFromSystem(force = true)
        val installed = scanInstalledApps(force = true)
        val detected = installed.associate { it.packageName to it.detectedGroup }
        val nowMs = System.currentTimeMillis()
        val protected = protectedPackages()
        val rows = synchronized(lock) {
            installed.mapNotNull { meta ->
                if (meta.packageName in protected) return@mapNotNull null
                val effGroup = AppLockEvaluator.effectiveGroup(meta.packageName, meta.detectedGroup, policy)
                val rule = policy.rules[meta.packageName]
                if (onlyGamesSocial && effGroup == AppGroup.UNGROUPED && rule == null) return@mapNotNull null
                val dec = AppLockEvaluator.evaluate(meta.packageName, meta.detectedGroup, policy, usageByPackage, detected, nowMs, protected)
                buildJsonObject {
                    put("package", JsonPrimitive(meta.packageName))
                    put("label", JsonPrimitive(meta.label))
                    put("group", JsonPrimitive(effGroup.wire))
                    put("detected_group", JsonPrimitive(meta.detectedGroup.wire))
                    put("mode", JsonPrimitive((rule?.mode ?: AppOverrideMode.INHERIT).wire))
                    put("used_sec", JsonPrimitive(usageByPackage[meta.packageName] ?: 0))
                    put("limit_min", dec.limitMinutes?.let(::JsonPrimitive) ?: JsonNull)
                    put("locked", JsonPrimitive(dec.locked))
                    put("suspended", JsonPrimitive(meta.packageName in suspendedPackages))
                }
            }
        }
        return buildJsonObject {
            put("count", JsonPrimitive(rows.size))
            put("apps", JsonArray(rows))
        }
    }

    /**
     * Authoritatively reconciles `usageByPackage` from Android's `UsageStatsManager` daily event stream
     * (minus any parent `reset_usage` baseline for today). Returns true when system UsageStats is active.
     */
    private fun syncUsageFromSystem(force: Boolean): Boolean {
        if (isParentDevice()) return false
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        if (!force && usageStatsActive && nowElapsed - lastUsageStatsSyncMs < USAGE_STATS_SYNC_INTERVAL_MS) {
            return true
        }
        val pm = app.getSystemService(PowerManager::class.java)
        val km = app.getSystemService(KeyguardManager::class.java)
        val screenActive = pm?.isInteractive == true && km?.isKeyguardLocked != true
        val snap = UsageStatsReader.readTodayForegroundSeconds(app, System.currentTimeMillis(), screenActive)
        usageStatsActive = snap.granted
        if (!snap.granted) return false

        lastUsageStatsSyncMs = nowElapsed
        val protected = protectedPackages()
        snap.activeForegroundPackage?.let { fg ->
            if (fg != app.packageName && fg !in protected) {
                currentFrontPackage = fg
            }
        }
        synchronized(lock) {
            val today = todayStr()
            if (usageDate != today) {
                usageDate = today
                usageByPackage.clear()
                usageBaselineByPackage.clear()
            }
            usageByPackage.clear()
            for ((pkg, sysSec) in snap.secondsByPackage) {
                if (pkg == app.packageName || pkg in protected) continue
                val base = usageBaselineByPackage[pkg] ?: 0
                val eff = (sysSec - base).coerceAtLeast(0)
                if (eff > 0) usageByPackage[pkg] = eff
            }
            persistUsageLocked()
        }
        return true
    }

    private fun reconcileNow() {
        if (isParentDevice()) {
            val toUnsuspend: List<String>
            synchronized(lock) {
                toUnsuspend = (suspendedPackages + pendingUnsuspend + policy.rules.keys + AppLockPolicy.YOUTUBE_PACKAGE).distinct()
                overlayBlockedPackages.clear()
                if (usageByPackage.isNotEmpty() || usageBaselineByPackage.isNotEmpty()) {
                    usageByPackage.clear()
                    usageBaselineByPackage.clear()
                    persistUsageLocked()
                }
            }
            if (vd.isServerConnected) {
                runCatching { vd.configureWatchdog(false, app.packageName, "", "", emptyList()) }
                runCatching { vd.unsuspendAll(toUnsuspend) }
                synchronized(lock) {
                    suspendedPackages.clear()
                    pendingUnsuspend.clear()
                    persistSuspensionStateLocked()
                }
            } else {
                synchronized(lock) {
                    pendingUnsuspend += suspendedPackages
                    persistSuspensionStateLocked()
                }
            }
            return
        }

        checkMidnightRollover()
        if (vd.isServerConnected && !hasUsageStatsPermission()) {
            syncWatchdogLockedOrAsync()
        }
        syncUsageFromSystem(force = true)
        val desiredLocked = computeAllLockedPackages()
        val serverUp = vd.isServerConnected

        val toSuspend: List<String>
        val toUnsuspend: List<String>
        synchronized(lock) {
            toSuspend = desiredLocked.filter { it !in suspendedPackages }
            toUnsuspend = ((suspendedPackages + pendingUnsuspend) - desiredLocked).toList()
        }

        if (serverUp) {
            for (pkg in toSuspend) enforceLockOnPackage(pkg)
            for (pkg in toUnsuspend) {
                if (vd.setPackageSuspended(pkg, false)) {
                    synchronized(lock) {
                        suspendedPackages.remove(pkg)
                        pendingUnsuspend.remove(pkg)
                        overlayBlockedPackages.remove(pkg)
                    }
                } else {
                    synchronized(lock) { pendingUnsuspend += pkg }
                }
            }
            synchronized(lock) { persistSuspensionStateLocked() }
        } else {
            synchronized(lock) {
                for (pkg in toUnsuspend) {
                    if (pkg in suspendedPackages) pendingUnsuspend += pkg
                }
                overlayBlockedPackages.clear()
                overlayBlockedPackages += (desiredLocked - suspendedPackages)
                persistSuspensionStateLocked()
            }
        }
        syncWatchdogLockedOrAsync()
    }

    private fun enforceLockOnPackage(pkg: String) {
        if (isParentDevice() || isProtected(pkg)) return
        if (vd.isServerConnected) {
            val ok = vd.setPackageSuspended(pkg, true)
            synchronized(lock) {
                if (ok) {
                    suspendedPackages += pkg
                    pendingUnsuspend.remove(pkg)
                    overlayBlockedPackages.remove(pkg)
                } else {
                    overlayBlockedPackages += pkg
                }
                persistSuspensionStateLocked()
            }
            if (!ok) {
                recordAlert("suspend_failed:$pkg", "pm suspend failed for $pkg; using overlay fallback.")
            }
        } else {
            synchronized(lock) { overlayBlockedPackages += pkg }
        }
    }

    private fun syncWatchdogAsync() = worker.execute { syncWatchdogLockedOrAsync() }

    private fun syncWatchdogLockedOrAsync() {
        if (!vd.isServerConnected) return
        val active = isEnabled() && !isOwnerUnlocked()
        val locked = if (active) computeAllLockedPackages().toList() else emptyList()
        val a11yComp = ComponentName(app.packageName, PilotAccessibilityService::class.java.name).flattenToShortString()
        val svcComp = ComponentName(app.packageName, MuseLinkService::class.java.name).flattenToShortString()
        vd.configureWatchdog(active, app.packageName, a11yComp, svcComp, locked)
    }

    private fun checkMidnightRollover() {
        val today = todayStr()
        val rolled = synchronized(lock) {
            if (usageDate == today) return@synchronized false
            usageDate = today
            usageByPackage.clear()
            usageBaselineByPackage.clear()
            persistUsageLocked()
            true
        }
        if (rolled) reconcileAsync()
    }

    private fun evaluatePackage(pkg: String): AppLockDecision {
        if (isParentDevice()) {
            return AppLockDecision(false, null, AppGroup.UNGROUPED, 0, null, false)
        }
        val detected = installedMap()
        val det = detected[pkg] ?: AppLockClassifier.classify(pkg, -1)
        return synchronized(lock) {
            AppLockEvaluator.evaluate(pkg, det, policy, usageByPackage, detected, System.currentTimeMillis(), protectedPackages())
        }
    }

    private fun computeAllLockedPackages(): Set<String> {
        if (isParentDevice()) return emptySet()
        val installed = scanInstalledApps(force = false)
        val nowMs = System.currentTimeMillis()
        val protected = protectedPackages()
        return synchronized(lock) {
            AppLockEvaluator.lockedPackages(installed, policy, usageByPackage, nowMs, protected)
        }
    }

    private fun installedMap(): Map<String, AppGroup> {
        val base = scanInstalledApps(force = false).associateTo(linkedMapOf()) { it.packageName to it.detectedGroup }
        val extraPkgs = synchronized(lock) { usageByPackage.keys.filter { it !in base } }
        if (extraPkgs.isNotEmpty()) {
            val pm = app.packageManager
            for (pkg in extraPkgs) {
                base[pkg] = classifyInstalledPackage(pkg, pm)
            }
        }
        return base
    }

    private fun scanInstalledApps(force: Boolean): List<InstalledAppMeta> {
        val now = System.currentTimeMillis()
        if (!force && cachedInstalled.isNotEmpty() && now - cachedInstalledAtMs < 60_000L) {
            return cachedInstalled
        }
        val pm = app.packageManager
        val list = launcher.apps().map { la ->
            val group = classifyInstalledPackage(la.packageName, pm)
            InstalledAppMeta(la.packageName, la.label, group)
        }
        cachedInstalled = list
        cachedInstalledAtMs = now
        return list
    }

    private fun classifyInstalledPackage(pkg: String, pm: PackageManager = app.packageManager): AppGroup {
        val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
        val cat = if (info != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) info.category else -1
        @Suppress("DEPRECATION")
        val legacyGame = info != null && (info.flags and ApplicationInfo.FLAG_IS_GAME) != 0
        return AppLockClassifier.classify(pkg, cat, legacyGame)
    }

    private fun resolveTargetPackage(params: Params): String? {
        params.string("package")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val name = params.string("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val apps = scanInstalledApps(force = false)
        return apps.firstOrNull { it.label.equals(name, ignoreCase = true) }?.packageName
            ?: apps.firstOrNull { it.label.contains(name, ignoreCase = true) }?.packageName
    }

    private fun updateRule(pkg: String, transform: (AppLockRule) -> AppLockRule) {
        synchronized(lock) {
            val current = policy.rules[pkg] ?: AppLockRule(pkg)
            val updated = transform(current)
            val nextRules = policy.rules.toMutableMap().apply { put(pkg, updated) }
            policy = policy.copy(rules = nextRules)
            persistPolicyLocked()
        }
    }

    private fun protectedPackages(): Set<String> =
        AppLockClassifier.PROTECTED_PACKAGES + launcher.homePackages() + app.packageName

    private fun isProtected(pkg: String): Boolean = pkg in protectedPackages()

    private fun persistPolicyLocked() {
        prefs.saveAppLockPolicyJson(AppLockJson.encodePolicy(policy).toString())
    }

    private fun persistUsageLocked() {
        val json = JsonObject(usageByPackage.mapValues { JsonPrimitive(it.value) }).toString()
        prefs.saveAppLockUsage(usageDate, json)
        val baseJson = JsonObject(usageBaselineByPackage.mapValues { JsonPrimitive(it.value) }).toString()
        prefs.saveAppLockUsageBaselineJson(baseJson)
    }

    private fun persistSuspensionStateLocked() {
        prefs.saveSuspendedPackages(suspendedPackages.toSet())
        prefs.savePendingUnsuspend(pendingUnsuspend.toSet())
    }

    private fun persistAllLocked() {
        persistPolicyLocked()
        persistUsageLocked()
        persistSuspensionStateLocked()
    }

    private fun todayStr(): String = LocalDate.now().toString()

    companion object {
        private const val OWNER_MAINTENANCE_MS = 120_000L
        private const val MAX_ALERTS = 30
        private const val MAX_PENDING_PUSH = 20
        private const val ALERT_PUSH_COOLDOWN_MS = 30_000L
        private const val A11Y_REBIND_COOLDOWN_MS = 30_000L
        private const val USAGE_STATS_SYNC_INTERVAL_MS = 10_000L
        private const val TIME_REQUEST_COOLDOWN_MS = 60_000L
        private val CHILD_ALERT_CHAT_UUID: UUID = UUID.fromString("4d757365-4368-496c-8441-6c6572740001")
    }
}
