// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.applock

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.view.inputmethod.InputMethodManager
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
import gg.neighbor.musedive.core.command.ChildPresencePolicy
import gg.neighbor.musedive.core.command.ChildRelayPrompt
import gg.neighbor.musedive.core.command.ExtraTimeState
import gg.neighbor.musedive.core.command.InstalledAppMeta
import gg.neighbor.musedive.core.command.LockAllJson
import gg.neighbor.musedive.core.command.LockAllMode
import gg.neighbor.musedive.core.command.LockAllPackages
import gg.neighbor.musedive.core.command.LockAllPolicySnapshot
import gg.neighbor.musedive.core.command.LockAllRestore
import gg.neighbor.musedive.core.command.LockAllState
import gg.neighbor.musedive.core.command.LockSchedule
import gg.neighbor.musedive.core.command.OwnerPinCrypto
import gg.neighbor.musedive.core.command.Params
import gg.neighbor.musedive.core.command.UsageEventsFold
import gg.neighbor.musedive.core.link.LinkResult
import gg.neighbor.musedive.core.link.ParentRelayTurn
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

internal interface PackageSuspensionBackend {
    val isServerConnected: Boolean
    val isEmbeddedServer: Boolean
    val adbStartCommand: String
    fun setPackageSuspended(packageName: String, suspended: Boolean): Boolean
    fun suspendPackagesBatch(packages: Collection<String>): Set<String>
    fun unsuspendPackagesBatch(packages: Collection<String>): Set<String>
    fun unsuspendAll(knownPackages: Collection<String>): Int
    fun listThirdPartyPackages(): List<String>
    fun listTrackedSuspendedPackages(): List<String>
    fun filterSuspendedPackages(packages: Collection<String>): Set<String>
    fun isPackageSuspended(packageName: String): Boolean
    fun configureWatchdog(
        active: Boolean,
        appPackage: String,
        a11yComponent: String,
        serviceComponent: String,
        lockedPackages: List<String>,
    )
    fun drainWatchdogEvents(): List<String>
    fun rebindAccessibility(a11yComponent: String): Boolean
}

private class VirtualDisplaySuspensionBackend(
    private val controller: gg.neighbor.musedive.vdisplay.VirtualDisplayController,
) : PackageSuspensionBackend {
    override val isServerConnected: Boolean get() = controller.isServerConnected
    override val isEmbeddedServer: Boolean get() = controller.isEmbeddedServer
    override val adbStartCommand: String get() = controller.adbStartCommand
    override fun setPackageSuspended(packageName: String, suspended: Boolean): Boolean =
        controller.setPackageSuspended(packageName, suspended)
    override fun suspendPackagesBatch(packages: Collection<String>): Set<String> =
        controller.suspendPackagesBatch(packages)
    override fun unsuspendPackagesBatch(packages: Collection<String>): Set<String> =
        controller.unsuspendPackagesBatch(packages)
    override fun unsuspendAll(knownPackages: Collection<String>): Int =
        controller.unsuspendAll(knownPackages)
    override fun listThirdPartyPackages(): List<String> =
        controller.listThirdPartyPackages()
    override fun listTrackedSuspendedPackages(): List<String> =
        controller.listTrackedSuspendedPackages()
    override fun filterSuspendedPackages(packages: Collection<String>): Set<String> =
        controller.filterSuspendedPackages(packages)
    override fun isPackageSuspended(packageName: String): Boolean =
        controller.isPackageSuspended(packageName)
    override fun configureWatchdog(
        active: Boolean,
        appPackage: String,
        a11yComponent: String,
        serviceComponent: String,
        lockedPackages: List<String>,
    ) = controller.configureWatchdog(active, appPackage, a11yComponent, serviceComponent, lockedPackages)
    override fun drainWatchdogEvents(): List<String> =
        controller.drainWatchdogEvents()
    override fun rebindAccessibility(a11yComponent: String): Boolean =
        controller.rebindAccessibility(a11yComponent)
}

/**
 * Child app-lock engine: auto-groups Games & Social with shared daily pools, YouTube 20 min/day default,
 * one-pass lock_all / restore_normal with exact cap snapshotting, local night-lock/morning-unlock schedule,
 * today-only extra time, embedded Shizuku batch `pm suspend` + Accessibility overlay fallback, UID 2000 watchdog
 * coordination, Owner PIN maintenance window & clean removal, and tamper alerts in `device.health`.
 */
class AppLockController internal constructor(
    context: Context,
    private val prefsOverride: gg.neighbor.musedive.AppPrefs?,
    private val backendOverride: PackageSuspensionBackend?,
    private val installedAppsOverride: (() -> List<InstalledAppMeta>)?,
    private val homePackagesOverride: (() -> Set<String>)?,
    private val imePackagesOverride: (() -> Set<String>)?,
    private val cameraGalleryOverride: (() -> Set<String>)?,
    private val installedStoresOverride: (() -> Set<String>)? = null,
    private val nowMsProvider: () -> Long = System::currentTimeMillis,
    private val zoneIdProvider: () -> ZoneId = ZoneId::systemDefault,
) : AppLockActions {
    constructor(context: Context) : this(context, null, null, null, null, null, null, null)

    private val app = context.applicationContext
    private val museApp by lazy { app.museDive }
    private val prefs by lazy { prefsOverride ?: museApp.prefs }
    private val vd: PackageSuspensionBackend by lazy {
        backendOverride ?: VirtualDisplaySuspensionBackend(museApp.virtualDisplay)
    }
    private val launcher = AppLauncher(app)
    private val worker = Executors.newSingleThreadExecutor()
    private val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushingAlerts = AtomicBoolean(false)
    private val sendingOnlineBeacon = AtomicBoolean(false)
    private val enforcementLock = Any()
    private val lock = Any()

    private var policy: AppLockPolicy
    private var lockAllState: LockAllState = LockAllState()
    private var lockSchedule: LockSchedule = LockSchedule()
    private var extraTime: ExtraTimeState = ExtraTimeState()
    private var usageDate: String
    private val usageByPackage = linkedMapOf<String, Int>()
    private val usageBaselineByPackage = linkedMapOf<String, Int>()
    private val usageFloorByPackage = linkedMapOf<String, Int>()
    private val suspendedPackages = linkedSetOf<String>()
    private val pendingUnsuspend = linkedSetOf<String>()
    private var pendingCleanRemoval: Boolean = false
    private val pendingCleanRemovalPackages = linkedSetOf<String>()
    private val overlayBlockedPackages = linkedSetOf<String>()
    private val alerts = ArrayDeque<AppLockAlert>()
    private val pendingPushAlerts = ArrayDeque<AppLockAlert>()
    private val appliedRequestIds = ArrayDeque<String>()
    private val lastPushMsByCode = hashMapOf<String, Long>()

    private val _cleanRemovalState = MutableStateFlow(CleanRemovalState())
    val cleanRemovalState: StateFlow<CleanRemovalState> = _cleanRemovalState.asStateFlow()

    @Volatile private var currentFrontPackage: String? = null
    @Volatile private var ownerUnlockedUntilMs: Long = 0L
    @Volatile private var deviceAdminActivationUntilMs: Long = 0L
    @Volatile private var lastA11yRebindAttemptMs: Long = 0L
    @Volatile private var lastUsageStatsSyncMs: Long = 0L
    @Volatile private var usageStatsActive: Boolean = false
    @Volatile private var usageAccessWasGranted: Boolean = false
    @Volatile private var lastScreenOffMs: Long = 0L
    @Volatile private var lastScreenOnMs: Long = 0L
    @Volatile private var clockAnchorWallMs: Long = nowMsProvider()
    @Volatile private var clockAnchorElapsedMs: Long = SystemClock.elapsedRealtime()
    @Volatile private var lastOnlineBeaconMs: Long = -1L
    @Volatile private var lastScheduleCheckMs: Long = 0L
    @Volatile private var lastTimeRequestMs: Long = 0L
    @Volatile private var consecutivePinFailures: Int = 0
    @Volatile private var ticksSinceFlush: Int = 0
    @Volatile private var cachedInstalled: List<InstalledAppMeta> = emptyList()
    @Volatile private var cachedInstalledAtMs: Long = 0L
    @Volatile private var cachedCameraGallery: Set<String> = emptySet()
    @Volatile private var cachedCameraGalleryAtMs: Long = 0L

    init {
        policy = runCatching {
            val raw = prefs.loadAppLockPolicyJson()
            if (raw.isNullOrBlank()) AppLockPolicy()
            else AppLockJson.decodePolicy(Json.parseToJsonElement(raw).jsonObject)
        }.getOrElse { AppLockPolicy() }

        lockAllState = runCatching {
            val raw = prefs.loadLockAllStateJson()
            if (raw.isNullOrBlank()) LockAllState()
            else LockAllJson.decodeLockAllState(Json.parseToJsonElement(raw))
        }.getOrElse { LockAllState() }

        lockSchedule = runCatching {
            val raw = prefs.loadLockScheduleJson()
            if (raw.isNullOrBlank()) LockSchedule()
            else LockAllJson.decodeSchedule(Json.parseToJsonElement(raw))
        }.getOrElse { LockSchedule() }

        val today = todayStr()
        extraTime = runCatching {
            val raw = prefs.loadExtraTimeJson()
            if (raw.isNullOrBlank()) ExtraTimeState(date = today)
            else LockAllJson.decodeExtraTime(Json.parseToJsonElement(raw)).forDate(today)
        }.getOrElse { ExtraTimeState(date = today) }

        usageDate = prefs.loadAppLockUsageDate() ?: today
        runCatching {
            val rawUsage = prefs.loadAppLockUsageJson()
            if (!rawUsage.isNullOrBlank()) {
                val obj = Json.parseToJsonElement(rawUsage).jsonObject
                for ((k, v) in obj) {
                    v.jsonPrimitive.intOrNull?.let { if (it > 0) usageByPackage[k] = it }
                }
            }
        }
        if (usageDate == today) {
            runCatching {
                val rawBase = prefs.loadAppLockUsageBaselineJson()
                if (!rawBase.isNullOrBlank()) {
                    val obj = Json.parseToJsonElement(rawBase).jsonObject
                    for ((k, v) in obj) {
                        v.jsonPrimitive.intOrNull?.let { if (it > 0) usageBaselineByPackage[k] = it }
                    }
                }
            }
            runCatching {
                val rawFloor = prefs.loadUsageFloorJson()
                if (!rawFloor.isNullOrBlank()) {
                    val obj = Json.parseToJsonElement(rawFloor).jsonObject
                    for ((k, v) in obj) {
                        v.jsonPrimitive.intOrNull?.let { if (it > 0) usageFloorByPackage[k] = it }
                    }
                }
            }
            if (usageFloorByPackage.isEmpty() && usageByPackage.isNotEmpty()) {
                usageFloorByPackage.putAll(usageByPackage)
            }
        }
        suspendedPackages += prefs.loadSuspendedPackages()
        pendingUnsuspend += prefs.loadPendingUnsuspend()
        pendingCleanRemoval = prefs.loadPendingCleanRemoval()
        pendingCleanRemovalPackages += prefs.loadPendingCleanRemovalPackages()
        if (pendingCleanRemoval) {
            val pendingList = (pendingCleanRemovalPackages + pendingUnsuspend + suspendedPackages)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .sorted()
            pendingCleanRemovalPackages += pendingList
            _cleanRemovalState.value = CleanRemovalState(
                pending = true,
                status = CleanRemovalStatus.BLOCKED_SERVER_OFFLINE,
                pendingPackages = pendingList,
                message = "Clean removal is pending for ${pendingList.size} app(s)/store(s). Reconnect Built-in Server (Shizuku) before uninstalling so suspended apps are not left stuck.",
                lastUpdatedAtMs = System.currentTimeMillis(),
            )
        }
        prefs.loadAppliedRequestIds().takeLast(MAX_APPLIED_REQS).forEach(appliedRequestIds::addLast)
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
        usageAccessWasGranted = hasUsageStatsPermission()
        if (!isParentDevice() && !pendingCleanRemoval) {
            LockScheduleManager.syncScheduleAlarms(app, lockSchedule, isParentDevice = false, nowMs = nowMs(), zone = zoneId())
        }
    }

    fun isParentDevice(): Boolean =
        prefs.parentMode.value || prefs.deviceRole.value == gg.neighbor.musedive.AppPrefs.DeviceRole.PARENT

    fun isEnabled(): Boolean = !isParentDevice() && synchronized(lock) { policy.enabled || lockAllState.isLocked }

    fun currentLockAllState(): LockAllState = synchronized(lock) { lockAllState }

    fun currentLockSchedule(): LockSchedule = synchronized(lock) { lockSchedule }

    fun shouldHideFromRecents(): Boolean =
        prefs.isChildRole() && !isParentDevice() && synchronized(lock) { policy.hideFromRecents }

    fun hasPendingCleanRemoval(): Boolean = synchronized(lock) { pendingCleanRemoval }

    fun hasSuspendedPackages(): Boolean = synchronized(lock) {
        suspendedPackages.isNotEmpty() || pendingUnsuspend.isNotEmpty() || pendingCleanRemovalPackages.isNotEmpty() || pendingCleanRemoval
    }

    fun isOverlayBlocked(packageName: String): Boolean = synchronized(lock) { packageName in overlayBlockedPackages }

    /** Immediately stops watchdog, cancels schedules, clears lock-all/overlays, and unsuspends any local apps + stores when entering Parent Mode. */
    fun onSwitchedToParentMode() {
        synchronized(lock) {
            val hadEnforcementOrSuspended = policy.enabled ||
                lockAllState.isLocked ||
                lockAllState.suspendedPackages.isNotEmpty() ||
                suspendedPackages.isNotEmpty() ||
                pendingUnsuspend.isNotEmpty() ||
                pendingCleanRemoval
            val prevLockAllSuspended = lockAllState.suspendedPackages
            policy = policy.copy(enabled = false, hideFromRecents = false)
            if (hadEnforcementOrSuspended) {
                val pendingTargets = LockAllRestore.selectCleanRemovalUnsuspendTargets(
                    trackedSuspended = suspendedPackages,
                    pendingUnsuspend = pendingUnsuspend,
                    pendingCleanRemovalPackages = pendingCleanRemovalPackages,
                    lockAllSuspended = prevLockAllSuspended,
                    serverTrackedSuspended = emptyList(),
                    osSuspendedCandidates = emptyList(),
                    extraCandidates = policy.rules.keys + AppLockPolicy.YOUTUBE_PACKAGE,
                    includeAllAppStores = true,
                ).sorted()
                pendingCleanRemoval = true
                pendingCleanRemovalPackages.clear()
                pendingCleanRemovalPackages += pendingTargets
                pendingUnsuspend += pendingTargets
                persistCleanRemovalStateLocked()
                persistSuspensionStateLocked()
            }
            lockAllState = LockAllState(suspendedPackages = prevLockAllSuspended)
            persistPolicyLocked()
            persistLockAllLocked()
        }
        LockScheduleManager.cancelScheduleAlarms(app)
        LockScheduleManager.cancelKeepalivePing(app)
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
        val schedule: LockSchedule = LockSchedule(),
        val lockAll: LockAllState = LockAllState(),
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
                schedule = lockSchedule,
                lockAll = lockAllState,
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
        val lockAll: LockAllState,
        val pools: List<ChildTimeItem>,
        val limitedApps: List<ChildTimeItem>,
        val requestTargets: List<ChildTimeItem>,
    )

    fun readChildTimeSummary(): ChildTimeSummary {
        syncUsageFromSystem(force = false)
        val installed = scanInstalledApps(force = false)
        val detected = installed.associate { it.packageName to it.detectedGroup }
        val labels = installed.associate { it.packageName to it.label }
        val today = todayStr()
        return synchronized(lock) {
            val activeExtra = extraTime.forDate(today)
            val gamesUsed = AppLockEvaluator.groupUsedSeconds(AppGroup.GAMES, usageByPackage, detected, policy)
            val socialUsed = AppLockEvaluator.groupUsedSeconds(AppGroup.SOCIAL, usageByPackage, detected, policy)
            val gamesLimit = policy.gamesLimitMinutes?.let { it + activeExtra.groupBonusMinutes(AppGroup.GAMES) }
            val socialLimit = policy.socialLimitMinutes?.let { it + activeExtra.groupBonusMinutes(AppGroup.SOCIAL) }
            val gamesItem = ChildTimeItem(
                key = ExtraTimeState.TARGET_GAMES,
                label = "Games",
                usedSec = gamesUsed,
                limitMin = gamesLimit,
                blocked = gamesLimit == 0,
                isGroup = true,
            )
            val socialItem = ChildTimeItem(
                key = ExtraTimeState.TARGET_SOCIAL,
                label = "Social Media",
                usedSec = socialUsed,
                limitMin = socialLimit,
                blocked = socialLimit == 0,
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
                        val effLimit = rule.dailyLimitMinutes?.let { it + activeExtra.packageBonusMinutes(pkg) }
                        limited += ChildTimeItem(
                            key = pkg,
                            label = appLabel,
                            usedSec = used,
                            limitMin = effLimit,
                            blocked = (effLimit ?: 0) <= 0,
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
                enabled = policy.enabled || lockAllState.isLocked,
                lockAll = lockAllState,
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

    enum class CleanRemovalStatus {
        IDLE,
        COMPLETE,
        BLOCKED_SERVER_OFFLINE,
        BLOCKED_UNSUSPEND_FAILED,
        PIN_REJECTED,
    }

    data class CleanRemovalState(
        val pending: Boolean = false,
        val status: CleanRemovalStatus = CleanRemovalStatus.IDLE,
        val pendingPackages: List<String> = emptyList(),
        val message: String? = null,
        val lastUpdatedAtMs: Long = 0L,
    ) {
        val isBlocked: Boolean
            get() = pending ||
                status == CleanRemovalStatus.BLOCKED_SERVER_OFFLINE ||
                status == CleanRemovalStatus.BLOCKED_UNSUSPEND_FAILED

        val isComplete: Boolean
            get() = !pending && status == CleanRemovalStatus.COMPLETE
    }

    data class CleanRemovalResult(
        val ok: Boolean,
        val complete: Boolean = ok,
        val status: CleanRemovalStatus = if (ok) CleanRemovalStatus.COMPLETE else CleanRemovalStatus.PIN_REJECTED,
        val pinValid: Boolean = status != CleanRemovalStatus.PIN_REJECTED,
        val serverWasOffline: Boolean = false,
        val unsuspendedCount: Int = 0,
        val remainingSuspendedCount: Int = 0,
        val remainingSuspendedPackages: List<String> = emptyList(),
        val message: String = "",
    )

    /**
     * PIN-gated clean removal flow for the owner: disables watchdog, schedules, and enforcement,
     * unsuspends EVERY MuseDive-suspended package (including app stores), and verifies via OS check
     * that 0 packages remain suspended BEFORE deactivating Device Admin or reporting completion.
     * If Shizuku / embedded server is dead or verification fails, persists pending clean-removal
     * state synchronously with `commit()` and returns a blocked/incomplete result.
     */
    suspend fun prepareCleanRemovalSuspend(pin: String?): CleanRemovalResult = withContext(Dispatchers.IO) {
        prepareCleanRemovalInternal(pin)
    }

    /** Synchronous wrapper retained for callers that cannot suspend; returns true ONLY when verified complete. */
    fun prepareCleanRemoval(pin: String?): Boolean = prepareCleanRemovalInternal(pin).complete

    /**
     * Out-of-band cleanup/repair path usable outside the uninstall flow: unsuspends ALL MuseDive-suspended
     * apps AND app stores, disables watchdog/enforcement so nothing is re-suspended, and verifies 0 remain
     * suspended without removing Device Admin.
     */
    suspend fun repairSuspendedAppsSuspend(pin: String? = null): CleanRemovalResult = withContext(Dispatchers.IO) {
        repairSuspendedAppsInternal(pin)
    }

    /** Retries any persisted pending clean removal / repair if active and reports live verification status. */
    suspend fun retryPendingCleanRemovalSuspend(): CleanRemovalResult = withContext(Dispatchers.IO) {
        retryPendingCleanRemovalNow()
    }

    fun retryPendingCleanRemovalAsync() {
        worker.execute { retryPendingCleanRemovalNow() }
    }

    internal fun retryPendingCleanRemovalNow(): CleanRemovalResult = synchronized(enforcementLock) {
        if (!hasPendingCleanRemoval() && !hasSuspendedPackages()) {
            val cur = _cleanRemovalState.value
            return CleanRemovalResult(
                ok = true,
                complete = true,
                status = if (cur.status == CleanRemovalStatus.IDLE) CleanRemovalStatus.IDLE else CleanRemovalStatus.COMPLETE,
                pinValid = true,
                serverWasOffline = false,
                unsuspendedCount = 0,
                remainingSuspendedCount = 0,
                remainingSuspendedPackages = emptyList(),
                message = "No pending suspended packages to recover.",
            )
        }
        if (!hasPendingCleanRemoval()) {
            // Normal non-clean-removal reconciliation (preserves PR #24 store rules when not in clean removal).
            reconcileNowLocked()
            val stillPending = synchronized(lock) { pendingUnsuspend.toList().sorted() }
            return CleanRemovalResult(
                ok = stillPending.isEmpty(),
                complete = stillPending.isEmpty(),
                status = if (stillPending.isEmpty()) CleanRemovalStatus.COMPLETE else CleanRemovalStatus.BLOCKED_UNSUSPEND_FAILED,
                pinValid = true,
                serverWasOffline = !vd.isServerConnected && stillPending.isNotEmpty(),
                remainingSuspendedCount = stillPending.size,
                remainingSuspendedPackages = stillPending,
            )
        }
        executeFullCleanUnsuspendLocked(
            removeDeviceAdminOnSuccess = false,
            reason = "pending_clean_removal_recovery",
        )
    }

    internal fun awaitWorkerIdle() {
        worker.submit { }.get()
    }

    private fun prepareCleanRemovalInternal(pin: String?): CleanRemovalResult {
        if (!isParentDevice() && hasOwnerPin() && (pin == null || !verifyOwnerPin(pin))) {
            return CleanRemovalResult(
                ok = false,
                complete = false,
                status = CleanRemovalStatus.PIN_REJECTED,
                pinValid = false,
                message = "Incorrect Owner PIN.",
            )
        }
        ownerUnlockedUntilMs = System.currentTimeMillis() + 10 * 60_000L
        return synchronized(enforcementLock) {
            executeFullCleanUnsuspendLocked(
                removeDeviceAdminOnSuccess = true,
                reason = "uninstall",
            )
        }
    }

    private fun repairSuspendedAppsInternal(pin: String?): CleanRemovalResult {
        if (!isParentDevice() && hasOwnerPin() && !isOwnerUnlocked() && (pin == null || !verifyOwnerPin(pin))) {
            return CleanRemovalResult(
                ok = false,
                complete = false,
                status = CleanRemovalStatus.PIN_REJECTED,
                pinValid = false,
                message = "Owner PIN required to repair suspended apps.",
            )
        }
        ownerUnlockedUntilMs = maxOf(ownerUnlockedUntilMs, System.currentTimeMillis() + OWNER_MAINTENANCE_MS)
        return synchronized(enforcementLock) {
            executeFullCleanUnsuspendLocked(
                removeDeviceAdminOnSuccess = false,
                reason = "manual_repair",
            )
        }
    }

    private fun executeFullCleanUnsuspendLocked(
        removeDeviceAdminOnSuccess: Boolean,
        reason: String,
        onlyIfAnythingToClean: Boolean = false,
    ): CleanRemovalResult {
        val nowMs = System.currentTimeMillis()
        val trackedSnapshot: Set<String>
        val pendingSnapshot: Set<String>
        val pendingCleanSnapshot: Set<String>
        val lockAllSnapshot: List<String>
        val rulePackages: Set<String>
        synchronized(lock) {
            trackedSnapshot = suspendedPackages.toSet()
            pendingSnapshot = pendingUnsuspend.toSet()
            pendingCleanSnapshot = pendingCleanRemovalPackages.toSet()
            lockAllSnapshot = lockAllState.suspendedPackages
            rulePackages = policy.rules.keys.toSet()
            if (!onlyIfAnythingToClean) {
                policy = policy.copy(enabled = false, hideFromRecents = false)
                lockAllState = lockAllState.copy(
                    active = false,
                    mode = LockAllMode.NONE,
                    snapshot = null,
                    failedCount = 0,
                    failedPackages = emptyList(),
                )
                overlayBlockedPackages.clear()
                persistPolicyLocked()
                persistLockAllLocked()
            }
        }
        if (!onlyIfAnythingToClean) {
            LockScheduleManager.cancelScheduleAlarms(app)
            LockScheduleManager.cancelKeepalivePing(app)
        }

        fun persistBlockedOffline(extraUnverified: Collection<String> = emptyList()): CleanRemovalResult {
            val offlinePending = LockAllRestore.selectCleanRemovalUnsuspendTargets(
                trackedSuspended = trackedSnapshot,
                pendingUnsuspend = pendingSnapshot,
                pendingCleanRemovalPackages = pendingCleanSnapshot,
                lockAllSuspended = lockAllSnapshot,
                serverTrackedSuspended = emptyList(),
                osSuspendedCandidates = emptyList(),
                extraCandidates = rulePackages + AppLockPolicy.YOUTUBE_PACKAGE + extraUnverified,
                includeAllAppStores = true,
            ).sorted()
            val msg = "Built-in server / Shizuku is offline; ${offlinePending.size} app(s)/store(s) could not be verified unsuspended. Reconnect Built-in Server (ADB / Wireless Debugging) before uninstalling so suspended apps and app stores are not left stuck."
            synchronized(lock) {
                pendingCleanRemoval = true
                pendingCleanRemovalPackages.clear()
                pendingCleanRemovalPackages += offlinePending
                suspendedPackages += offlinePending
                pendingUnsuspend += offlinePending
                overlayBlockedPackages.clear()
                lockAllState = lockAllState.copy(suspendedPackages = offlinePending)
                persistSuspensionStateLocked()
                persistCleanRemovalStateLocked()
                persistLockAllLocked()
            }
            _cleanRemovalState.value = CleanRemovalState(
                pending = true,
                status = CleanRemovalStatus.BLOCKED_SERVER_OFFLINE,
                pendingPackages = offlinePending,
                message = msg,
                lastUpdatedAtMs = System.currentTimeMillis(),
            )
            recordAlert("clean_removal_blocked_server_offline", msg)
            return CleanRemovalResult(
                ok = false,
                complete = false,
                status = CleanRemovalStatus.BLOCKED_SERVER_OFFLINE,
                pinValid = true,
                serverWasOffline = true,
                unsuspendedCount = 0,
                remainingSuspendedCount = offlinePending.size,
                remainingSuspendedPackages = offlinePending,
                message = msg,
            )
        }

        if (!vd.isServerConnected) {
            if (onlyIfAnythingToClean) {
                return CleanRemovalResult(
                    ok = true,
                    complete = true,
                    status = CleanRemovalStatus.IDLE,
                    pinValid = true,
                    serverWasOffline = false,
                )
            }
            return persistBlockedOffline()
        }

        // 1. Disable UID 2000 watchdog FIRST so it cannot re-suspend any package during or after cleanup.
        runCatching { vd.configureWatchdog(false, app.packageName, "", "", emptyList()) }
        if (!vd.isServerConnected) {
            return if (onlyIfAnythingToClean) {
                CleanRemovalResult(ok = true, complete = true, status = CleanRemovalStatus.IDLE, pinValid = true)
            } else {
                persistBlockedOffline()
            }
        }

        // 2. Discover EVERY suspended / tracked package from local state, UID 2000 tracked file, and OS state (including app stores).
        val candidates = enumerateLockableCandidates()
        val serverTracked = vd.listTrackedSuspendedPackages()
        val probeCandidates = linkedSetOf<String>().apply {
            addAll(candidates)
            addAll(trackedSnapshot)
            addAll(pendingSnapshot)
            addAll(pendingCleanSnapshot)
            addAll(lockAllSnapshot)
            addAll(serverTracked)
            addAll(rulePackages)
            add(AppLockPolicy.YOUTUBE_PACKAGE)
            addAll(LockAllPackages.APP_STORE_PACKAGES)
        }
        val osSuspended = vd.filterSuspendedPackages(probeCandidates)
        if (!vd.isServerConnected) {
            return if (onlyIfAnythingToClean) {
                CleanRemovalResult(ok = true, complete = true, status = CleanRemovalStatus.IDLE, pinValid = true)
            } else {
                persistBlockedOffline(serverTracked)
            }
        }

        val toUnsuspend = LockAllRestore.selectCleanRemovalUnsuspendTargets(
            trackedSuspended = trackedSnapshot,
            pendingUnsuspend = pendingSnapshot,
            pendingCleanRemovalPackages = pendingCleanSnapshot,
            lockAllSuspended = lockAllSnapshot,
            serverTrackedSuspended = serverTracked,
            osSuspendedCandidates = osSuspended,
            extraCandidates = emptyList(),
            includeAllAppStores = false,
        )

        if (onlyIfAnythingToClean && toUnsuspend.isEmpty()) {
            return CleanRemovalResult(
                ok = true,
                complete = true,
                status = CleanRemovalStatus.IDLE,
                pinValid = true,
            )
        }

        // 3. Unsuspend every target with per-package verification.
        val unsFailed = if (toUnsuspend.isNotEmpty()) unsuspendVerified(toUnsuspend) else emptySet()
        if (!vd.isServerConnected) {
            val unverified = if (unsFailed.isNotEmpty()) unsFailed else toUnsuspend
            return persistBlockedOffline(unverified)
        }

        // 4. Final OS verification check confirming 0 packages (including app stores & UID 2000 tracked) remain suspended.
        val remainingServerTracked = vd.listTrackedSuspendedPackages()
        val verifyCandidates = linkedSetOf<String>().apply {
            addAll(toUnsuspend)
            addAll(remainingServerTracked)
            addAll(trackedSnapshot)
            addAll(pendingSnapshot)
            addAll(pendingCleanSnapshot)
            addAll(lockAllSnapshot)
            addAll(LockAllPackages.APP_STORE_PACKAGES)
            addAll(osSuspended)
        }
        val stillOsSuspended = vd.filterSuspendedPackages(verifyCandidates)
        if (!vd.isServerConnected) {
            return persistBlockedOffline(unsFailed + verifyCandidates)
        }

        val remainingFailed = (unsFailed + stillOsSuspended).distinct().sorted()
        val unsuspendedCount = toUnsuspend.count { it !in remainingFailed }

        if (remainingFailed.isNotEmpty()) {
            val sample = remainingFailed.take(5).joinToString(", ")
            val msg = "Clean removal incomplete ($reason): ${remainingFailed.size} package(s) remain suspended ($sample). Do not uninstall until resolved."
            synchronized(lock) {
                pendingCleanRemoval = true
                pendingCleanRemovalPackages.clear()
                pendingCleanRemovalPackages += remainingFailed
                for (pkg in toUnsuspend) {
                    if (pkg in remainingFailed) {
                        suspendedPackages += pkg
                        pendingUnsuspend += pkg
                    } else {
                        suspendedPackages.remove(pkg)
                        pendingUnsuspend.remove(pkg)
                    }
                }
                suspendedPackages += remainingFailed
                pendingUnsuspend += remainingFailed
                overlayBlockedPackages.clear()
                lockAllState = lockAllState.copy(suspendedPackages = remainingFailed)
                persistSuspensionStateLocked()
                persistCleanRemovalStateLocked()
                persistLockAllLocked()
            }
            _cleanRemovalState.value = CleanRemovalState(
                pending = true,
                status = CleanRemovalStatus.BLOCKED_UNSUSPEND_FAILED,
                pendingPackages = remainingFailed,
                message = msg,
                lastUpdatedAtMs = System.currentTimeMillis(),
            )
            recordAlert("clean_removal_unsuspend_failed", msg)
            return CleanRemovalResult(
                ok = false,
                complete = false,
                status = CleanRemovalStatus.BLOCKED_UNSUSPEND_FAILED,
                pinValid = true,
                serverWasOffline = false,
                unsuspendedCount = unsuspendedCount,
                remainingSuspendedCount = remainingFailed.size,
                remainingSuspendedPackages = remainingFailed,
                message = msg,
            )
        }

        // 5. Verified 0 suspended! Clear persisted state, ensure watchdog stays off, and optionally deactivate Device Admin.
        runCatching { vd.configureWatchdog(false, app.packageName, "", "", emptyList()) }
        synchronized(lock) {
            pendingCleanRemoval = false
            pendingCleanRemovalPackages.clear()
            suspendedPackages.clear()
            pendingUnsuspend.clear()
            overlayBlockedPackages.clear()
            lockAllState = lockAllState.copy(
                active = false,
                mode = LockAllMode.NONE,
                snapshot = null,
                failedCount = 0,
                failedPackages = emptyList(),
                lastRestoreFailedCount = 0,
                lastRestoreFailedPackages = emptyList(),
                suspendedPackages = emptyList(),
            )
            persistSuspensionStateLocked()
            persistCleanRemovalStateLocked()
            persistLockAllLocked()
        }
        if (removeDeviceAdminOnSuccess) {
            runCatching {
                val dpm = app.getSystemService(DevicePolicyManager::class.java)
                val comp = MuseDeviceAdminReceiver.component(app)
                if (dpm?.isAdminActive(comp) == true) dpm.removeActiveAdmin(comp)
            }
        }
        val doneMsg = "Verified: all apps and app stores are unsuspended ($unsuspendedCount restored)."
        _cleanRemovalState.value = CleanRemovalState(
            pending = false,
            status = CleanRemovalStatus.COMPLETE,
            pendingPackages = emptyList(),
            message = doneMsg,
            lastUpdatedAtMs = nowMs,
        )
        return CleanRemovalResult(
            ok = true,
            complete = true,
            status = CleanRemovalStatus.COMPLETE,
            pinValid = true,
            serverWasOffline = false,
            unsuspendedCount = unsuspendedCount,
            remainingSuspendedCount = 0,
            remainingSuspendedPackages = emptyList(),
            message = doneMsg,
        )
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
            code.startsWith("suspend_reasserted") ||
            code.startsWith("store_suspend_failed") ||
            code.startsWith("suspend_failed") ||
            code == "accessibility_disabled" ||
            code == "device_admin_disabled" ||
            code == "shizuku_server_died" ||
            code == "owner_pin_failed" ||
            code == "recents_swiped" ||
            code == "force_stop_recovered" ||
            code == "a11y_reasserted" ||
            code == "a11y_reassert_failed" ||
            code == "a11y_rebound" ||
            code == "a11y_rebind_failed" ||
            code == "reboot_needs_adb" ||
            code == "usage_access_revoked" ||
            code == "clock_changed" ||
            code == "lock_all_bypass_attempt"

    fun sendDeviceOnlineBeaconAsync(force: Boolean) {
        if (isParentDevice()) return
        val svc = MuseLinkService.instance ?: return
        if (!svc.isConnected) return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!ChildPresencePolicy.shouldSendChildHeartbeat(lastOnlineBeaconMs, nowElapsed, force)) return
        if (!sendingOnlineBeacon.compareAndSet(false, true)) return
        relayScope.launch {
            try {
                val liveSvc = MuseLinkService.instance ?: return@launch
                if (!liveSvc.isConnected) return@launch
                val nowMs = System.currentTimeMillis()
                val (batteryPct, charging) = readBatteryInfo()
                val compactStatus = buildStatusJson(compact = true).toString()
                val modeWire = synchronized(lock) { lockAllState.mode.wire }
                val prompt = ChildRelayPrompt.deviceOnline(
                    epochMs = nowMs,
                    lockMode = modeWire,
                    batteryPct = batteryPct,
                    charging = charging,
                    statusJson = compactStatus,
                )
                val outcome = liveSvc.sendParentRelay(
                    chatId = CHILD_ALERT_CHAT_UUID,
                    message = prompt,
                    isSatisfied = { false },
                    onReply = {},
                )
                if (outcome is ParentRelayTurn.Outcome.Completed &&
                    (outcome.satisfiedByPush || outcome.replies.isNotEmpty())
                ) {
                    lastOnlineBeaconMs = SystemClock.elapsedRealtime()
                }
            } finally {
                sendingOnlineBeacon.set(false)
            }
        }
    }

    fun onScreenStateChanged(interactive: Boolean) {
        if (isParentDevice()) return
        val now = System.currentTimeMillis()
        if (interactive) {
            lastScreenOnMs = now
            sendDeviceOnlineBeaconAsync(force = false)
        } else {
            lastScreenOffMs = now
            flushUsageNow()
        }
    }

    fun onBootCompleted(onComplete: (() -> Unit)? = null) {
        if (isParentDevice()) {
            onComplete?.invoke()
            return
        }
        clockAnchorWallMs = nowMs()
        clockAnchorElapsedMs = SystemClock.elapsedRealtime()
        if (!hasPendingCleanRemoval()) {
            recordAlert(
                "reboot_needs_adb",
                "Phone rebooted: lock state persisted & already-suspended apps stay suspended; run ADB start command to re-enable embedded server.",
            )
        }
        worker.execute {
            try {
                if (isParentDevice() || hasPendingCleanRemoval()) return@execute
                val sched = synchronized(lock) { lockSchedule }
                LockScheduleManager.syncScheduleAlarms(app, sched, isParentDevice = false, nowMs = nowMs(), zone = zoneId())
                checkScheduleCatchUpNow()
                reconcileNow()
            } finally {
                onComplete?.invoke()
            }
        }
    }

    fun onSystemClockChanged(actionName: String, onComplete: (() -> Unit)? = null) {
        if (isParentDevice()) {
            onComplete?.invoke()
            return
        }
        val wallNow = nowMs()
        val elapsedNow = SystemClock.elapsedRealtime()
        val expectedWall = clockAnchorWallMs + (elapsedNow - clockAnchorElapsedMs)
        val driftMs = kotlin.math.abs(wallNow - expectedWall)
        clockAnchorWallMs = wallNow
        clockAnchorElapsedMs = elapsedNow
        if (driftMs > CLOCK_TAMPER_THRESHOLD_MS && !isOwnerUnlocked()) {
            val driftMin = driftMs / 60_000L
            recordAlert(
                "tamper_attempt:clock_changed",
                "System clock/timezone changed ($actionName, jump ~${driftMin}m) without Owner PIN.",
            )
        }
        worker.execute {
            try {
                if (isParentDevice() || hasPendingCleanRemoval()) return@execute
                val sched = synchronized(lock) { lockSchedule }
                LockScheduleManager.syncScheduleAlarms(app, sched, isParentDevice = false, nowMs = nowMs(), zone = zoneId())
                checkScheduleCatchUpNow()
            } finally {
                onComplete?.invoke()
            }
        }
    }

    fun onScheduledNightLockAlarm(onComplete: (() -> Unit)? = null) {
        if (isParentDevice()) {
            onComplete?.invoke()
            return
        }
        worker.execute {
            try {
                handleScheduledNightLockNow()
            } finally {
                onComplete?.invoke()
            }
        }
    }

    internal fun handleScheduledNightLockNow() {
        if (isParentDevice()) return
        val sched = synchronized(lock) { lockSchedule }
        if (!sched.enabled) {
            LockScheduleManager.cancelScheduleAlarms(app)
            return
        }
        val now = nowMs()
        val zone = zoneId()
        // Allow up to 60s early AlarmManager delivery, but ignore stale alarms firing hours outside the window.
        val cycleDate = sched.activeNightCycleDate(now, zone)
            ?: sched.activeNightCycleDate(now + EARLY_ALARM_GRACE_MS, zone)
        if (cycleDate == null) {
            LockScheduleManager.syncScheduleAlarms(app, sched, isParentDevice = false, nowMs = now, zone = zone)
            return
        }
        val curState = synchronized(lock) { lockAllState }
        val nextAnchor = if (sched.isInsideNightWindow(now, zone)) now else now + EARLY_ALARM_GRACE_MS
        // Never overwrite an active manual parent Lock-All's source with "schedule".
        if (curState.isLocked && curState.source != "schedule") {
            synchronized(lock) {
                lockSchedule = lockSchedule.copy(lastTriggeredNightDate = cycleDate)
                persistScheduleLocked()
            }
            LockScheduleManager.syncScheduleAlarms(app, synchronized(lock) { lockSchedule }, isParentDevice = false, nowMs = nextAnchor, zone = zone)
            return
        }
        val mode = if (sched.nightLockMode == LockAllMode.NONE) LockAllMode.ALL else sched.nightLockMode
        if (sched.lastTriggeredNightDate == cycleDate && curState.isLocked && curState.mode == mode) {
            LockScheduleManager.syncScheduleAlarms(app, sched, isParentDevice = false, nowMs = nextAnchor, zone = zone)
            return
        }
        applyLockAllInternal(mode = mode, source = "schedule", requestId = null)
        synchronized(lock) {
            lockSchedule = lockSchedule.copy(lastTriggeredNightDate = cycleDate)
            persistScheduleLocked()
        }
        LockScheduleManager.syncScheduleAlarms(app, synchronized(lock) { lockSchedule }, isParentDevice = false, nowMs = nextAnchor, zone = zone)
        sendDeviceOnlineBeaconAsync(force = true)
    }

    fun onScheduledMorningUnlockAlarm(onComplete: (() -> Unit)? = null) {
        if (isParentDevice()) {
            onComplete?.invoke()
            return
        }
        worker.execute {
            try {
                handleScheduledMorningUnlockNow()
            } finally {
                onComplete?.invoke()
            }
        }
    }

    internal fun handleScheduledMorningUnlockNow() {
        if (isParentDevice()) return
        val sched = synchronized(lock) { lockSchedule }
        if (!sched.enabled) {
            LockScheduleManager.cancelScheduleAlarms(app)
            return
        }
        val now = nowMs()
        val zone = zoneId()
        // Ignore stale morning alarms that fire firmly inside the night window (allowing up to 60s early delivery).
        if (sched.isInsideNightWindow(now, zone) && sched.isInsideNightWindow(now + EARLY_ALARM_GRACE_MS, zone)) {
            LockScheduleManager.syncScheduleAlarms(app, sched, isParentDevice = false, nowMs = now, zone = zone)
            return
        }
        val today = todayStr()
        val curState = synchronized(lock) { lockAllState }
        val nextAnchor = if (!sched.isInsideNightWindow(now, zone)) now else now + EARLY_ALARM_GRACE_MS
        if (sched.lastTriggeredMorningDate == today && !curState.isLocked) {
            LockScheduleManager.syncScheduleAlarms(app, sched, isParentDevice = false, nowMs = nextAnchor, zone = zone)
            return
        }
        // Only auto-unlock schedule-initiated locks so manual parent Lock-All is never weakened.
        if (curState.isLocked && curState.source == "schedule") {
            restoreNormalInternal(source = "schedule", requestId = null)
        }
        synchronized(lock) {
            lockSchedule = lockSchedule.copy(lastTriggeredMorningDate = today)
            persistScheduleLocked()
        }
        LockScheduleManager.syncScheduleAlarms(app, synchronized(lock) { lockSchedule }, isParentDevice = false, nowMs = nextAnchor, zone = zone)
        sendDeviceOnlineBeaconAsync(force = true)
    }

    fun checkScheduleCatchUpAsync() {
        if (isParentDevice() || hasPendingCleanRemoval()) return
        worker.execute { checkScheduleCatchUpNow() }
    }

    fun checkScheduleCatchUpIfDue() {
        if (isParentDevice()) return
        if (!synchronized(lock) { lockSchedule.enabled }) return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastScheduleCheckMs >= SCHEDULE_CHECK_INTERVAL_MS) {
            lastScheduleCheckMs = nowElapsed
            checkScheduleCatchUpAsync()
        }
    }

    internal fun checkScheduleCatchUpNow() {
        if (isParentDevice()) return
        val sched = synchronized(lock) { lockSchedule }
        if (!sched.enabled) return
        val now = nowMs()
        val zone = zoneId()
        val activeCycle = sched.activeNightCycleDate(now, zone)
        if (activeCycle != null) {
            val curState = synchronized(lock) { lockAllState }
            val mode = if (sched.nightLockMode == LockAllMode.NONE) LockAllMode.ALL else sched.nightLockMode
            if (curState.isLocked && curState.source != "schedule") {
                if (sched.lastTriggeredNightDate != activeCycle) {
                    synchronized(lock) {
                        lockSchedule = lockSchedule.copy(lastTriggeredNightDate = activeCycle)
                        persistScheduleLocked()
                    }
                }
            } else if (
                sched.lastTriggeredNightDate != activeCycle ||
                (curState.isLocked && curState.source == "schedule" && curState.mode != mode)
            ) {
                applyLockAllInternal(mode = mode, source = "schedule", requestId = null)
                synchronized(lock) {
                    lockSchedule = lockSchedule.copy(lastTriggeredNightDate = activeCycle)
                    persistScheduleLocked()
                }
            }
        } else {
            val today = todayStr()
            val curState = synchronized(lock) { lockAllState }
            if (curState.isLocked && curState.source == "schedule") {
                restoreNormalInternal(source = "schedule", requestId = null)
                synchronized(lock) {
                    lockSchedule = lockSchedule.copy(lastTriggeredMorningDate = today)
                    persistScheduleLocked()
                }
            }
        }
        LockScheduleManager.syncScheduleAlarms(app, synchronized(lock) { lockSchedule }, isParentDevice = false, nowMs = now, zone = zone)
    }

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
        val now = SystemClock.elapsedRealtime()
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
        val pendingPkgs = synchronized(lock) {
            if (pendingCleanRemoval) pendingCleanRemovalPackages.toList().sorted() else null
        }
        if (pendingPkgs != null) {
            _cleanRemovalState.value = CleanRemovalState(
                pending = true,
                status = CleanRemovalStatus.BLOCKED_SERVER_OFFLINE,
                pendingPackages = pendingPkgs,
                message = "Built-in server / Shizuku disconnected ($reason) while clean removal is pending (${pendingPkgs.size} app(s)/store(s)). Reconnect before uninstalling.",
                lastUpdatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun onPackageInstalled(packageName: String) {
        if (isParentDevice() || packageName == app.packageName) return
        cachedInstalledAtMs = 0L
        cachedCameraGalleryAtMs = 0L
        worker.execute {
            if (isParentDevice()) return@execute
            val installed = scanInstalledApps(force = true)
            val meta = installed.firstOrNull { it.packageName == packageName }
            val detected = meta?.detectedGroup ?: classifyInstalledPackage(packageName)
            val camGallery = cameraGalleryAllowlist()
            val today = todayStr()
            val decision = synchronized(lock) {
                val detectedMap = installed.associate { it.packageName to it.detectedGroup } + (packageName to detected)
                AppLockEvaluator.evaluate(
                    packageName = packageName,
                    detectedGroup = detected,
                    policy = policy,
                    usageByPackage = usageByPackage,
                    detectedGroups = detectedMap,
                    nowMs = System.currentTimeMillis(),
                    protectedPackages = protectedPackages(),
                    lockAll = lockAllState,
                    cameraGalleryAllowlist = camGallery,
                    extraTime = extraTime.forDate(today),
                )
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
        val sched = synchronized(lock) { lockSchedule }
        if (sched.enabled) {
            val now = nowMs()
            val zone = zoneId()
            val activeCycle = sched.activeNightCycleDate(now, zone)
            val curState = synchronized(lock) { lockAllState }
            if (
                activeCycle != null &&
                sched.lastTriggeredNightDate != activeCycle &&
                (!curState.isLocked || curState.source == "schedule")
            ) {
                checkScheduleCatchUpAsync()
                val mode = if (sched.nightLockMode == LockAllMode.NONE) LockAllMode.ALL else sched.nightLockMode
                val camGallery = cameraGalleryAllowlist()
                val exempt = isProtected(packageName) ||
                    (mode == LockAllMode.EXCEPT_CAMERA_GALLERY && packageName in camGallery)
                if (!exempt) {
                    if (!vd.isServerConnected) {
                        synchronized(lock) { overlayBlockedPackages += packageName }
                    }
                    val detected = installedMap()
                    val det = detected[packageName] ?: AppLockClassifier.classify(packageName, -1)
                    val effGroup = AppLockEvaluator.effectiveGroup(packageName, det, synchronized(lock) { policy })
                    val ownUsed = synchronized(lock) { usageByPackage[packageName] ?: 0 }
                    return AppLockDecision(true, "lock_all:${mode.wire}", effGroup, ownUsed, 0, false)
                }
            } else if (activeCycle == null && curState.isLocked && curState.source == "schedule") {
                checkScheduleCatchUpAsync()
            }
        }
        val decision = evaluatePackage(packageName)
        if (!decision.locked) {
            synchronized(lock) { overlayBlockedPackages.remove(packageName) }
            return null
        }
        if (decision.reason?.startsWith("lock_all") == true && !isOwnerUnlocked()) {
            recordAlert("lock_all_bypass_attempt", "Attempted to open ${labelFor(packageName)} while phone is locked.")
        }
        if (vd.isServerConnected) {
            worker.execute { enforceLockOnPackage(packageName) }
        } else {
            synchronized(lock) { overlayBlockedPackages += packageName }
        }
        return decision
    }

    /** Called every ~1 second by MuseLinkService to track usage, roll midnight, check schedules, and drain UID 2000 watchdog events. */
    fun tickOneSecond() {
        if (isParentDevice()) return
        val nowMs = nowMs()
        val nowElapsed = SystemClock.elapsedRealtime()
        checkMidnightRollover()

        // Detect silent clock jump even if ACTION_TIME_CHANGED wasn't delivered.
        val expectedWall = clockAnchorWallMs + (nowElapsed - clockAnchorElapsedMs)
        if (kotlin.math.abs(nowMs - expectedWall) > CLOCK_TAMPER_THRESHOLD_MS) {
            onSystemClockChanged("clock_drift")
        } else {
            clockAnchorWallMs = nowMs
            clockAnchorElapsedMs = nowElapsed
        }

        // Detect Usage Access revocation tamper.
        val usageNowGranted = hasUsageStatsPermission()
        if (usageAccessWasGranted && !usageNowGranted && !isOwnerUnlocked()) {
            recordAlert("tamper_attempt:usage_access_revoked", "Usage Access permission was revoked without Owner PIN.")
            if (vd.isServerConnected) syncWatchdogAsync()
        }
        usageAccessWasGranted = usageNowGranted

        if (PilotAccessibilityService.current == null && vd.isServerConnected) {
            maybeRebindAccessibilityAsync()
        }

        // Schedule catch-up every 30s in case an OEM delayed an AlarmManager trigger.
        checkScheduleCatchUpIfDue()

        // Periodic child online heartbeat while Muse link is connected (awake or backgrounded).
        if (MuseLinkService.instance?.isConnected == true &&
            ChildPresencePolicy.shouldSendChildHeartbeat(lastOnlineBeaconMs, nowElapsed, force = false)
        ) {
            sendDeviceOnlineBeaconAsync(force = false)
        }

        // Authoritative sync from Android UsageStatsManager every ~10s so limits fire even across Accessibility gaps.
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
            val camGallery = cameraGalleryAllowlist()
            val today = todayStr()
            val newlyLocked: AppLockDecision? = synchronized(lock) {
                if (isParentDevice() || (!policy.enabled && !lockAllState.isLocked)) return@synchronized null
                val prev = usageByPackage[front] ?: 0
                val next = prev + 1
                usageByPackage[front] = next
                if (next > (usageFloorByPackage[front] ?: 0)) {
                    usageFloorByPackage[front] = next
                }
                ticksSinceFlush++
                if (ticksSinceFlush >= 15) {
                    ticksSinceFlush = 0
                    persistUsageLocked()
                }
                val detected = installedMap()
                val det = detected[front] ?: AppLockClassifier.classify(front, -1)
                val dec = AppLockEvaluator.evaluate(
                    packageName = front,
                    detectedGroup = det,
                    policy = policy,
                    usageByPackage = usageByPackage,
                    detectedGroups = detected,
                    nowMs = nowMs,
                    protectedPackages = protectedPackages(),
                    lockAll = lockAllState,
                    cameraGalleryAllowlist = camGallery,
                    extraTime = extraTime.forDate(today),
                )
                if (dec.locked) dec else null
            }
            if (newlyLocked != null) {
                worker.execute {
                    val lockedNow = if (newlyLocked.isGroupLimit) {
                        computeAllLockedPackages()
                    } else {
                        setOf(front)
                    }
                    if (vd.isServerConnected && lockedNow.size > 1) {
                        suspendBatchAndTrack(lockedNow)
                    } else {
                        for (pkg in lockedNow) enforceLockOnPackage(pkg)
                    }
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
        decision.reason == "lock_all:${LockAllMode.EXCEPT_CAMERA_GALLERY.wire}" ->
            "Phone locked by parent (only Camera & Gallery allowed)."
        decision.reason?.startsWith("lock_all") == true -> "Phone locked by parent."
        decision.reason == "blocked_by_owner" -> "Blocked by owner."
        decision.isGroupLimit -> "${decision.group.wire.replaceFirstChar(Char::uppercase)} shared daily limit (${decision.limitMinutes} min) reached."
        decision.limitMinutes != null -> "Daily limit (${decision.limitMinutes} min) reached."
        else -> "Locked by MuseDive."
    }

    override suspend fun handleAppLock(params: Params): JsonObject = withContext(Dispatchers.IO) {
        val action = params.string("action")?.trim()?.lowercase()
            ?: return@withContext LinkResult.error("phone.app_lock requires action")

        // Hard safety invariant: Parent devices must NEVER lock themselves or enforce local limits.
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

        // Reject expired queued commands cleanly before doing any work.
        val expiresAtMs = params.long("expires_at_ms")
        if (expiresAtMs != null && expiresAtMs > 0L && System.currentTimeMillis() > expiresAtMs) {
            return@withContext LinkResult.error("command_expired: command expired before delivery")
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
            "lock_all" -> {
                val rawMode = params.string("mode") ?: "all"
                val mode = LockAllMode.parse(rawMode)
                if (mode == LockAllMode.NONE) {
                    return@withContext LinkResult.error("mode must be all or except_camera_gallery")
                }
                val reqId = params.string("request_id")?.trim()?.takeIf { it.isNotEmpty() }
                val source = params.string("source")?.trim()?.takeIf { it.isNotEmpty() } ?: "manual"
                val state = applyLockAllInternal(mode = mode, source = source, requestId = reqId)
                LinkResult.ok(
                    buildStatusJson(
                        extra = mapOf(
                            "mode" to JsonPrimitive(state.mode.wire),
                            "blocked" to JsonPrimitive(state.blockedCount),
                            "total" to JsonPrimitive(state.totalCount),
                            "failed" to JsonPrimitive(state.failedCount),
                            "failed_packages" to JsonArray(state.failedPackages.map(::JsonPrimitive)),
                            "applied_at_ms" to JsonPrimitive(state.appliedAtMs),
                        ),
                    ),
                )
            }
            "restore_normal" -> {
                val reqId = params.string("request_id")?.trim()?.takeIf { it.isNotEmpty() }
                val source = params.string("source")?.trim()?.takeIf { it.isNotEmpty() } ?: "manual"
                val res = restoreNormalInternal(source = source, requestId = reqId)
                val payload = buildStatusJson(
                    extra = mapOf(
                        "restored" to JsonPrimitive(res.restored),
                        "still_locked" to JsonPrimitive(res.stillLocked),
                        "failed" to JsonPrimitive(res.failed),
                        "failed_packages" to JsonArray(res.failedPackages.map(::JsonPrimitive)),
                        "verified" to JsonPrimitive(res.failed == 0),
                        "restored_at_ms" to JsonPrimitive(res.restoredAtMs),
                    ),
                )
                if (res.failed > 0) {
                    val sample = res.failedPackages.take(5).joinToString(", ")
                    LinkResult.error(
                        "restore_unsuspend_failed: ${res.failed} package(s) remain suspended ($sample)",
                        payload,
                    )
                } else {
                    LinkResult.ok(payload)
                }
            }
            "grant_extra_time" -> {
                val reqId = params.string("request_id")?.trim()?.takeIf { it.isNotEmpty() }
                if (reqId != null && hasAppliedRequest(reqId)) {
                    return@withContext LinkResult.ok(buildStatusJson(extra = mapOf("idempotent_replay" to JsonPrimitive(true))))
                }
                val minutes = params.int("minutes")?.takeIf { it > 0 }?.coerceAtMost(240)
                    ?: return@withContext LinkResult.error("minutes (> 0) is required")
                val rawTarget = params.string("target")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: resolveTargetPackage(params)
                    ?: return@withContext LinkResult.error("target, package, or name is required")
                val normalizedTarget = when (rawTarget.lowercase()) {
                    "games", "group:games" -> ExtraTimeState.TARGET_GAMES
                    "social", "social_media", "group:social" -> ExtraTimeState.TARGET_SOCIAL
                    else -> rawTarget
                }
                val today = todayStr()
                val durMin = params.int("duration_min")?.takeIf { it > 0 }
                synchronized(lock) {
                    if (normalizedTarget == ExtraTimeState.TARGET_GAMES || normalizedTarget == ExtraTimeState.TARGET_SOCIAL) {
                        extraTime = extraTime.addBonus(today, normalizedTarget, minutes)
                        persistExtraTimeLocked()
                    } else {
                        val rule = policy.rules[normalizedTarget]
                        if (rule?.mode == AppOverrideMode.BLOCK || durMin != null) {
                            val unlockMin = (durMin ?: minutes).coerceIn(1, 240)
                            val until = System.currentTimeMillis() + unlockMin * 60_000L
                            val current = rule ?: AppLockRule(normalizedTarget)
                            val updated = current.copy(tempUnlockUntilMs = until)
                            policy = policy.copy(rules = policy.rules.toMutableMap().apply { put(normalizedTarget, updated) })
                            mirrorPolicyIntoSnapshotLocked()
                            persistPolicyLocked()
                        } else {
                            extraTime = extraTime.addBonus(today, normalizedTarget, minutes)
                            persistExtraTimeLocked()
                        }
                    }
                    reqId?.let(::recordAppliedRequestLocked)
                }
                reconcileNow()
                LinkResult.ok(
                    buildStatusJson(
                        extra = mapOf(
                            "target" to JsonPrimitive(normalizedTarget),
                            "minutes" to JsonPrimitive(minutes),
                        ),
                    ),
                )
            }
            "set_schedule" -> {
                val reqId = params.string("request_id")?.trim()?.takeIf { it.isNotEmpty() }
                if (reqId != null && hasAppliedRequest(reqId)) {
                    return@withContext LinkResult.ok(buildStatusJson(extra = mapOf("idempotent_replay" to JsonPrimitive(true))))
                }
                val enabled = params.flag("enabled")
                val nightTimeRaw = params.string("night_lock_time")?.trim()?.takeIf { it.isNotEmpty() }
                val morningTimeRaw = params.string("morning_unlock_time")?.trim()?.takeIf { it.isNotEmpty() }
                val nightMin = nightTimeRaw?.let {
                    LockSchedule.parseTimeMinutes(it)
                        ?: return@withContext LinkResult.error("invalid night_lock_time (expected HH:mm)")
                }
                val morningMin = morningTimeRaw?.let {
                    LockSchedule.parseTimeMinutes(it)
                        ?: return@withContext LinkResult.error("invalid morning_unlock_time (expected HH:mm)")
                }
                val rawMode = params.string("mode")
                val parsedMode = if (rawMode != null) {
                    LockAllMode.parse(rawMode).takeIf { it != LockAllMode.NONE }
                        ?: return@withContext LinkResult.error("schedule mode must be all or except_camera_gallery")
                } else null
                val daysStr = params.string("days")
                val parsedDays = daysStr?.split(',')?.mapNotNull { it.trim().toIntOrNull()?.takeIf { d -> d in 1..7 } }?.toSet()
                    ?.takeIf { it.isNotEmpty() }
                val cur = synchronized(lock) { lockSchedule }
                val effNight = nightMin?.let(LockSchedule::formatTimeMinutes) ?: cur.nightLockTime
                val effMorning = morningMin?.let(LockSchedule::formatTimeMinutes) ?: cur.morningUnlockTime
                if (LockSchedule.normalizeWindow(effNight, effMorning) == null) {
                    return@withContext LinkResult.error("night_lock_time and morning_unlock_time must be different")
                }
                val updated = synchronized(lock) {
                    val prev = lockSchedule
                    val nextEnabled = enabled ?: prev.enabled
                    val nextMode = parsedMode ?: prev.nightLockMode
                    val nextDays = parsedDays ?: prev.daysOfWeek
                    val configChanged = nextEnabled != prev.enabled ||
                        effNight != prev.nightLockTime ||
                        effMorning != prev.morningUnlockTime ||
                        nextMode != prev.nightLockMode ||
                        nextDays != prev.daysOfWeek
                    lockSchedule = prev.copy(
                        enabled = nextEnabled,
                        nightLockTime = effNight,
                        morningUnlockTime = effMorning,
                        nightLockMode = nextMode,
                        daysOfWeek = nextDays,
                        lastTriggeredNightDate = if (configChanged) null else prev.lastTriggeredNightDate,
                        lastTriggeredMorningDate = if (configChanged) null else prev.lastTriggeredMorningDate,
                    )
                    reqId?.let(::recordAppliedRequestLocked)
                    persistScheduleLocked()
                    lockSchedule
                }
                LockScheduleManager.syncScheduleAlarms(app, updated, isParentDevice = false, nowMs = nowMs(), zone = zoneId())
                if (updated.enabled) {
                    checkScheduleCatchUpNow()
                } else if (synchronized(lock) { lockAllState.isLocked && lockAllState.source == "schedule" }) {
                    // Release an active schedule-initiated night lock when the schedule is turned off;
                    // never weaken a manual parent Lock-All.
                    restoreNormalInternal(source = "schedule", requestId = null)
                }
                LinkResult.ok(buildStatusJson())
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
                    mirrorPolicyIntoSnapshotLocked()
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
                val sysSnap = UsageStatsReader.readTodayForegroundSeconds(
                    app,
                    System.currentTimeMillis(),
                    screenActive,
                    lastScreenOffMs,
                    lastScreenOnMs,
                )
                synchronized(lock) {
                    if (all) {
                        usageByPackage.clear()
                        usageBaselineByPackage.clear()
                        usageFloorByPackage.clear()
                        if (sysSnap.granted) {
                            for ((pkg, sec) in sysSnap.secondsByPackage) {
                                if (sec > 0) usageBaselineByPackage[pkg] = sec
                            }
                        }
                    } else {
                        val pkg = resolveTargetPackage(params) ?: return@withContext LinkResult.error("specify package/name or all=true")
                        usageByPackage.remove(pkg)
                        usageFloorByPackage.remove(pkg)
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
                val res = setEnabledInternal(enabled)
                val payload = buildStatusJson(
                    extra = mapOf(
                        "restored" to JsonPrimitive(res.restored),
                        "failed" to JsonPrimitive(res.failedPackages.size),
                        "failed_packages" to JsonArray(res.failedPackages.map(::JsonPrimitive)),
                        "kept_suspended_stores" to JsonArray(res.keptSuspendedStores.map(::JsonPrimitive)),
                        "verified" to JsonPrimitive(res.failedPackages.isEmpty()),
                    ),
                )
                if (res.failedPackages.isNotEmpty()) {
                    val sample = res.failedPackages.take(5).joinToString(", ")
                    LinkResult.error(
                        "enforcement_off_unsuspend_failed: ${res.failedPackages.size} package(s) remain suspended ($sample)",
                        payload,
                    )
                } else {
                    LinkResult.ok(payload)
                }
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

    private data class RestoreResult(
        val restored: Int,
        val stillLocked: Int,
        val failed: Int,
        val failedPackages: List<String>,
        val restoredAtMs: Long,
    )

    private data class SetEnabledResult(
        val restored: Int,
        val failedPackages: List<String>,
        val keptSuspendedStores: List<String>,
    )

    private fun applyLockAllInternal(mode: LockAllMode, source: String, requestId: String?): LockAllState = synchronized(enforcementLock) {
        if (isParentDevice()) return LockAllState()
        val nowMs = System.currentTimeMillis()
        if (requestId != null && hasAppliedRequest(requestId)) {
            return synchronized(lock) { lockAllState }
        }

        // Capture exact pre-lock caps snapshot ONCE before locking; preserve original snapshot when switching modes.
        synchronized(lock) {
            val existingSnap = if (lockAllState.isLocked && lockAllState.snapshot != null) {
                lockAllState.snapshot
            } else {
                LockAllPolicySnapshot(
                    enabled = policy.enabled,
                    gamesLimitMinutes = policy.gamesLimitMinutes,
                    socialLimitMinutes = policy.socialLimitMinutes,
                    rules = policy.rules.toMap(),
                    capturedAtMs = nowMs,
                )
            }
            if (pendingCleanRemoval || pendingCleanRemovalPackages.isNotEmpty()) {
                pendingCleanRemoval = false
                pendingCleanRemovalPackages.clear()
                persistCleanRemovalStateLocked()
                _cleanRemovalState.value = CleanRemovalState()
            }
            lockAllState = lockAllState.copy(
                active = true,
                mode = mode,
                appliedAtMs = nowMs,
                source = source,
                requestId = requestId,
                snapshot = existingSnap,
            )
            persistLockAllLocked()
        }

        val candidates = enumerateLockableCandidates()
        val protected = protectedPackages()
        val camGallery = cameraGalleryAllowlist()
        val targets = LockAllPackages.selectLockAllTargets(candidates, mode, protected, camGallery)

        // If switching from ALL -> EXCEPT_CAMERA_GALLERY, sync watchdog first then unsuspend Camera + Gallery right away.
        val toUnsuspendForMode = if (mode == LockAllMode.EXCEPT_CAMERA_GALLERY) {
            val trackedAndOs = linkedSetOf<String>()
            synchronized(lock) {
                trackedAndOs += suspendedPackages
                trackedAndOs += pendingUnsuspend
                trackedAndOs += lockAllState.suspendedPackages
            }
            if (vd.isServerConnected) {
                trackedAndOs += vd.filterSuspendedPackages(camGallery)
            }
            trackedAndOs.filter { it in camGallery && it !in LockAllPackages.APP_STORE_PACKAGES }
        } else {
            emptyList()
        }

        val failedPkgs: List<String>
        val actuallySuspendedForLockAll: List<String>
        if (vd.isServerConnected) {
            if (toUnsuspendForMode.isNotEmpty()) {
                syncWatchdogWithDesiredLocked(targets.toSet())
                val unsFailed = unsuspendVerified(toUnsuspendForMode)
                synchronized(lock) {
                    for (pkg in toUnsuspendForMode) {
                        if (pkg in unsFailed) {
                            suspendedPackages += pkg
                            pendingUnsuspend += pkg
                        } else {
                            suspendedPackages.remove(pkg)
                            pendingUnsuspend.remove(pkg)
                            overlayBlockedPackages.remove(pkg)
                        }
                    }
                    persistSuspensionStateLocked()
                }
            }
            val failedSet = vd.suspendPackagesBatch(targets)
            failedPkgs = failedSet.toList().sorted()
            actuallySuspendedForLockAll = targets.filter { it !in failedSet }
            synchronized(lock) {
                for (pkg in targets) {
                    if (pkg in failedSet) {
                        overlayBlockedPackages += pkg
                    } else {
                        suspendedPackages += pkg
                        pendingUnsuspend.remove(pkg)
                        overlayBlockedPackages.remove(pkg)
                    }
                }
                persistSuspensionStateLocked()
            }
        } else {
            // UID 2000 server offline: enforce immediately via Accessibility overlay fallback & report as overlay-blocked.
            synchronized(lock) {
                overlayBlockedPackages.clear()
                overlayBlockedPackages += (targets - suspendedPackages)
                persistSuspensionStateLocked()
            }
            failedPkgs = (targets - suspendedPackages).sorted()
            actuallySuspendedForLockAll = synchronized(lock) { targets.filter { it in suspendedPackages } }
        }

        val blockedCount = (targets.size - failedPkgs.size).coerceAtLeast(0)
        val finalState = synchronized(lock) {
            lockAllState = lockAllState.copy(
                active = true,
                mode = mode,
                appliedAtMs = nowMs,
                blockedCount = blockedCount,
                totalCount = targets.size,
                failedCount = failedPkgs.size,
                failedPackages = failedPkgs.take(30),
                source = source,
                requestId = requestId,
                suspendedPackages = actuallySuspendedForLockAll,
            )
            requestId?.let(::recordAppliedRequestLocked)
            persistLockAllLocked()
            lockAllState
        }
        syncWatchdogWithDesiredLocked(targets.toSet())

        // If a locked app is currently in front without UID 2000 suspension, bounce it immediately via overlay.
        val front = currentFrontPackage
        if (!vd.isServerConnected && front != null && front in targets) {
            val dec = evaluatePackage(front)
            if (dec.locked) {
                PilotAccessibilityService.current?.enforceOverlayBlock(front, labelFor(front), reasonLabel(dec))
            }
        }
        finalState
    }

    private fun restoreNormalInternal(source: String, requestId: String?): RestoreResult = synchronized(enforcementLock) {
        if (isParentDevice()) return RestoreResult(0, 0, 0, emptyList(), System.currentTimeMillis())
        val nowMs = System.currentTimeMillis()
        if (requestId != null && hasAppliedRequest(requestId)) {
            val st = synchronized(lock) { lockAllState }
            return RestoreResult(
                restored = st.lastRestoreRestoredCount,
                stillLocked = synchronized(lock) { suspendedPackages.size },
                failed = st.lastRestoreFailedCount,
                failedPackages = st.lastRestoreFailedPackages,
                restoredAtMs = st.lastRestoreAtMs,
            )
        }

        val candidates = enumerateLockableCandidates()
        val installedSet = candidates.toSet()
        val prevLockAllSuspended: List<String>
        synchronized(lock) {
            prevLockAllSuspended = lockAllState.suspendedPackages
            policy = LockAllPackages.restorePolicyFromSnapshot(
                snapshot = lockAllState.snapshot,
                fallbackPolicy = policy,
                installedPackages = installedSet,
            )
            lockAllState = lockAllState.copy(
                active = false,
                mode = LockAllMode.NONE,
                snapshot = null,
                failedCount = 0,
                failedPackages = emptyList(),
                source = source,
                requestId = requestId,
            )
            persistPolicyLocked()
            persistLockAllLocked()
        }

        syncUsageFromSystem(force = true)
        val desiredLocked = computeAllLockedPackages()

        // Update UID 2000 watchdog BEFORE unsuspending so it cannot re-suspend freshly restored packages.
        syncWatchdogWithDesiredLocked(desiredLocked)

        val trackedSnapshot: Set<String>
        val pendingSnapshot: Set<String>
        synchronized(lock) {
            trackedSnapshot = suspendedPackages.toSet()
            pendingSnapshot = pendingUnsuspend.toSet()
        }

        val serverUp = vd.isServerConnected
        val serverTracked = if (serverUp) vd.listTrackedSuspendedPackages() else emptyList()
        val probeCandidates = linkedSetOf<String>().apply {
            addAll(candidates)
            addAll(trackedSnapshot)
            addAll(pendingSnapshot)
            addAll(prevLockAllSuspended)
            addAll(serverTracked)
            addAll(LockAllPackages.APP_STORE_PACKAGES)
        }
        val osSuspended = if (serverUp) vd.filterSuspendedPackages(probeCandidates) else emptySet()

        val toUnsuspend = LockAllRestore.selectRestoreUnsuspendTargets(
            trackedSuspended = trackedSnapshot,
            pendingUnsuspend = pendingSnapshot,
            lockAllSuspended = prevLockAllSuspended,
            serverTrackedSuspended = serverTracked,
            osSuspendedCandidates = osSuspended,
            desiredLocked = desiredLocked,
        )
        val toSuspend = desiredLocked.filter { pkg ->
            if (serverUp) pkg !in osSuspended else pkg !in trackedSnapshot
        }

        val failedList: List<String>
        val restoredCount: Int
        if (serverUp) {
            val unsFailed = unsuspendVerified(toUnsuspend)
            val susFailed = if (toSuspend.isNotEmpty()) vd.suspendPackagesBatch(toSuspend) else emptySet()
            failedList = unsFailed.toList().sorted()
            restoredCount = (toUnsuspend.size - unsFailed.size).coerceAtLeast(0)
            synchronized(lock) {
                for (pkg in toUnsuspend) {
                    if (pkg in unsFailed) {
                        suspendedPackages += pkg
                        pendingUnsuspend += pkg
                    } else {
                        suspendedPackages.remove(pkg)
                        pendingUnsuspend.remove(pkg)
                        overlayBlockedPackages.remove(pkg)
                    }
                }
                for (pkg in toSuspend) {
                    if (pkg in susFailed) {
                        overlayBlockedPackages += pkg
                    } else {
                        suspendedPackages += pkg
                        pendingUnsuspend.remove(pkg)
                        overlayBlockedPackages.remove(pkg)
                    }
                }
                // Keep confirmed OS-suspended store packages reflected in tracked state.
                for (store in LockAllPackages.APP_STORE_PACKAGES) {
                    if (store in osSuspended || store in serverTracked) {
                        suspendedPackages += store
                    }
                }
                overlayBlockedPackages.retainAll(desiredLocked)
                persistSuspensionStateLocked()
            }
        } else {
            failedList = toUnsuspend.sorted()
            restoredCount = 0
            synchronized(lock) {
                suspendedPackages += toUnsuspend
                pendingUnsuspend += toUnsuspend
                overlayBlockedPackages.clear()
                overlayBlockedPackages += (desiredLocked - suspendedPackages)
                persistSuspensionStateLocked()
            }
        }

        synchronized(lock) {
            lockAllState = lockAllState.copy(
                lastRestoreAtMs = nowMs,
                lastRestoreRestoredCount = restoredCount,
                lastRestoreFailedCount = failedList.size,
                lastRestoreFailedPackages = failedList.take(30),
                suspendedPackages = failedList,
            )
            // Only mark requestId applied on verified success so failed restores remain retryable.
            if (failedList.isEmpty()) {
                requestId?.let(::recordAppliedRequestLocked)
            }
            persistLockAllLocked()
        }
        if (failedList.isNotEmpty()) {
            val sample = failedList.take(5).joinToString(", ")
            recordAlert(
                "restore_unsuspend_failed",
                "Failed to unsuspend ${failedList.size} package(s) on restore: $sample",
            )
        }
        syncWatchdogWithDesiredLocked(desiredLocked)
        RestoreResult(
            restored = restoredCount,
            stillLocked = desiredLocked.size,
            failed = failedList.size,
            failedPackages = failedList.take(30),
            restoredAtMs = nowMs,
        )
    }

    private fun setEnabledInternal(enabled: Boolean): SetEnabledResult = synchronized(enforcementLock) {
        if (enabled) {
            synchronized(lock) {
                if (pendingCleanRemoval || pendingCleanRemovalPackages.isNotEmpty()) {
                    pendingCleanRemoval = false
                    pendingCleanRemovalPackages.clear()
                    persistCleanRemovalStateLocked()
                    _cleanRemovalState.value = CleanRemovalState()
                }
                policy = policy.copy(enabled = true)
                mirrorPolicyIntoSnapshotLocked()
                persistPolicyLocked()
            }
            reconcileNowLocked()
            val keptStores = synchronized(lock) {
                suspendedPackages.filter { it in LockAllPackages.APP_STORE_PACKAGES }.sorted()
            }
            return SetEnabledResult(restored = 0, failedPackages = emptyList(), keptSuspendedStores = keptStores)
        }

        val prevLockAllSuspended: List<String>
        synchronized(lock) {
            prevLockAllSuspended = lockAllState.suspendedPackages
            policy = policy.copy(enabled = false)
            lockAllState = lockAllState.copy(
                active = false,
                mode = LockAllMode.NONE,
                snapshot = null,
                failedCount = 0,
                failedPackages = emptyList(),
            )
            persistPolicyLocked()
            persistLockAllLocked()
        }

        // Disable UID 2000 watchdog BEFORE unsuspending so nothing is re-suspended.
        syncWatchdogWithDesiredLocked(emptySet())

        val candidates = enumerateLockableCandidates()
        val trackedSnapshot: Set<String>
        val pendingSnapshot: Set<String>
        synchronized(lock) {
            trackedSnapshot = suspendedPackages.toSet()
            pendingSnapshot = pendingUnsuspend.toSet()
        }

        val serverUp = vd.isServerConnected
        val serverTracked = if (serverUp) vd.listTrackedSuspendedPackages() else emptyList()
        val probeCandidates = linkedSetOf<String>().apply {
            addAll(candidates)
            addAll(trackedSnapshot)
            addAll(pendingSnapshot)
            addAll(prevLockAllSuspended)
            addAll(serverTracked)
            addAll(LockAllPackages.APP_STORE_PACKAGES)
        }
        val osSuspended = if (serverUp) vd.filterSuspendedPackages(probeCandidates) else emptySet()

        val toUnsuspend = LockAllRestore.selectEnforcementOffUnsuspendTargets(
            trackedSuspended = trackedSnapshot,
            pendingUnsuspend = pendingSnapshot,
            lockAllSuspended = prevLockAllSuspended,
            serverTrackedSuspended = serverTracked,
            osSuspendedCandidates = osSuspended,
        )
        val keptStores = ((trackedSnapshot + prevLockAllSuspended + serverTracked + osSuspended) intersect LockAllPackages.APP_STORE_PACKAGES)
            .sorted()

        val failedList: List<String>
        val restoredCount: Int
        if (toUnsuspend.isEmpty()) {
            failedList = emptyList()
            restoredCount = 0
            synchronized(lock) {
                suspendedPackages.retainAll(LockAllPackages.APP_STORE_PACKAGES)
                suspendedPackages += keptStores
                pendingUnsuspend.clear()
                overlayBlockedPackages.clear()
                lockAllState = lockAllState.copy(suspendedPackages = emptyList())
                persistSuspensionStateLocked()
                persistLockAllLocked()
            }
        } else if (serverUp) {
            val unsFailed = unsuspendVerified(toUnsuspend)
            failedList = unsFailed.toList().sorted()
            restoredCount = (toUnsuspend.size - unsFailed.size).coerceAtLeast(0)
            synchronized(lock) {
                for (pkg in toUnsuspend) {
                    if (pkg in unsFailed) {
                        suspendedPackages += pkg
                        pendingUnsuspend += pkg
                    } else {
                        suspendedPackages.remove(pkg)
                        pendingUnsuspend.remove(pkg)
                        overlayBlockedPackages.remove(pkg)
                    }
                }
                suspendedPackages += keptStores
                overlayBlockedPackages.clear()
                lockAllState = lockAllState.copy(suspendedPackages = failedList)
                persistSuspensionStateLocked()
                persistLockAllLocked()
            }
        } else {
            failedList = toUnsuspend.sorted()
            restoredCount = 0
            synchronized(lock) {
                suspendedPackages += toUnsuspend
                suspendedPackages += keptStores
                pendingUnsuspend += toUnsuspend
                overlayBlockedPackages.clear()
                lockAllState = lockAllState.copy(suspendedPackages = failedList)
                persistSuspensionStateLocked()
                persistLockAllLocked()
            }
        }

        if (failedList.isNotEmpty()) {
            val sample = failedList.take(5).joinToString(", ")
            recordAlert(
                "enforcement_off_unsuspend_failed",
                "Failed to unsuspend ${failedList.size} package(s) when turning enforcement off: $sample",
            )
        }
        syncWatchdogWithDesiredLocked(emptySet())
        SetEnabledResult(
            restored = restoredCount,
            failedPackages = failedList.take(30),
            keptSuspendedStores = keptStores,
        )
    }

    /**
     * Unsuspends [packages] via the UID 2000 backend and verifies per-package OS state (`isPackageSuspended`).
     * Any package that still reports suspended (or could not be verified because the server dropped) is returned as failed.
     */
    private fun unsuspendVerified(packages: List<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        if (!vd.isServerConnected) return packages.toSet()
        val failed = linkedSetOf<String>()
        failed += vd.unsuspendPackagesBatch(packages)
        val claimedOk = packages.filter { it !in failed }
        if (claimedOk.isEmpty()) return failed
        if (!vd.isServerConnected) {
            failed += claimedOk
            return failed
        }
        val stillSuspended = vd.filterSuspendedPackages(claimedOk)
        if (!vd.isServerConnected) {
            failed += claimedOk
            return failed
        }
        for (pkg in stillSuspended) {
            if (!vd.isServerConnected) {
                failed += pkg
                continue
            }
            vd.setPackageSuspended(pkg, false)
            if (!vd.isServerConnected || vd.isPackageSuspended(pkg)) {
                failed += pkg
            }
        }
        return failed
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
        val (batteryPct, charging) = readBatteryInfo()
        val batteryOptIgnored = isIgnoringBatteryOptimizations()
        val wifiLockHeld = MuseLinkService.instance?.isWifiLockHeld == true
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
        val today = todayStr()
        return synchronized(lock) {
            val activeExtra = extraTime.forDate(today)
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
                "last_seen_ms" to JsonPrimitive(System.currentTimeMillis()),
                "battery_opt_ignored" to JsonPrimitive(batteryOptIgnored),
                "wifi_lock_held" to JsonPrimitive(wifiLockHeld),
                "current_app" to (currentFrontPackage?.let(::JsonPrimitive) ?: JsonNull),
                "adb_start_command" to JsonPrimitive(vd.adbStartCommand),
                "lock_all" to LockAllJson.encodeLockAllState(lockAllState, includeSnapshot = false),
                "schedule" to LockAllJson.encodeSchedule(lockSchedule),
                "extra_time" to LockAllJson.encodeExtraTime(activeExtra),
                "groups" to buildJsonObject {
                    put("games", buildJsonObject {
                        put("limit_min", policy.gamesLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
                        put("bonus_min", JsonPrimitive(activeExtra.groupBonusMinutes(AppGroup.GAMES)))
                        put("used_sec", JsonPrimitive(gamesUsed))
                    })
                    put("social", buildJsonObject {
                        put("limit_min", policy.socialLimitMinutes?.let(::JsonPrimitive) ?: JsonNull)
                        put("bonus_min", JsonPrimitive(activeExtra.groupBonusMinutes(AppGroup.SOCIAL)))
                        put("used_sec", JsonPrimitive(socialUsed))
                    })
                },
                "suspended_packages" to JsonArray(suspendedPackages.map(::JsonPrimitive)),
                "overlay_blocked_packages" to JsonArray(overlayBlockedPackages.map(::JsonPrimitive)),
                "pending_unsuspend" to JsonArray(pendingUnsuspend.map(::JsonPrimitive)),
                "clean_removal_pending" to JsonPrimitive(pendingCleanRemoval),
                "pending_clean_removal_packages" to JsonArray(pendingCleanRemovalPackages.map(::JsonPrimitive)),
                "alerts" to AppLockJson.encodeAlerts(alerts.toList()),
            )
            batteryPct?.let { map["battery_pct"] = JsonPrimitive(it) }
            charging?.let { map["charging"] = JsonPrimitive(it) }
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
        val camGallery = cameraGalleryAllowlist()
        val today = todayStr()
        val rows = synchronized(lock) {
            val activeExtra = extraTime.forDate(today)
            installed.mapNotNull { meta ->
                if (meta.packageName in protected) return@mapNotNull null
                val effGroup = AppLockEvaluator.effectiveGroup(meta.packageName, meta.detectedGroup, policy)
                val rule = policy.rules[meta.packageName]
                if (onlyGamesSocial && effGroup == AppGroup.UNGROUPED && rule == null) return@mapNotNull null
                val dec = AppLockEvaluator.evaluate(
                    packageName = meta.packageName,
                    detectedGroup = meta.detectedGroup,
                    policy = policy,
                    usageByPackage = usageByPackage,
                    detectedGroups = detected,
                    nowMs = nowMs,
                    protectedPackages = protected,
                    lockAll = lockAllState,
                    cameraGalleryAllowlist = camGallery,
                    extraTime = activeExtra,
                )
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
     * (minus any parent `reset_usage` baseline for today, and guarded by a same-day monotonic floor).
     */
    private fun syncUsageFromSystem(force: Boolean): Boolean {
        if (isParentDevice()) return false
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && usageStatsActive && nowElapsed - lastUsageStatsSyncMs < USAGE_STATS_SYNC_INTERVAL_MS) {
            return true
        }
        val pm = app.getSystemService(PowerManager::class.java)
        val km = app.getSystemService(KeyguardManager::class.java)
        val screenActive = pm?.isInteractive == true && km?.isKeyguardLocked != true
        val snap = UsageStatsReader.readTodayForegroundSeconds(
            context = app,
            nowMs = System.currentTimeMillis(),
            screenInteractive = screenActive,
            lastScreenOffMs = lastScreenOffMs,
            lastScreenOnMs = lastScreenOnMs,
        )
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
                usageFloorByPackage.clear()
                extraTime = extraTime.forDate(today)
                persistExtraTimeLocked()
            }
            val reconciled = UsageEventsFold.applyBaselineAndFloor(
                systemSeconds = snap.secondsByPackage,
                baselineByPackage = usageBaselineByPackage,
                monotonicFloorByPackage = usageFloorByPackage,
                ignoredPackages = protected + app.packageName,
            )
            usageByPackage.clear()
            usageByPackage.putAll(reconciled)
            for ((pkg, sec) in reconciled) {
                if (sec > (usageFloorByPackage[pkg] ?: 0)) {
                    usageFloorByPackage[pkg] = sec
                }
            }
            persistUsageLocked()
        }
        return true
    }

    internal fun reconcileNow() = synchronized(enforcementLock) {
        reconcileNowLocked()
    }

    private fun reconcileNowLocked() {
        if (isParentDevice()) {
            synchronized(lock) {
                overlayBlockedPackages.clear()
                if (usageByPackage.isNotEmpty() || usageBaselineByPackage.isNotEmpty() || usageFloorByPackage.isNotEmpty()) {
                    usageByPackage.clear()
                    usageBaselineByPackage.clear()
                    usageFloorByPackage.clear()
                    persistUsageLocked()
                }
            }
            val needsClean = hasPendingCleanRemoval() ||
                synchronized(lock) {
                    suspendedPackages.isNotEmpty() ||
                        pendingUnsuspend.isNotEmpty() ||
                        pendingCleanRemovalPackages.isNotEmpty() ||
                        lockAllState.suspendedPackages.isNotEmpty()
                }
            if (needsClean || vd.isServerConnected) {
                executeFullCleanUnsuspendLocked(
                    removeDeviceAdminOnSuccess = false,
                    reason = "parent_mode",
                    onlyIfAnythingToClean = !needsClean,
                )
            }
            return
        }

        if (hasPendingCleanRemoval()) {
            executeFullCleanUnsuspendLocked(
                removeDeviceAdminOnSuccess = false,
                reason = "pending_clean_removal_recovery",
            )
            return
        }

        checkMidnightRollover()
        if (synchronized(lock) { lockSchedule.enabled }) {
            checkScheduleCatchUpNow()
        }
        syncUsageFromSystem(force = true)
        val desiredLocked = computeAllLockedPackages()
        val enforcementOff = synchronized(lock) { !policy.enabled && !lockAllState.isLocked }
        val serverUp = vd.isServerConnected

        // Always update watchdog BEFORE unsuspending so it cannot re-suspend packages being released.
        syncWatchdogWithDesiredLocked(desiredLocked)

        val candidates = enumerateLockableCandidates()
        val trackedSnapshot: Set<String>
        val pendingSnapshot: Set<String>
        val lockAllSnapshot: List<String>
        synchronized(lock) {
            trackedSnapshot = suspendedPackages.toSet()
            pendingSnapshot = pendingUnsuspend.toSet()
            lockAllSnapshot = lockAllState.suspendedPackages
        }

        val serverTracked = if (serverUp) vd.listTrackedSuspendedPackages() else emptyList()
        val probeCandidates = linkedSetOf<String>().apply {
            addAll(candidates)
            addAll(trackedSnapshot)
            addAll(pendingSnapshot)
            addAll(lockAllSnapshot)
            addAll(serverTracked)
            addAll(LockAllPackages.APP_STORE_PACKAGES)
        }
        val osSuspended = if (serverUp) vd.filterSuspendedPackages(probeCandidates) else emptySet()

        val toSuspend = desiredLocked.filter { pkg ->
            if (serverUp) pkg !in osSuspended else pkg !in trackedSnapshot
        }
        val toUnsuspend = if (enforcementOff) {
            LockAllRestore.selectEnforcementOffUnsuspendTargets(
                trackedSuspended = trackedSnapshot,
                pendingUnsuspend = pendingSnapshot,
                lockAllSuspended = lockAllSnapshot,
                serverTrackedSuspended = serverTracked,
                osSuspendedCandidates = osSuspended,
            )
        } else {
            ((trackedSnapshot + pendingSnapshot + lockAllSnapshot + serverTracked + osSuspended) - desiredLocked)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
        }

        if (serverUp) {
            if (toSuspend.isNotEmpty()) {
                suspendBatchAndTrackLocked(toSuspend)
            }
            if (toUnsuspend.isNotEmpty()) {
                val failed = unsuspendVerified(toUnsuspend)
                synchronized(lock) {
                    for (pkg in toUnsuspend) {
                        if (pkg in failed) {
                            suspendedPackages += pkg
                            pendingUnsuspend += pkg
                        } else {
                            suspendedPackages.remove(pkg)
                            pendingUnsuspend.remove(pkg)
                            overlayBlockedPackages.remove(pkg)
                        }
                    }
                    if (enforcementOff) {
                        for (store in LockAllPackages.APP_STORE_PACKAGES) {
                            if (store in trackedSnapshot || store in serverTracked || store in osSuspended) {
                                suspendedPackages += store
                            }
                        }
                    }
                    if (pendingUnsuspend.isEmpty() && !lockAllState.isLocked && lockAllState.lastRestoreFailedCount > 0) {
                        lockAllState = lockAllState.copy(
                            lastRestoreFailedCount = 0,
                            lastRestoreFailedPackages = emptyList(),
                            suspendedPackages = emptyList(),
                        )
                        persistLockAllLocked()
                    }
                    persistSuspensionStateLocked()
                }
            }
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
        syncWatchdogWithDesiredLocked(desiredLocked)
    }

    private fun suspendBatchAndTrack(packages: Collection<String>) = synchronized(enforcementLock) {
        suspendBatchAndTrackLocked(packages)
    }

    private fun suspendBatchAndTrackLocked(packages: Collection<String>) {
        val safe = packages.filterNot(::isProtected).distinct()
        if (safe.isEmpty()) return
        val failed = vd.suspendPackagesBatch(safe)
        synchronized(lock) {
            for (pkg in safe) {
                if (pkg in failed) {
                    overlayBlockedPackages += pkg
                } else {
                    suspendedPackages += pkg
                    pendingUnsuspend.remove(pkg)
                    overlayBlockedPackages.remove(pkg)
                }
            }
            persistSuspensionStateLocked()
        }
    }

    private fun enforceLockOnPackage(pkg: String) {
        synchronized(enforcementLock) {
            if (isParentDevice() || isProtected(pkg)) return
            // Re-check live policy under enforcementLock so a queued worker call never re-suspends after restore/set_enabled(false).
            if (!evaluatePackage(pkg).locked) return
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
    }

    private fun syncWatchdogAsync() = worker.execute { syncWatchdogLockedOrAsync() }

    private fun syncWatchdogLockedOrAsync() = synchronized(enforcementLock) {
        val active = isEnabled() && !isOwnerUnlocked()
        val locked = if (active) computeAllLockedPackages() else emptySet()
        syncWatchdogWithDesiredLocked(locked)
    }

    private fun syncWatchdogWithDesiredLocked(desiredLocked: Set<String>) {
        if (!vd.isServerConnected) return
        val active = isEnabled() && !isOwnerUnlocked()
        val locked = if (active) desiredLocked.toList() else emptyList()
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
            usageFloorByPackage.clear()
            extraTime = extraTime.forDate(today)
            persistUsageLocked()
            persistExtraTimeLocked()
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
        val camGallery = cameraGalleryAllowlist()
        val today = todayStr()
        return synchronized(lock) {
            AppLockEvaluator.evaluate(
                packageName = pkg,
                detectedGroup = det,
                policy = policy,
                usageByPackage = usageByPackage,
                detectedGroups = detected,
                nowMs = System.currentTimeMillis(),
                protectedPackages = protectedPackages(),
                lockAll = lockAllState,
                cameraGalleryAllowlist = camGallery,
                extraTime = extraTime.forDate(today),
            )
        }
    }

    private fun computeAllLockedPackages(): Set<String> {
        if (isParentDevice()) return emptySet()
        val installed = scanInstalledApps(force = false)
        val nowMs = System.currentTimeMillis()
        val protected = protectedPackages()
        val camGallery = cameraGalleryAllowlist()
        val today = todayStr()
        val extraCandidates = if (synchronized(lock) { lockAllState.isLocked }) enumerateLockableCandidates() else emptyList()
        return synchronized(lock) {
            AppLockEvaluator.lockedPackages(
                installed = installed,
                policy = policy,
                usageByPackage = usageByPackage,
                nowMs = nowMs,
                protectedPackages = protected,
                lockAll = lockAllState,
                cameraGalleryAllowlist = camGallery,
                extraTime = extraTime.forDate(today),
                extraCandidatePackages = extraCandidates,
            )
        }
    }

    private fun enumerateLockableCandidates(): List<String> {
        val deduped = linkedSetOf<String>()
        scanInstalledApps(force = true).forEach { deduped += it.packageName }
        synchronized(lock) { deduped += policy.rules.keys }
        if (vd.isServerConnected) {
            vd.listThirdPartyPackages().forEach { deduped += it }
        }
        return deduped.toList()
    }

    private fun cameraGalleryAllowlist(): Set<String> {
        cameraGalleryOverride?.let { return it() }
        val now = System.currentTimeMillis()
        if (cachedCameraGallery.isNotEmpty() && now - cachedCameraGalleryAtMs < 60_000L) {
            return cachedCameraGallery
        }
        val pm = app.packageManager
        val result = linkedSetOf<String>()
        result += LockAllPackages.CAMERA_GALLERY_PACKAGES
        val intents = listOf(
            Intent(MediaStore.ACTION_IMAGE_CAPTURE),
            Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY),
            Intent(Intent.ACTION_VIEW).setType("image/*"),
        )
        for (intent in intents) {
            val matches = runCatching { pm.queryIntentActivities(intent, 0) }.getOrNull().orEmpty()
            for (ri in matches) {
                val pkg = ri.activityInfo?.packageName?.takeIf { it.isNotBlank() } ?: continue
                val flags = ri.activityInfo?.applicationInfo?.flags ?: 0
                val isSystem = (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                if (LockAllPackages.isSafeCameraGalleryCandidate(pkg, isSystem)) {
                    result += pkg
                }
            }
        }
        cachedCameraGallery = result
        cachedCameraGalleryAtMs = now
        return result
    }

    private fun activeImePackages(): Set<String> {
        imePackagesOverride?.let { return it() }
        return runCatching {
            val imm = app.getSystemService(InputMethodManager::class.java) ?: return emptySet()
            imm.enabledInputMethodList.mapNotNull { it.packageName?.takeIf(String::isNotBlank) }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun readBatteryInfo(): Pair<Int?, Boolean?> = runCatching {
        val intent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null to null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else null
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        pct to charging
    }.getOrDefault(null to null)

    fun isIgnoringBatteryOptimizations(): Boolean = runCatching {
        val pm = app.getSystemService(PowerManager::class.java) ?: return false
        pm.isIgnoringBatteryOptimizations(app.packageName)
    }.getOrDefault(false)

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
        installedAppsOverride?.let { return it() }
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
            mirrorPolicyIntoSnapshotLocked()
            persistPolicyLocked()
        }
    }

    /** If parent explicitly edits a normal rule/cap while Lock-All is active, mirror it into the saved snapshot. */
    private fun mirrorPolicyIntoSnapshotLocked() {
        val snap = lockAllState.snapshot ?: return
        lockAllState = lockAllState.copy(
            snapshot = snap.copy(
                enabled = policy.enabled,
                gamesLimitMinutes = policy.gamesLimitMinutes,
                socialLimitMinutes = policy.socialLimitMinutes,
                rules = policy.rules.toMap(),
            ),
        )
        persistLockAllLocked()
    }

    private fun hasAppliedRequest(reqId: String): Boolean = synchronized(lock) { reqId in appliedRequestIds }

    private fun recordAppliedRequestLocked(reqId: String) {
        if (reqId in appliedRequestIds) return
        if (appliedRequestIds.size >= MAX_APPLIED_REQS) appliedRequestIds.removeFirst()
        appliedRequestIds.addLast(reqId)
        prefs.saveAppliedRequestIds(appliedRequestIds.toList())
    }

    private fun protectedPackages(): Set<String> =
        AppLockClassifier.PROTECTED_PACKAGES + (homePackagesOverride?.invoke() ?: launcher.homePackages()) + activeImePackages() + app.packageName

    private fun isProtected(pkg: String): Boolean = pkg in protectedPackages()

    private fun persistPolicyLocked() {
        prefs.saveAppLockPolicyJson(AppLockJson.encodePolicy(policy).toString())
    }

    private fun persistLockAllLocked() {
        prefs.saveLockAllStateJson(LockAllJson.encodeLockAllState(lockAllState, includeSnapshot = true).toString())
    }

    private fun persistScheduleLocked() {
        prefs.saveLockScheduleJson(LockAllJson.encodeSchedule(lockSchedule).toString())
    }

    private fun persistExtraTimeLocked() {
        prefs.saveExtraTimeJson(LockAllJson.encodeExtraTime(extraTime).toString())
    }

    private fun persistUsageLocked() {
        val json = JsonObject(usageByPackage.mapValues { JsonPrimitive(it.value) }).toString()
        prefs.saveAppLockUsage(usageDate, json)
        val baseJson = JsonObject(usageBaselineByPackage.mapValues { JsonPrimitive(it.value) }).toString()
        prefs.saveAppLockUsageBaselineJson(baseJson)
        val floorJson = JsonObject(usageFloorByPackage.mapValues { JsonPrimitive(it.value) }).toString()
        prefs.saveUsageFloorJson(floorJson)
    }

    private fun persistSuspensionStateLocked() {
        prefs.saveSuspendedPackages(suspendedPackages.toSet())
        prefs.savePendingUnsuspend(pendingUnsuspend.toSet())
    }

    private fun persistCleanRemovalStateLocked() {
        prefs.savePendingCleanRemoval(pendingCleanRemoval)
        prefs.savePendingCleanRemovalPackages(pendingCleanRemovalPackages.toSet())
    }

    private fun persistAllLocked() {
        persistPolicyLocked()
        persistLockAllLocked()
        persistScheduleLocked()
        persistExtraTimeLocked()
        persistUsageLocked()
        persistSuspensionStateLocked()
        persistCleanRemovalStateLocked()
    }

    private fun nowMs(): Long = nowMsProvider()

    private fun zoneId(): ZoneId = zoneIdProvider()

    private fun todayStr(): String = Instant.ofEpochMilli(nowMs()).atZone(zoneId()).toLocalDate().toString()

    companion object {
        private const val OWNER_MAINTENANCE_MS = 120_000L
        private const val MAX_ALERTS = 30
        private const val MAX_PENDING_PUSH = 20
        private const val MAX_APPLIED_REQS = 50
        private const val ALERT_PUSH_COOLDOWN_MS = 30_000L
        private const val A11Y_REBIND_COOLDOWN_MS = 30_000L
        private const val USAGE_STATS_SYNC_INTERVAL_MS = 10_000L
        private const val SCHEDULE_CHECK_INTERVAL_MS = 30_000L
        private const val EARLY_ALARM_GRACE_MS = 60_000L
        private const val CLOCK_TAMPER_THRESHOLD_MS = 120_000L
        private const val ONLINE_BEACON_MIN_MS = ChildPresencePolicy.HEARTBEAT_MIN_COOLDOWN_MS
        private const val ONLINE_BEACON_PERIODIC_MS = ChildPresencePolicy.HEARTBEAT_AWAKE_INTERVAL_MS
        private const val TIME_REQUEST_COOLDOWN_MS = 60_000L
        private val CHILD_ALERT_CHAT_UUID: UUID = UUID.fromString("4d757365-4368-496c-8441-6c6572740001")
    }
}
