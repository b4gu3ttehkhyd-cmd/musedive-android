// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import gg.neighbor.musedive.core.command.LockAllRestore
import java.io.ByteArrayOutputStream
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged user-service process (UID 2000 shell) to host an off-screen trusted
 * virtual display, launch apps onto it, capture its frames, and inject display-scoped touch/key input.
 */
class VirtualDisplayShellService : IVirtualDisplayService.Stub {
    internal interface ShellOps {
        fun runCmd(vararg args: String): Boolean
        fun runCmdOutput(vararg args: String): String
        fun queryPackageSuspended(packageName: String): Boolean?
        val trackedFilePath: String
    }

    private val injectedContext: Context?
    private val embeddedMode: Boolean
    private val shellOps: ShellOps?

    constructor() : super() {
        injectedContext = null
        embeddedMode = false
        shellOps = null
    }

    constructor(context: Context) : super() {
        injectedContext = context
        embeddedMode = false
        shellOps = null
    }

    constructor(embedded: Boolean) : super() {
        injectedContext = null
        embeddedMode = embedded
        shellOps = null
        if (embedded) {
            ensureWatchdogThreadLockedOrAsync()
        }
    }

    internal constructor(shellOps: ShellOps) : super() {
        injectedContext = null
        embeddedMode = false
        this.shellOps = shellOps
    }

    private val displayLock = Any()
    private val imageLock = Any()
    private val suspendOpLock = Any()
    private val watchdogLock = Any()
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var latestImage: Image? = null
    @Volatile private var displayId: Int = -1
    @Volatile private var lastErr: String = ""
    @Volatile private var trustedDisplay: Boolean = false
    @Volatile private var trustedUnsupported: Boolean = false

    @Volatile private var watchdogActive: Boolean = false
    @Volatile private var watchdogAppPackage: String = DEFAULT_APP_PACKAGE
    @Volatile private var watchdogA11yComponent: String = ""
    @Volatile private var watchdogServiceComponent: String = ""
    @Volatile private var watchdogLockedSet: Set<String> = emptySet()
    private var watchdogThread: Thread? = null
    private val watchdogEvents = ArrayDeque<String>()
    private val suspendedByUs = linkedSetOf<String>()
    private var trackedLoaded: Boolean = false

    override fun destroy() {
        watchdogActive = false
        releaseDisplay()
        exitProcess(0)
    }

    override fun getDisplayId(): Int = displayId

    override fun lastError(): String = lastErr

    override fun isTrustedDisplay(): Boolean = trustedDisplay

    override fun isEmbeddedServer(): Boolean = embeddedMode

    @SuppressLint("WrongConstant")
    override fun ensureDisplay(width: Int, height: Int, densityDpi: Int): Int = synchronized(displayLock) {
        if (virtualDisplay != null && displayId > 0) return displayId
        releaseDisplayLocked()
        lastErr = ""
        val shellCtx = resolveShellContext() ?: run {
            lastErr = "shell_context_unavailable"
            return -1
        }
        val dm = shellCtx.getSystemService(DisplayManager::class.java) ?: run {
            lastErr = "display_manager_unavailable"
            return -1
        }
        val thread = HandlerThread("musedive-vdisplay").apply { start() }
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            synchronized(imageLock) {
                latestImage?.close()
                latestImage = img
            }
        }, handler)

        val flagCandidates = buildList {
            if (!trustedUnsupported) {
                add(FLAGS_FULL_ANDROID14)
                add(FLAGS_COMPAT_TRUSTED)
                add(FLAGS_MINIMAL_TRUSTED)
            }
            add(FLAGS_UNTRUSTED_COMPAT)
            add(FLAGS_UNTRUSTED_MINIMAL)
        }
        var created: VirtualDisplay? = null
        var usedFlags = 0
        var lastException: Throwable? = null
        for (flags in flagCandidates) {
            if (trustedUnsupported && (flags and FLAG_TRUSTED) != 0) continue
            try {
                created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val config = VirtualDisplayConfig.Builder(DISPLAY_NAME, width, height, densityDpi)
                        .setSurface(reader.surface)
                        .setFlags(flags)
                        .build()
                    dm.createVirtualDisplay(config)
                } else {
                    @Suppress("DEPRECATION")
                    dm.createVirtualDisplay(DISPLAY_NAME, width, height, densityDpi, reader.surface, flags)
                }
                if (created != null && created.display != null && created.display.displayId > 0) {
                    usedFlags = flags
                    break
                }
                created?.release()
                created = null
            } catch (t: Throwable) {
                lastException = t
                if ((flags and FLAG_TRUSTED) != 0 && t is SecurityException &&
                    t.message?.contains("ADD_TRUSTED_DISPLAY", ignoreCase = true) == true
                ) {
                    trustedUnsupported = true
                }
                created?.release()
                created = null
            }
        }

        if (created == null) {
            lastErr = lastException?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "create_virtual_display_failed"
            reader.close()
            thread.quitSafely()
            return -1
        }

        imageThread = thread
        imageReader = reader
        virtualDisplay = created
        trustedDisplay = (usedFlags and FLAG_TRUSTED) != 0
        displayId = created.display.displayId
        displayId
    }

    override fun releaseDisplay() = synchronized(displayLock) {
        releaseDisplayLocked()
    }

    private fun releaseDisplayLocked() {
        displayId = -1
        trustedDisplay = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        synchronized(imageLock) {
            runCatching { latestImage?.close() }
            latestImage = null
        }
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { imageThread?.quitSafely() }
        imageThread = null
    }

    override fun launchApp(packageName: String?, componentName: String?): Boolean {
        val id = displayId
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return false
        if (id <= 0) return false
        val target = componentName?.takeIf { it.isNotBlank() }
        // Fullscreen windowing mode (1) avoids Samsung tablet freeform/DeX chrome on secondary displays.
        if (target != null) {
            if (runCmd("am", "start", "--display", id.toString(), "--windowingMode", "1",
                    "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-n", target)) {
                return true
            }
            if (runCmd("am", "start", "--display", id.toString(),
                    "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-n", target)) {
                return true
            }
        }
        val shellCtx = resolveShellContext()
        if (shellCtx != null) {
            val intent = if (target != null) {
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(ComponentName.unflattenFromString(target))
            } else {
                shellCtx.packageManager.getLaunchIntentForPackage(pkg)
            }
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle()
                if (runCatching { shellCtx.startActivity(intent, opts) }.isSuccess) return true
            }
        }
        return runCmd("am", "start", "--display", id.toString(), pkg)
    }

    override fun tap(x: Float, y: Float, holdMs: Long, secondTapGapMs: Long): Boolean {
        val id = displayId
        if (id <= 0) return false
        val pressMs = holdMs.coerceIn(25L, 5_000L)
        if (injectTap(id, x, y, pressMs)) {
            if (secondTapGapMs > 0L) {
                SystemClock.sleep(secondTapGapMs.coerceIn(20L, 500L))
                return injectTap(id, x, y, 50L)
            }
            return true
        }
        val ix = x.toInt().toString()
        val iy = y.toInt().toString()
        val firstOk = if (pressMs > 120L) {
            runCmd("input", "-d", id.toString(), "swipe", ix, iy, ix, iy, pressMs.toString())
        } else {
            runCmd("input", "-d", id.toString(), "tap", ix, iy)
        }
        if (firstOk && secondTapGapMs > 0L) {
            SystemClock.sleep(secondTapGapMs.coerceIn(20L, 500L))
            return runCmd("input", "-d", id.toString(), "tap", ix, iy)
        }
        return firstOk
    }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val id = displayId
        if (id <= 0) return false
        val dur = durationMs.coerceIn(40L, 5_000L)
        if (injectSwipe(id, x1, y1, x2, y2, dur)) return true
        return runCmd(
            "input", "-d", id.toString(), "swipe",
            x1.toInt().toString(), y1.toInt().toString(),
            x2.toInt().toString(), y2.toInt().toString(),
            dur.toString(),
        )
    }

    override fun keyEvent(keyCode: Int): Boolean {
        val id = displayId
        if (id <= 0) return false
        if (injectKey(id, keyCode)) return true
        return runCmd("input", "-d", id.toString(), "keyevent", keyCode.toString())
    }

    override fun inputText(text: String?): Boolean {
        val id = displayId
        val value = text?.takeIf { it.isNotEmpty() } ?: return false
        if (id <= 0) return false
        val safe = value.replace(" ", "%s")
        return runCmd("input", "-d", id.toString(), "text", safe)
    }

    override fun captureJpeg(maxSide: Int, qualityPercent: Int): ByteArray? {
        val id = displayId
        if (id <= 0) return null
        val bitmap = grabImageReaderBitmap() ?: grabScreencapBitmap(id) ?: return null
        return try {
            encodeJpeg(bitmap, maxSide.coerceIn(256, 2048), qualityPercent.coerceIn(10, 95))
        } finally {
            bitmap.recycle()
        }
    }

    private fun grabImageReaderBitmap(): Bitmap? = synchronized(imageLock) {
        val img = latestImage ?: return null
        try {
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * img.width
            val paddedWidth = img.width + rowPadding / pixelStride
            val full = Bitmap.createBitmap(paddedWidth, img.height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            full.copyPixelsFromBuffer(buffer)
            if (paddedWidth == img.width) {
                full
            } else {
                val cropped = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
                full.recycle()
                cropped
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun grabScreencapBitmap(id: Int): Bitmap? = runCatching {
        val process = ProcessBuilder("screencap", "-d", id.toString(), "-p").start()
        val png = process.inputStream.readBytes()
        process.waitFor()
        if (png.isEmpty()) null else BitmapFactory.decodeByteArray(png, 0, png.size)
    }.getOrNull()

    private fun encodeJpeg(source: Bitmap, maxSide: Int, quality: Int): ByteArray {
        val longest = maxOf(source.width, source.height).coerceAtLeast(1)
        val scale = minOf(1.0, maxSide.toDouble() / longest)
        val scaled = if (scale < 1.0) {
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            source
        }
        try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            val bytes = out.toByteArray()
            if (bytes.size <= MAX_BINDER_JPEG_BYTES) return bytes
            val smaller = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 55, smaller)
            return smaller.toByteArray()
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    private fun injectTap(id: Int, x: Float, y: Float, holdMs: Long): Boolean {
        val downTime = SystemClock.uptimeMillis()
        if (!injectMotion(id, downTime, downTime, MotionEvent.ACTION_DOWN, x, y)) return false
        SystemClock.sleep(holdMs)
        val upTime = SystemClock.uptimeMillis()
        return injectMotion(id, downTime, upTime, MotionEvent.ACTION_UP, x, y)
    }

    private fun injectSwipe(id: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val downTime = SystemClock.uptimeMillis()
        if (!injectMotion(id, downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1)) return false
        val steps = (durationMs / 16L).toInt().coerceIn(2, 120)
        val stepDelay = (durationMs / steps).coerceAtLeast(4L)
        for (i in 1 until steps) {
            SystemClock.sleep(stepDelay)
            val t = i.toFloat() / steps
            val cx = x1 + (x2 - x1) * t
            val cy = y1 + (y2 - y1) * t
            if (!injectMotion(id, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy)) return false
        }
        SystemClock.sleep(stepDelay)
        return injectMotion(id, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2)
    }

    private fun injectMotion(id: Int, downTime: Long, eventTime: Long, action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        return try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            setEventDisplayId(event, id)
            injectInputEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun injectKey(id: Int, keyCode: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
        )
        val up = KeyEvent(
            now, now + 20L, KeyEvent.ACTION_UP, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
        )
        setEventDisplayId(down, id)
        setEventDisplayId(up, id)
        return injectInputEvent(down) && injectInputEvent(up)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun setEventDisplayId(event: InputEvent, id: Int) {
        val method = setDisplayIdMethod ?: InputEvent::class.java
            .getMethod("setDisplayId", Int::class.javaPrimitiveType)
            .also { setDisplayIdMethod = it }
        method.invoke(event, id)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun injectInputEvent(event: InputEvent): Boolean = runCatching {
        val manager = inputManagerInstance ?: resolveInputManager()?.also { inputManagerInstance = it } ?: return false
        val method = injectMethod ?: manager.javaClass
            .getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .also { injectMethod = it }
        method.invoke(manager, event, INJECT_INPUT_EVENT_MODE_ASYNC) as? Boolean ?: false
    }.getOrDefault(false)

    @SuppressLint("PrivateApi")
    private fun resolveInputManager(): Any? {
        val candidates = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager",
        )
        for (name in candidates) {
            val instance = runCatching {
                Class.forName(name).getMethod("getInstance").invoke(null)
            }.getOrNull()
            if (instance != null) return instance
        }
        return null
    }

    @SuppressLint("PrivateApi")
    private fun resolveShellContext(): Context? {
        val base = injectedContext ?: runCatching {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getMethod("currentActivityThread").invoke(null)
                ?: threadClass.getMethod("systemMain").invoke(null)
            threadClass.getMethod("getSystemContext").invoke(thread) as? Context
        }.getOrNull() ?: return null

        if (base.packageName == SHELL_PACKAGE) return base
        return runCatching {
            base.createPackageContext(SHELL_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
        }.getOrElse {
            object : ContextWrapper(base) {
                override fun getPackageName(): String = SHELL_PACKAGE
                override fun getOpPackageName(): String = SHELL_PACKAGE
            }
        }
    }

    override fun setPackageSuspended(packageName: String?, suspended: Boolean): Boolean = synchronized(suspendOpLock) {
        setPackageSuspendedLocked(packageName, suspended)
    }

    private fun setPackageSuspendedLocked(packageName: String?, suspended: Boolean): Boolean {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (suspended && (pkg == watchdogAppPackage || pkg in PROTECTED_PACKAGES)) {
            lastErr = "protected_package:$pkg"
            return false
        }
        if (!suspended) {
            removeFromWatchdogLocked(setOf(pkg))
            val verifiedUnsuspended = unsuspendSingleVerified(pkg)
            if (!verifiedUnsuspended) {
                lastErr = "unsuspend_still_suspended:$pkg"
                return false
            }
            synchronized(watchdogLock) {
                loadTrackedSuspendedLocked()
                suspendedByUs.remove(pkg)
                saveTrackedSuspendedLocked()
            }
            return true
        }
        val ok = suspendSingleVerified(pkg)
        if (!ok) {
            lastErr = "suspend_failed:$pkg"
            return false
        }
        synchronized(watchdogLock) {
            loadTrackedSuspendedLocked()
            suspendedByUs += pkg
            saveTrackedSuspendedLocked()
        }
        runCmd("am", "force-stop", pkg)
        ensureWatchdogThreadLockedOrAsync()
        return true
    }

    override fun unsuspendAll(knownPackages: Array<String>?): Int = synchronized(suspendOpLock) {
        val targets = linkedSetOf<String>()
        synchronized(watchdogLock) {
            loadTrackedSuspendedLocked()
            targets += suspendedByUs
            targets += watchdogLockedSet
        }
        knownPackages?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }?.let { targets += it }
        if (targets.isEmpty()) return 0

        removeFromWatchdogLocked(targets)
        val cleared = linkedSetOf<String>()
        for (chunk in targets.chunked(BATCH_CHUNK_SIZE)) {
            runCmd(*buildList {
                add("cmd"); add("package"); add("unsuspend"); add("--user"); add("0"); addAll(chunk)
            }.toTypedArray())
            for (pkg in chunk) {
                val unsuspended = !isPackageSuspended(pkg) || unsuspendSingleVerified(pkg)
                if (unsuspended) cleared += pkg
            }
        }
        synchronized(watchdogLock) {
            loadTrackedSuspendedLocked()
            suspendedByUs.removeAll(cleared)
            saveTrackedSuspendedLocked()
        }
        cleared.size
    }

    override fun suspendPackagesBatch(packages: Array<String>?): Array<String> = synchronized(suspendOpLock) {
        val deduped = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        packages?.forEach { raw ->
            val pkg = raw.trim()
            if (pkg.isEmpty()) return@forEach
            if (pkg == watchdogAppPackage || pkg in PROTECTED_PACKAGES) {
                failed += pkg
                return@forEach
            }
            deduped += pkg
        }
        if (deduped.isEmpty()) return failed.toTypedArray()

        val succeeded = linkedSetOf<String>()
        for (chunk in deduped.chunked(BATCH_CHUNK_SIZE)) {
            runCmd(*buildList {
                add("cmd"); add("package"); add("suspend"); add("--user"); add("0"); addAll(chunk)
            }.toTypedArray())
            for (pkg in chunk) {
                if (isPackageSuspended(pkg)) {
                    succeeded += pkg
                } else if (suspendSingleVerified(pkg)) {
                    succeeded += pkg
                } else {
                    failed += pkg
                }
            }
        }
        if (succeeded.isNotEmpty()) {
            // Single-pass force-stop for newly suspended apps.
            for (chunk in succeeded.chunked(BATCH_CHUNK_SIZE)) {
                val safeArgs = chunk.filter { PKG_SAFE_REGEX.matches(it) }
                if (safeArgs.isNotEmpty()) {
                    val script = safeArgs.joinToString("; ") { "am force-stop $it" }
                    runCmd("sh", "-c", script)
                }
            }
            synchronized(watchdogLock) {
                loadTrackedSuspendedLocked()
                suspendedByUs += succeeded
                saveTrackedSuspendedLocked()
            }
            ensureWatchdogThreadLockedOrAsync()
        }
        if (failed.isNotEmpty()) {
            lastErr = "suspend_batch_failed:${failed.take(5).joinToString(",")}"
        }
        failed.toTypedArray()
    }

    override fun unsuspendPackagesBatch(packages: Array<String>?): Array<String> = synchronized(suspendOpLock) {
        val deduped = packages?.map(String::trim)?.filter(String::isNotEmpty)?.distinct().orEmpty()
        if (deduped.isEmpty()) return emptyArray()

        // Immediately drop targets from the watchdog set before unsuspending so the watchdog cannot re-suspend them.
        removeFromWatchdogLocked(deduped.toSet())

        val succeeded = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        for (chunk in deduped.chunked(BATCH_CHUNK_SIZE)) {
            // Note: AOSP `cmd package unsuspend` exits 0 even on partial/total failure, so we ALWAYS verify per package.
            runCmd(*buildList {
                add("cmd"); add("package"); add("unsuspend"); add("--user"); add("0"); addAll(chunk)
            }.toTypedArray())
            for (pkg in chunk) {
                if (!isPackageSuspended(pkg)) {
                    succeeded += pkg
                } else if (unsuspendSingleVerified(pkg)) {
                    succeeded += pkg
                } else {
                    failed += pkg
                }
            }
        }
        if (succeeded.isNotEmpty()) {
            synchronized(watchdogLock) {
                loadTrackedSuspendedLocked()
                suspendedByUs.removeAll(succeeded)
                saveTrackedSuspendedLocked()
            }
        }
        if (failed.isNotEmpty()) {
            lastErr = "unsuspend_batch_failed:${failed.take(5).joinToString(",")}"
        }
        failed.toTypedArray()
    }

    private fun unsuspendSingleVerified(pkg: String): Boolean {
        runCmd("cmd", "package", "unsuspend", "--user", "0", pkg)
        if (!isPackageSuspended(pkg)) return true
        runCmd("cmd", "package", "unsuspend", pkg)
        if (!isPackageSuspended(pkg)) return true
        runCmd("pm", "unsuspend", "--user", "0", pkg)
        if (!isPackageSuspended(pkg)) return true
        runCmd("pm", "unsuspend", pkg)
        return !isPackageSuspended(pkg)
    }

    private fun suspendSingleVerified(pkg: String): Boolean {
        // Note: AOSP `cmd package suspend` exits 0 even when the OS refuses suspension (e.g. Play Store on restricted OEMs),
        // so ALWAYS verify actual OS suspended state via isPackageSuspended(pkg).
        runCmd("cmd", "package", "suspend", "--user", "0", pkg)
        if (isPackageSuspended(pkg)) return true
        runCmd("cmd", "package", "suspend", pkg)
        if (isPackageSuspended(pkg)) return true
        runCmd("pm", "suspend", "--user", "0", pkg)
        if (isPackageSuspended(pkg)) return true
        runCmd("pm", "suspend", pkg)
        return isPackageSuspended(pkg)
    }

    private fun removeFromWatchdogLocked(packages: Set<String>) {
        if (packages.isEmpty()) return
        synchronized(watchdogLock) {
            if (watchdogLockedSet.isNotEmpty()) {
                watchdogLockedSet = watchdogLockedSet - packages
            }
        }
    }

    override fun listThirdPartyPackages(): Array<String> {
        val out = runCmdOutput("pm", "list", "packages", "-3")
        if (out.isBlank()) return emptyArray()
        return out.lineSequence()
            .map(String::trim)
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
            .toTypedArray()
    }

    override fun listTrackedSuspendedPackages(): Array<String> = synchronized(watchdogLock) {
        loadTrackedSuspendedLocked()
        suspendedByUs.toTypedArray()
    }

    override fun filterSuspendedPackages(packages: Array<String>?): Array<String> {
        val deduped = packages?.map(String::trim)?.filter(String::isNotEmpty)?.distinct().orEmpty()
        if (deduped.isEmpty()) return emptyArray()
        val suspended = linkedSetOf<String>()
        for (pkg in deduped) {
            if (isPackageSuspended(pkg)) suspended += pkg
        }
        return suspended.toTypedArray()
    }

    override fun isPackageSuspended(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        shellOps?.queryPackageSuspended(pkg)?.let { return it }
        if (shellOps == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = resolveShellContext()?.packageManager
            if (pm != null) {
                try {
                    return pm.isPackageSuspended(pkg)
                } catch (_: PackageManager.NameNotFoundException) {
                    return false
                } catch (_: Throwable) {
                    // Fall through to dumpsys package check.
                }
            }
        }
        val dump = runCmdOutput("dumpsys", "package", pkg)
        return LockAllRestore.isPackageSuspendedInDumpsys(dump, userId = 0)
    }

    override fun forceStopPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (pkg == watchdogAppPackage || pkg in PROTECTED_PACKAGES) return false
        return runCmd("am", "force-stop", pkg)
    }

    override fun configureWatchdog(
        active: Boolean,
        appPackage: String?,
        a11yComponent: String?,
        serviceComponent: String?,
        lockedPackages: Array<String>?,
    ) {
        synchronized(watchdogLock) {
            watchdogActive = active
            val cleanPkg = appPackage?.trim().orEmpty()
            if (cleanPkg.isNotEmpty()) watchdogAppPackage = cleanPkg
            watchdogA11yComponent = a11yComponent?.trim().orEmpty()
            watchdogServiceComponent = serviceComponent?.trim().orEmpty()
            watchdogLockedSet = lockedPackages?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }?.toSet().orEmpty()
            loadTrackedSuspendedLocked()
            if (active && watchdogAppPackage.isNotEmpty()) {
                runCmd("appops", "set", watchdogAppPackage, "GET_USAGE_STATS", "allow")
            }
            if (active || suspendedByUs.isNotEmpty() || embeddedMode) {
                startWatchdogThreadLocked()
            }
        }
    }

    override fun drainWatchdogEvents(): Array<String> = synchronized(watchdogLock) {
        if (watchdogEvents.isEmpty()) return emptyArray()
        val copy = watchdogEvents.toTypedArray()
        watchdogEvents.clear()
        copy
    }

    override fun rebindAccessibility(a11yComponent: String?): Boolean {
        val comp = a11yComponent?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val target = ComponentName.unflattenFromString(comp)
        val current = runCmdOutput("settings", "get", "secure", "enabled_accessibility_services").trim()
        val others = parseEnabledServices(current).filterNot { token ->
            token == comp || (target != null && ComponentName.unflattenFromString(token) == target)
        }
        val withoutOurs = others.joinToString(":")
        val withOurs = (others + comp).joinToString(":")
        runCmd("settings", "put", "secure", "enabled_accessibility_services", withoutOurs)
        try {
            Thread.sleep(400L)
        } catch (_: InterruptedException) {
            // Continue re-enabling immediately even if interrupted.
        }
        val ok1 = runCmd("settings", "put", "secure", "enabled_accessibility_services", withOurs)
        val ok2 = runCmd("settings", "put", "secure", "accessibility_enabled", "1")
        return ok1 && ok2
    }

    private fun parseEnabledServices(raw: String): List<String> {
        if (raw.isBlank() || raw.equals("null", ignoreCase = true)) return emptyList()
        return raw.split(':').map(String::trim).filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun isServiceActiveInDumpsys(appPkg: String, simpleServiceName: String): Boolean {
        val dump = runCmdOutput("dumpsys", "activity", "services", appPkg)
        if (dump.isBlank() || dump.contains("(nothing)", ignoreCase = true)) return false
        return dump.split("* ServiceRecord{").drop(1).any { block ->
            val header = block.substringBefore('\n')
            header.contains(simpleServiceName) &&
                (block.contains("app=ProcessRecord", ignoreCase = true) ||
                    block.contains("isForeground=true", ignoreCase = true))
        }
    }

    private fun ensureWatchdogThreadLockedOrAsync() = synchronized(watchdogLock) {
        startWatchdogThreadLocked()
    }

    private fun startWatchdogThreadLocked() {
        if (shellOps != null) return
        if (watchdogThread == null || watchdogThread?.isAlive != true) {
            watchdogThread = Thread(::runWatchdogLoop, "musedive-uid2000-watchdog").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun trackedFile(): java.io.File = java.io.File(shellOps?.trackedFilePath ?: SUSPENDED_TRACK_FILE)

    private fun loadTrackedSuspendedLocked() {
        if (trackedLoaded) return
        trackedLoaded = true
        runCatching {
            val file = trackedFile()
            if (file.exists()) {
                file.readLines()
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .forEach(suspendedByUs::add)
            }
        }
    }

    private fun saveTrackedSuspendedLocked() {
        runCatching {
            val file = trackedFile()
            if (suspendedByUs.isEmpty()) {
                if (file.exists()) file.delete()
            } else {
                file.writeText(suspendedByUs.joinToString("\n") + "\n")
            }
        }
    }

    private fun queueWatchdogEvent(code: String) = synchronized(watchdogLock) {
        if (watchdogEvents.lastOrNull() == code) return@synchronized
        if (watchdogEvents.size >= 32) watchdogEvents.removeFirst()
        watchdogEvents.addLast(code)
    }

    internal fun reassertLockedPackagesPass(snapshot: Set<String> = watchdogLockedSet) {
        val appPkg = watchdogAppPackage.ifBlank { DEFAULT_APP_PACKAGE }
        for (pkg in snapshot) {
            if (!watchdogActive) break
            if (pkg == appPkg || pkg in PROTECTED_PACKAGES) continue
            val reasserted = synchronized(suspendOpLock) {
                if (!watchdogActive || pkg !in watchdogLockedSet) {
                    false
                } else if (!isPackageSuspended(pkg)) {
                    setPackageSuspendedLocked(pkg, true)
                } else {
                    false
                }
            }
            if (reasserted) {
                queueWatchdogEvent("suspend_reasserted:$pkg")
            }
        }
    }

    private fun runWatchdogLoop() {
        var tick = 0
        var missingInstallTicks = 0
        var lastA11yRebindMs = 0L
        while (true) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            val appPkg = watchdogAppPackage.ifBlank { DEFAULT_APP_PACKAGE }

            // 0. Detect if MuseDive itself was uninstalled: unsuspend everything we ever suspended and exit cleanly.
            val installedPath = runCmdOutput("pm", "path", appPkg).trim()
            if (installedPath.isEmpty()) {
                missingInstallTicks++
                if (missingInstallTicks >= 2) {
                    watchdogActive = false
                    runCatching { unsuspendAll(null) }
                    runCatching { releaseDisplay() }
                    exitProcess(0)
                }
                continue
            } else {
                missingInstallTicks = 0
            }

            if (!watchdogActive) continue
            val a11yComp = watchdogA11yComponent
            val svcComp = watchdogServiceComponent

            // 1. Re-assert Accessibility service if turned off OR if HarmonyOS left it enabled in Settings but unbound.
            if (a11yComp.isNotEmpty()) {
                val target = ComponentName.unflattenFromString(a11yComp)
                val current = runCmdOutput("settings", "get", "secure", "enabled_accessibility_services").trim()
                val enabled = runCmdOutput("settings", "get", "secure", "accessibility_enabled").trim()
                val parsed = parseEnabledServices(current)
                val hasComp = parsed.any { token ->
                    token == a11yComp || (target != null && ComponentName.unflattenFromString(token) == target)
                }
                if (!hasComp || enabled != "1") {
                    val next = if (hasComp) parsed.joinToString(":") else (parsed + a11yComp).joinToString(":")
                    val ok1 = runCmd("settings", "put", "secure", "enabled_accessibility_services", next)
                    val ok2 = runCmd("settings", "put", "secure", "accessibility_enabled", "1")
                    queueWatchdogEvent(if (ok1 && ok2) "a11y_reasserted" else "a11y_reassert_failed")
                } else {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastA11yRebindMs >= A11Y_REBIND_COOLDOWN_MS &&
                        !isServiceActiveInDumpsys(appPkg, "PilotAccessibilityService")
                    ) {
                        lastA11yRebindMs = now
                        val ok = rebindAccessibility(a11yComp)
                        queueWatchdogEvent(if (ok) "a11y_rebound" else "a11y_rebind_failed")
                    }
                }
            }

            // 2. Periodically re-assert overlay, background, usage stats, wake lock, standby bucket & Doze whitelist (every ~30s).
            if (appPkg.isNotEmpty() && tick % 5 == 0) {
                runCmd("appops", "set", appPkg, "SYSTEM_ALERT_WINDOW", "allow")
                runCmd("appops", "set", appPkg, "RUN_IN_BACKGROUND", "allow")
                runCmd("appops", "set", appPkg, "RUN_ANY_IN_BACKGROUND", "allow")
                runCmd("appops", "set", appPkg, "GET_USAGE_STATS", "allow")
                runCmd("appops", "set", appPkg, "WAKE_LOCK", "allow")
                runCmd("appops", "set", appPkg, "SCHEDULE_EXACT_ALARM", "allow")
                runCmd("dumpsys", "deviceidle", "whitelist", "+$appPkg")
                runCmd("am", "set-standby-bucket", appPkg, "active")
            }

            // 3. Recover if MuseDive's app process OR MuseLinkService was stopped/killed while protection is ON.
            if (appPkg.isNotEmpty() && svcComp.isNotEmpty()) {
                val pid = runCmdOutput("pidof", appPkg).trim()
                val svcAlive = pid.isNotEmpty() && isServiceActiveInDumpsys(appPkg, "MuseLinkService")
                if (!svcAlive) {
                    val restarted = runCmd("am", "start-foreground-service", "-n", svcComp, "-a", "gg.neighbor.musedive.START") ||
                        runCmd("am", "startservice", "-n", svcComp, "-a", "gg.neighbor.musedive.START")
                    if (restarted) queueWatchdogEvent("force_stop_recovered")
                }
            }

            // 4. Re-assert pm suspend for locked packages if anything unsuspended them externally.
            val locked = watchdogLockedSet
            if (locked.isNotEmpty() && tick % 2 == 0) {
                reassertLockedPackagesPass(locked)
            }
            tick++
        }
    }

    private fun runCmd(vararg args: String): Boolean {
        shellOps?.let { return it.runCmd(*args) }
        return runCatching {
            val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().readText()
            proc.waitFor() == 0
        }.getOrDefault(false)
    }

    private fun runCmdOutput(vararg args: String): String {
        shellOps?.let { return it.runCmdOutput(*args) }
        return runCatching {
            val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            out
        }.getOrDefault("")
    }

    private companion object {
        const val DISPLAY_NAME = "MuseDiveVirtual"
        const val SHELL_PACKAGE = "com.android.shell"
        const val DEFAULT_APP_PACKAGE = "gg.neighbor.musedive"
        const val SUSPENDED_TRACK_FILE = "/data/local/tmp/musedive_suspended.txt"
        const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        const val MAX_BINDER_JPEG_BYTES = 400_000
        const val WATCHDOG_INTERVAL_MS = 6_000L
        const val A11Y_REBIND_COOLDOWN_MS = 30_000L
        const val BATCH_CHUNK_SIZE = 20
        val PKG_SAFE_REGEX = Regex("^[A-Za-z0-9._]+$")
        val PROTECTED_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "com.android.telecom",
            "com.android.server.telecom",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.contacts",
            "com.huawei.contacts",
            "com.samsung.android.dialer",
            "com.android.incallui",
            "com.android.emergency",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.huawei.systemmanager",
            "com.hihonor.systemmanager",
            "com.huawei.android.launcher",
            "com.hihonor.android.launcher",
            "moe.shizuku.privileged.api",
            "com.google.android.gms",
            "com.huawei.hwid",
            "com.huawei.hms",
        )

        // AOSP DisplayManager virtual display flags (matches scrcpy --new-display).
        const val FLAG_PUBLIC = 1 shl 0
        const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
        const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        const val FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 shl 9
        const val FLAG_TRUSTED = 1 shl 10
        const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        const val FLAG_OWN_FOCUS = 1 shl 14

        const val FLAGS_MINIMAL_TRUSTED =
            FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED

        const val FLAGS_COMPAT_TRUSTED =
            FLAGS_MINIMAL_TRUSTED or FLAG_ROTATES_WITH_CONTENT or
                FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS or FLAG_ALWAYS_UNLOCKED

        const val FLAGS_FULL_ANDROID14 =
            FLAGS_COMPAT_TRUSTED or FLAG_OWN_DISPLAY_GROUP or
                FLAG_TOUCH_FEEDBACK_DISABLED or FLAG_OWN_FOCUS

        const val FLAGS_UNTRUSTED_COMPAT =
            FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL

        const val FLAGS_UNTRUSTED_MINIMAL =
            FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY

        @Volatile var inputManagerInstance: Any? = null
        @Volatile var injectMethod: java.lang.reflect.Method? = null
        @Volatile var setDisplayIdMethod: java.lang.reflect.Method? = null
    }
}
