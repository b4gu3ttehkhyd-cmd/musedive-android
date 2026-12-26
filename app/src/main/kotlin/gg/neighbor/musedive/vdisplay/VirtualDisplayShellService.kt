// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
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
import java.io.ByteArrayOutputStream
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged user-service process (UID 2000 shell) to host an off-screen trusted
 * virtual display, launch apps onto it, capture its frames, and inject display-scoped touch/key input.
 */
class VirtualDisplayShellService : IVirtualDisplayService.Stub {
    private val injectedContext: Context?

    constructor() : super() {
        injectedContext = null
    }

    constructor(context: Context) : super() {
        injectedContext = context
    }

    private val displayLock = Any()
    private val imageLock = Any()
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var latestImage: Image? = null
    @Volatile private var displayId: Int = -1
    @Volatile private var lastErr: String = ""
    @Volatile private var trustedDisplay: Boolean = false
    @Volatile private var trustedUnsupported: Boolean = false

    override fun destroy() {
        releaseDisplay()
        exitProcess(0)
    }

    override fun getDisplayId(): Int = displayId

    override fun lastError(): String = lastErr

    override fun isTrustedDisplay(): Boolean = trustedDisplay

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

    private fun runCmd(vararg args: String): Boolean = runCatching {
        val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
        proc.inputStream.bufferedReader().readText()
        proc.waitFor() == 0
    }.getOrDefault(false)

    private companion object {
        const val DISPLAY_NAME = "MuseDiveVirtual"
        const val SHELL_PACKAGE = "com.android.shell"
        const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        const val MAX_BINDER_JPEG_BYTES = 400_000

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
