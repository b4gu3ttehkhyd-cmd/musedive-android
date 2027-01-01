// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import gg.neighbor.musedive.BuildConfig
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

/**
 * Manages the Shizuku permission state, user-service binding, and hidden virtual display lifecycle.
 * When inactive or unavailable, callers automatically fall back to the real display.
 */
class VirtualDisplayController(context: Context) {
    enum class ShizukuState { NOT_INSTALLED, NOT_RUNNING, NEEDS_PERMISSION, READY }
    enum class DisplayState { OFF, STARTING, ACTIVE, ACTIVE_COMPAT, ERROR }

    private val app = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()

    private val _shizuku = MutableStateFlow(ShizukuState.NOT_RUNNING)
    val shizuku: StateFlow<ShizukuState> = _shizuku.asStateFlow()

    private val _displayState = MutableStateFlow(DisplayState.OFF)
    val displayState: StateFlow<DisplayState> = _displayState.asStateFlow()

    private val _activeDisplayId = MutableStateFlow<Int?>(null)
    /** Live virtual display ID when background display mode is active, or null for real-screen mode. */
    val activeDisplayId: StateFlow<Int?> = _activeDisplayId.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _embeddedRunning = MutableStateFlow(false)
    /** True when connected directly to MuseDive's own embedded UID 2000 server (no separate Shizuku app). */
    val embeddedRunning: StateFlow<Boolean> = _embeddedRunning.asStateFlow()

    @Volatile private var remote: IVirtualDisplayService? = null
    @Volatile private var boundExternal = false
    @Volatile private var usingEmbedded = false
    @Volatile private var wantDisplay = false
    @Volatile private var wantShell = false
    @Volatile private var pendingPermissionRequest = false
    @Volatile var onServerConnected: (() -> Unit)? = null
    @Volatile var onServerLost: ((String) -> Unit)? = null

    val widthPx: Int = DEFAULT_WIDTH_PX
    val heightPx: Int = DEFAULT_HEIGHT_PX
    val densityDpi: Int = DEFAULT_DENSITY_DPI
    val density: Float = DEFAULT_DENSITY_DPI / 160f

    val isActive: Boolean get() = _activeDisplayId.value != null && remote != null
    val isServerConnected: Boolean
        get() = (remote?.let(::isBinderAlive) == true) || EmbeddedServerProvider.isAlive()
    val isEmbeddedServer: Boolean
        get() = (usingEmbedded && remote?.let(::isBinderAlive) == true) || EmbeddedServerProvider.isAlive()
    val isExternalShizukuInstalled: Boolean
        get() = runCatching { app.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) != null }.getOrDefault(false)

    val adbStartCommand: String by lazy { EmbeddedShizukuServer.ensureStartScript(app) }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(app.packageName, VirtualDisplayShellService::class.java.name))
            .tag("vdisplay")
            .daemon(false)
            .processNameSuffix("vdisplay")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val embeddedListener = object : EmbeddedServerProvider.Listener {
        override fun onEmbeddedBinderReceived(service: IVirtualDisplayService) {
            remote = service
            usingEmbedded = true
            _embeddedRunning.value = true
            _shizuku.value = ShizukuState.READY
            _error.value = null
            worker.execute {
                onServerConnected?.invoke()
                if (wantDisplay) ensureDisplayOn(service)
            }
        }

        override fun onEmbeddedBinderDead() {
            if (!usingEmbedded) return
            usingEmbedded = false
            _embeddedRunning.value = false
            remote = null
            _activeDisplayId.value = null
            _displayState.value = if (wantDisplay) DisplayState.ERROR else DisplayState.OFF
            _error.value = "embedded_server_died"
            refreshShizukuStatus()
            onServerLost?.invoke("embedded_server_died")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (usingEmbedded && EmbeddedServerProvider.isAlive()) return
            val stub = IVirtualDisplayService.Stub.asInterface(service)
            remote = stub
            boundExternal = true
            worker.execute {
                onServerConnected?.invoke()
                if (!wantDisplay) {
                    runCatching { stub.releaseDisplay() }
                    return@execute
                }
                ensureDisplayOn(stub)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (usingEmbedded) return
            remote = null
            boundExternal = false
            _activeDisplayId.value = null
            if (wantDisplay) {
                _displayState.value = DisplayState.ERROR
                _error.value = "shizuku_disconnected"
            } else {
                _displayState.value = DisplayState.OFF
            }
            refreshShizukuStatus()
            onServerLost?.invoke("shizuku_disconnected")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        val state = refreshShizukuStatus()
        if (pendingPermissionRequest && state == ShizukuState.NEEDS_PERMISSION) {
            pendingPermissionRequest = false
            requestPermission()
        } else if (state == ShizukuState.READY) {
            if (wantDisplay && !isActive) start()
            else if (wantShell && !isServerConnected) ensureShellService()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        if (usingEmbedded) return@OnBinderDeadListener
        remote = null
        boundExternal = false
        _activeDisplayId.value = null
        _displayState.value = if (wantDisplay) DisplayState.ERROR else DisplayState.OFF
        refreshShizukuStatus()
        onServerLost?.invoke("shizuku_binder_dead")
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != REQUEST_CODE_SHIZUKU) return@OnRequestPermissionResultListener
        pendingPermissionRequest = false
        refreshShizukuStatus()
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            if (wantDisplay) start() else if (wantShell) ensureShellService()
        }
    }

    init {
        runCatching { EmbeddedShizukuServer.ensureStartScript(app) }
        EmbeddedServerProvider.addListener(embeddedListener)
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshShizukuStatus()
    }

    private fun ensureDisplayOn(stub: IVirtualDisplayService) {
        val id = runCatching { stub.ensureDisplay(widthPx, heightPx, densityDpi) }.getOrElse { -1 }
        if (id > 0 && wantDisplay) {
            val trusted = runCatching { stub.isTrustedDisplay() }.getOrDefault(true)
            _activeDisplayId.value = id
            _displayState.value = if (trusted) DisplayState.ACTIVE else DisplayState.ACTIVE_COMPAT
            _error.value = null
        } else {
            val reason = runCatching { stub.lastError() }.getOrNull().orEmpty().ifBlank { "virtual_display_failed" }
            _activeDisplayId.value = null
            _displayState.value = DisplayState.ERROR
            _error.value = reason
        }
    }

    fun refreshShizukuStatus(): ShizukuState {
        val state = computeShizukuState()
        _shizuku.value = state
        return state
    }

    fun requestPermission(): Boolean {
        val state = refreshShizukuStatus()
        if (state == ShizukuState.READY) {
            pendingPermissionRequest = false
            return true
        }
        if (state == ShizukuState.NOT_RUNNING) {
            pendingPermissionRequest = true
            return false
        }
        if (state != ShizukuState.NEEDS_PERMISSION) {
            pendingPermissionRequest = false
            return false
        }
        pendingPermissionRequest = false
        val permanentlyDenied = runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)
        if (permanentlyDenied) return false
        return runCatching {
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            true
        }.getOrDefault(false)
    }

    /** Ensures the UID 2000 shell service is connected for app locking/watchdog even when virtual display is OFF. */
    fun ensureShellService() {
        wantShell = true
        EmbeddedServerProvider.service()?.let { emb ->
            remote = emb
            usingEmbedded = true
            _embeddedRunning.value = true
            _shizuku.value = ShizukuState.READY
            return
        }
        val state = refreshShizukuStatus()
        if (state != ShizukuState.READY || remote != null) return
        runCatching { Shizuku.bindUserService(userServiceArgs, connection) }
    }

    fun start() {
        wantDisplay = true
        wantShell = true
        EmbeddedServerProvider.service()?.let { emb ->
            remote = emb
            usingEmbedded = true
            _embeddedRunning.value = true
            _shizuku.value = ShizukuState.READY
        }
        val state = refreshShizukuStatus()
        if (state != ShizukuState.READY) {
            _activeDisplayId.value = null
            _displayState.value = DisplayState.OFF
            return
        }
        val existing = remote
        if (existing != null) {
            if (_activeDisplayId.value != null) {
                if (_displayState.value != DisplayState.ACTIVE_COMPAT) {
                    _displayState.value = DisplayState.ACTIVE
                }
                return
            }
            _displayState.value = DisplayState.STARTING
            worker.execute { ensureDisplayOn(existing) }
            return
        }
        _displayState.value = DisplayState.STARTING
        _error.value = null
        runCatching {
            Shizuku.bindUserService(userServiceArgs, connection)
        }.onFailure { err ->
            _displayState.value = DisplayState.ERROR
            _error.value = err.message ?: err.javaClass.simpleName
        }
    }

    fun stop() {
        wantDisplay = false
        pendingPermissionRequest = false
        _activeDisplayId.value = null
        _displayState.value = DisplayState.OFF
        _error.value = null
        val current = remote
        if (usingEmbedded || wantShell) {
            // Keep the embedded / shell service connected for app-lock suspension and watchdog!
            worker.execute { runCatching { current?.releaseDisplay() } }
            return
        }
        remote = null
        val wasBound = boundExternal
        boundExternal = false
        worker.execute {
            runCatching { current?.releaseDisplay() }
            if (wasBound) {
                runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            }
        }
    }

    fun launchApp(packageName: String, componentName: String?): Boolean = callDisplayRemote(false) {
        it.launchApp(packageName, componentName)
    }

    fun tap(x: Float, y: Float, holdMs: Long, secondTapGapMs: Long): Boolean = callDisplayRemote(false) {
        it.tap(x, y, holdMs, secondTapGapMs)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean = callDisplayRemote(false) {
        it.swipe(x1, y1, x2, y2, durationMs)
    }

    fun keyEvent(keyCode: Int): Boolean = callDisplayRemote(false) {
        it.keyEvent(keyCode)
    }

    fun inputText(text: String): Boolean = callDisplayRemote(false) {
        it.inputText(text)
    }

    fun captureJpeg(maxSide: Int, quality: Double): ByteArray? = callDisplayRemote(null) {
        it.captureJpeg(maxSide, (quality * 100).toInt().coerceIn(10, 95))
    }

    fun setPackageSuspended(packageName: String, suspended: Boolean): Boolean = callShellRemote(false) {
        it.setPackageSuspended(packageName, suspended)
    }

    /**
     * Unsuspends every package tracked by MuseDive (both knownPackages and UID 2000's persistent list).
     * Falls back to per-package unsuspend if talking to an older running embedded server process.
     */
    fun unsuspendAll(knownPackages: Collection<String>): Int {
        val arr = knownPackages.map(String::trim).filter(String::isNotEmpty).distinct().toTypedArray()
        val stub = remote ?: EmbeddedServerProvider.service()?.also {
            remote = it
            usingEmbedded = true
            _embeddedRunning.value = true
        } ?: return 0
        val bulk = runCatching { stub.unsuspendAll(arr) }.getOrNull()
        if (bulk != null && bulk >= 0) return bulk
        var count = 0
        for (pkg in arr) {
            if (runCatching { stub.setPackageSuspended(pkg, false) }.getOrDefault(false)) {
                count++
            }
        }
        return count
    }

    /**
     * Suspends [packages] in one batch pass via UID 2000, verifies per-package OS state,
     * and returns every package that could not be confirmed suspended.
     * Falls back to per-package suspension and verification if talking to an older running embedded server.
     */
    fun suspendPackagesBatch(packages: Collection<String>): Set<String> {
        val arr = packages.map(String::trim).filter(String::isNotEmpty).distinct().toTypedArray()
        if (arr.isEmpty()) return emptySet()
        val stub = resolveShellStub() ?: return arr.toSet()

        val failed = linkedSetOf<String>()
        val batchResult = try {
            stub.suspendPackagesBatch(arr)
        } catch (_: RemoteException) {
            if (!isBinderAlive(stub)) {
                handleRemoteLost()
                return arr.toSet()
            }
            null
        } catch (_: SecurityException) {
            handleRemoteLost()
            return arr.toSet()
        } catch (_: Throwable) {
            null
        }

        if (batchResult != null) {
            failed += batchResult
        } else {
            for (pkg in arr) {
                val ok = try {
                    stub.setPackageSuspended(pkg, true)
                } catch (_: RemoteException) {
                    if (!isBinderAlive(stub)) {
                        handleRemoteLost()
                        failed += arr.filter { it !in failed }
                        return failed
                    }
                    false
                } catch (_: Throwable) {
                    false
                }
                if (!ok) failed += pkg
            }
        }

        // Verify per-package OS suspension state even if talking to an older un-restarted embedded server.
        val toVerify = arr.filter { it !in failed }
        if (toVerify.isNotEmpty()) {
            val verifiedSuspended = filterSuspendedWithStub(stub, toVerify)
                ?: run {
                    // Binder died during verification; treat unverified packages as failed so nothing is silently trusted.
                    failed += toVerify
                    return failed
                }
            val notSuspended = toVerify.filter { it !in verifiedSuspended }
            for (pkg in notSuspended) {
                val retryOk = try {
                    stub.setPackageSuspended(pkg, true)
                } catch (_: RemoteException) {
                    if (!isBinderAlive(stub)) {
                        handleRemoteLost()
                        failed += notSuspended.filter { it !in failed }
                        return failed
                    }
                    false
                } catch (_: Throwable) {
                    false
                }
                val suspendedAfterRetry = try {
                    stub.isPackageSuspended(pkg)
                } catch (_: RemoteException) {
                    if (!isBinderAlive(stub)) {
                        handleRemoteLost()
                        failed += pkg
                        return failed
                    }
                    false
                } catch (_: Throwable) {
                    false
                }
                if (!retryOk || !suspendedAfterRetry) {
                    failed += pkg
                }
            }
        }
        return failed
    }

    /**
     * Unsuspends [packages] in one batch pass via UID 2000, verifies per-package OS state,
     * and returns every package that could not be confirmed unsuspended.
     * Falls back to per-package unsuspension and verification if talking to an older running embedded server.
     */
    fun unsuspendPackagesBatch(packages: Collection<String>): Set<String> {
        val arr = packages.map(String::trim).filter(String::isNotEmpty).distinct().toTypedArray()
        if (arr.isEmpty()) return emptySet()
        val stub = resolveShellStub() ?: return arr.toSet()

        val failed = linkedSetOf<String>()
        val batchResult = try {
            stub.unsuspendPackagesBatch(arr)
        } catch (_: RemoteException) {
            if (!isBinderAlive(stub)) {
                handleRemoteLost()
                return arr.toSet()
            }
            null
        } catch (_: SecurityException) {
            handleRemoteLost()
            return arr.toSet()
        } catch (_: Throwable) {
            null
        }

        if (batchResult != null) {
            failed += batchResult
        } else {
            for (pkg in arr) {
                val ok = try {
                    stub.setPackageSuspended(pkg, false)
                } catch (_: RemoteException) {
                    if (!isBinderAlive(stub)) {
                        handleRemoteLost()
                        failed += arr.filter { it !in failed }
                        return failed
                    }
                    false
                } catch (_: Throwable) {
                    false
                }
                if (!ok) failed += pkg
            }
        }

        // Verify per-package suspension state even if talking to an older un-restarted embedded server.
        val toVerify = arr.filter { it !in failed }
        if (toVerify.isNotEmpty()) {
            val stillSuspended = filterSuspendedWithStub(stub, toVerify)
                ?: run {
                    // Binder died during verification; treat unverified packages as failed so nothing is silently hidden.
                    failed += toVerify
                    return failed
                }
            val remaining = stillSuspended.toList()
            for ((idx, pkg) in remaining.withIndex()) {
                val retryOk = try {
                    stub.setPackageSuspended(pkg, false)
                } catch (_: RemoteException) {
                    if (!isBinderAlive(stub)) {
                        handleRemoteLost()
                        failed += remaining.subList(idx, remaining.size)
                        return failed
                    }
                    false
                } catch (_: Throwable) {
                    false
                }
                val stillAfterRetry = try {
                    stub.isPackageSuspended(pkg)
                } catch (_: RemoteException) {
                    if (!isBinderAlive(stub)) {
                        handleRemoteLost()
                        failed += remaining.subList(idx, remaining.size)
                        return failed
                    }
                    true
                } catch (_: Throwable) {
                    true
                }
                if (!retryOk || stillAfterRetry) {
                    failed += pkg
                }
            }
        }
        return failed
    }

    internal fun attachRemoteForTest(service: IVirtualDisplayService?) {
        remote = service
    }

    fun listThirdPartyPackages(): List<String> = callShellRemote(emptyList()) {
        runCatching { it.listThirdPartyPackages()?.toList().orEmpty() }.getOrDefault(emptyList())
    }

    /** Returns the persistent UID 2000 list of packages suspended by MuseDive (`/data/local/tmp/musedive_suspended.txt`). */
    fun listTrackedSuspendedPackages(): List<String> {
        val stub = resolveShellStub() ?: return emptyList()
        return try {
            stub.listTrackedSuspendedPackages()?.toList().orEmpty()
        } catch (_: RemoteException) {
            if (!isBinderAlive(stub)) handleRemoteLost()
            emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Returns the subset of [packages] currently suspended according to Android OS (`isPackageSuspended`). */
    fun filterSuspendedPackages(packages: Collection<String>): Set<String> {
        val distinct = packages.map(String::trim).filter(String::isNotEmpty).distinct()
        if (distinct.isEmpty()) return emptySet()
        val stub = resolveShellStub() ?: return emptySet()
        return filterSuspendedWithStub(stub, distinct) ?: emptySet()
    }

    fun isPackageSuspended(packageName: String): Boolean = callShellRemote(false) {
        it.isPackageSuspended(packageName)
    }

    fun forceStopPackage(packageName: String): Boolean = callShellRemote(false) {
        it.forceStopPackage(packageName)
    }

    private fun resolveShellStub(): IVirtualDisplayService? =
        remote ?: EmbeddedServerProvider.service()?.also {
            remote = it
            usingEmbedded = true
            _embeddedRunning.value = true
        }

    private fun isBinderAlive(stub: IVirtualDisplayService): Boolean =
        runCatching { stub.asBinder()?.isBinderAlive != false }.getOrDefault(false)

    /** Returns null only if the remote binder died; otherwise returns the subset still suspended. */
    private fun filterSuspendedWithStub(stub: IVirtualDisplayService, packages: List<String>): Set<String>? {
        if (packages.isEmpty()) return emptySet()
        val bulk = try {
            stub.filterSuspendedPackages(packages.toTypedArray())
        } catch (_: RemoteException) {
            if (!isBinderAlive(stub)) {
                handleRemoteLost()
                return null
            }
            null
        } catch (_: Throwable) {
            null
        }
        if (bulk != null) return bulk.toSet()

        val result = linkedSetOf<String>()
        for (pkg in packages) {
            val suspended = try {
                stub.isPackageSuspended(pkg)
            } catch (_: RemoteException) {
                if (!isBinderAlive(stub)) {
                    handleRemoteLost()
                    return null
                }
                false
            } catch (_: Throwable) {
                false
            }
            if (suspended) result += pkg
        }
        return result
    }

    fun configureWatchdog(
        active: Boolean,
        appPackage: String,
        a11yComponent: String,
        serviceComponent: String,
        lockedPackages: List<String>,
    ) {
        callShellRemote(Unit) {
            it.configureWatchdog(active, appPackage, a11yComponent, serviceComponent, lockedPackages.toTypedArray())
        }
    }

    fun drainWatchdogEvents(): List<String> = callShellRemote(emptyList()) {
        it.drainWatchdogEvents()?.toList().orEmpty()
    }

    /** Programmatically bounces MuseDive Accessibility OFF->ON via UID 2000 to heal HarmonyOS unbound state. */
    fun rebindAccessibility(a11yComponent: String): Boolean {
        val stub = remote ?: EmbeddedServerProvider.service()?.also {
            remote = it
            usingEmbedded = true
            _embeddedRunning.value = true
        } ?: return false
        return runCatching { stub.rebindAccessibility(a11yComponent) }.getOrDefault(false)
    }

    private inline fun <T> callDisplayRemote(fallback: T, block: (IVirtualDisplayService) -> T): T {
        if (_activeDisplayId.value == null) return fallback
        return callShellRemote(fallback, block)
    }

    private inline fun <T> callShellRemote(fallback: T, block: (IVirtualDisplayService) -> T): T {
        val stub = remote ?: EmbeddedServerProvider.service()?.also {
            remote = it
            usingEmbedded = true
            _embeddedRunning.value = true
        } ?: return fallback
        return try {
            block(stub)
        } catch (_: RemoteException) {
            handleRemoteLost()
            fallback
        } catch (_: SecurityException) {
            handleRemoteLost()
            fallback
        }
    }

    private fun handleRemoteLost() {
        val reason = if (usingEmbedded) "embedded_server_lost" else "shizuku_lost"
        usingEmbedded = false
        _embeddedRunning.value = false
        remote = null
        boundExternal = false
        _activeDisplayId.value = null
        _displayState.value = if (wantDisplay) DisplayState.ERROR else DisplayState.OFF
        _error.value = reason
        refreshShizukuStatus()
        onServerLost?.invoke(reason)
    }

    private fun computeShizukuState(): ShizukuState {
        if (EmbeddedServerProvider.isAlive()) return ShizukuState.READY
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            // Embedded server is built into MuseDive, so no separate Shizuku app is required: report NOT_RUNNING.
            return ShizukuState.NOT_RUNNING
        }
        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(true)
        if (preV11) return ShizukuState.NOT_RUNNING
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return if (granted) ShizukuState.READY else ShizukuState.NEEDS_PERMISSION
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQUEST_CODE_SHIZUKU = 4201
        private const val DEFAULT_WIDTH_PX = 720
        private const val DEFAULT_HEIGHT_PX = 1280
        private const val DEFAULT_DENSITY_DPI = 320
    }
}
