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

    @Volatile private var remote: IVirtualDisplayService? = null
    @Volatile private var bound = false
    @Volatile private var wantActive = false
    @Volatile private var pendingPermissionRequest = false

    val widthPx: Int = DEFAULT_WIDTH_PX
    val heightPx: Int = DEFAULT_HEIGHT_PX
    val densityDpi: Int = DEFAULT_DENSITY_DPI
    val density: Float = DEFAULT_DENSITY_DPI / 160f

    val isActive: Boolean get() = _activeDisplayId.value != null && remote != null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(app.packageName, VirtualDisplayShellService::class.java.name))
            .tag("vdisplay")
            .daemon(false)
            .processNameSuffix("vdisplay")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = IVirtualDisplayService.Stub.asInterface(service)
            remote = stub
            bound = true
            worker.execute {
                if (!wantActive) {
                    runCatching { stub.releaseDisplay() }
                    return@execute
                }
                val id = runCatching { stub.ensureDisplay(widthPx, heightPx, densityDpi) }.getOrElse { -1 }
                if (id > 0 && wantActive) {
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
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remote = null
            bound = false
            _activeDisplayId.value = null
            if (wantActive) {
                _displayState.value = DisplayState.ERROR
                _error.value = "shizuku_disconnected"
            } else {
                _displayState.value = DisplayState.OFF
            }
            refreshShizukuStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        val state = refreshShizukuStatus()
        if (pendingPermissionRequest && state == ShizukuState.NEEDS_PERMISSION) {
            pendingPermissionRequest = false
            requestPermission()
        } else if (wantActive && state == ShizukuState.READY && !isActive) {
            start()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        remote = null
        bound = false
        _activeDisplayId.value = null
        _displayState.value = if (wantActive) DisplayState.ERROR else DisplayState.OFF
        refreshShizukuStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != REQUEST_CODE_SHIZUKU) return@OnRequestPermissionResultListener
        pendingPermissionRequest = false
        refreshShizukuStatus()
        if (grantResult == PackageManager.PERMISSION_GRANTED && wantActive) start()
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshShizukuStatus()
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

    fun start() {
        wantActive = true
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
            worker.execute {
                val id = runCatching { existing.ensureDisplay(widthPx, heightPx, densityDpi) }.getOrElse { -1 }
                if (id > 0 && wantActive) {
                    val trusted = runCatching { existing.isTrustedDisplay() }.getOrDefault(true)
                    _activeDisplayId.value = id
                    _displayState.value = if (trusted) DisplayState.ACTIVE else DisplayState.ACTIVE_COMPAT
                    _error.value = null
                } else {
                    _activeDisplayId.value = null
                    _displayState.value = DisplayState.ERROR
                    _error.value = runCatching { existing.lastError() }.getOrNull().orEmpty().ifBlank { "virtual_display_failed" }
                }
            }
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
        wantActive = false
        pendingPermissionRequest = false
        val current = remote
        remote = null
        val wasBound = bound
        bound = false
        _activeDisplayId.value = null
        _displayState.value = DisplayState.OFF
        _error.value = null
        worker.execute {
            runCatching { current?.releaseDisplay() }
            if (wasBound) {
                runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            }
        }
    }

    fun launchApp(packageName: String, componentName: String?): Boolean = callRemote(false) {
        it.launchApp(packageName, componentName)
    }

    fun tap(x: Float, y: Float, holdMs: Long, secondTapGapMs: Long): Boolean = callRemote(false) {
        it.tap(x, y, holdMs, secondTapGapMs)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean = callRemote(false) {
        it.swipe(x1, y1, x2, y2, durationMs)
    }

    fun keyEvent(keyCode: Int): Boolean = callRemote(false) {
        it.keyEvent(keyCode)
    }

    fun inputText(text: String): Boolean = callRemote(false) {
        it.inputText(text)
    }

    fun captureJpeg(maxSide: Int, quality: Double): ByteArray? = callRemote(null) {
        it.captureJpeg(maxSide, (quality * 100).toInt().coerceIn(10, 95))
    }

    private inline fun <T> callRemote(fallback: T, block: (IVirtualDisplayService) -> T): T {
        val stub = remote ?: return fallback
        if (_activeDisplayId.value == null) return fallback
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
        remote = null
        bound = false
        _activeDisplayId.value = null
        _displayState.value = if (wantActive) DisplayState.ERROR else DisplayState.OFF
        _error.value = "shizuku_lost"
        refreshShizukuStatus()
    }

    private fun computeShizukuState(): ShizukuState {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            val installed = runCatching {
                app.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
                true
            }.getOrDefault(false)
            return if (installed) ShizukuState.NOT_RUNNING else ShizukuState.NOT_INSTALLED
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
