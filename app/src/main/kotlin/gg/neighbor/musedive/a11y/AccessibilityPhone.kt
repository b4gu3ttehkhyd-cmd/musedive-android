// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import gg.neighbor.musedive.core.command.Clock
import gg.neighbor.musedive.core.command.GlobalAction
import gg.neighbor.musedive.core.command.KeyAction
import gg.neighbor.musedive.core.command.LauncherApp
import gg.neighbor.musedive.core.command.PhoneActions
import gg.neighbor.musedive.core.command.Point
import gg.neighbor.musedive.core.command.Readiness
import gg.neighbor.musedive.core.command.ScreenItem
import gg.neighbor.musedive.core.command.ScreenSnapshot
import gg.neighbor.musedive.core.command.Screenshot
import gg.neighbor.musedive.core.command.ScrollPick
import gg.neighbor.musedive.core.command.TapKind
import gg.neighbor.musedive.core.command.TextField
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.vdisplay.VirtualDisplayController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

object AndroidClock : Clock {
    override fun nowMs() = SystemClock.uptimeMillis()
    override suspend fun sleep(ms: Long) = delay(ms)
}

/**
 * core's [PhoneActions] over the accessibility service, optionally targeting the hidden Shizuku virtual display
 * when Background Display mode is enabled and active, falling back cleanly to the real screen otherwise.
 */
class AccessibilityPhone(context: Context) : PhoneActions {
    private val app = context.applicationContext
    private val museApp = app.museDive
    private val display = DisplayInfo(app, ::activeVirtualDisplay)
    private val launcher = AppLauncher(app)
    private var screenshotter: Pair<AccessibilityService, Screenshotter>? = null

    private val service: PilotAccessibilityService? get() = PilotAccessibilityService.current

    private fun activeVirtualDisplay(): VirtualDisplayController? =
        museApp.virtualDisplay.takeIf { museApp.prefs.backgroundDisplay.value && it.isActive }

    private fun targetDisplayId(): Int = activeVirtualDisplay()?.activeDisplayId?.value ?: Display.DEFAULT_DISPLAY

    private fun windowsFor(s: AccessibilityService, displayId: Int): List<AccessibilityWindowInfo> =
        if (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { s.windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
        } else {
            runCatching { s.windows }.getOrDefault(emptyList())
        }

    private fun textEntry(s: AccessibilityService): TextEntry =
        TextEntry(s, targetDisplayId(), activeVirtualDisplay())

    override fun readiness() = Readiness(
        accessibility = service != null,
        sdkInt = Build.VERSION.SDK_INT,
        screenshotSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || activeVirtualDisplay() != null,
        imeAccess = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || activeVirtualDisplay() != null,
    )

    override fun lastEventMs() = service?.lastEventMs ?: 0L
    override fun displaySizeDp(): Point = display.sizeDp()

    override fun activePackage(): String? {
        val s = service ?: return null
        val displayId = targetDisplayId()
        if (displayId == Display.DEFAULT_DISPLAY) return s.rootInActiveWindow?.packageName?.toString()
        return windowsFor(s, displayId)
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedByDescending { it.layer }
            .firstNotNullOfOrNull { it.root?.packageName?.toString() }
    }

    override fun visiblePackages(): Set<String> {
        val s = service ?: return emptySet()
        val displayId = targetDisplayId()
        val windows = windowsFor(s, displayId)
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .mapNotNull { it.root?.packageName?.toString() }
        return windows.toSet() + setOfNotNull(activePackage())
    }

    override suspend fun snapshot(): ScreenSnapshot? = withContext(Dispatchers.Default) {
        val s = service ?: return@withContext null
        val displayId = targetDisplayId()
        runCatching { ScreenTreeReader(s, display, displayId).read() }.getOrNull()
    }

    override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val node = target?.ref as? AccessibilityNodeInfo
            val xPx = display.toPx(x)
            val yPx = display.toPx(y)
            if (node != null && kind !is TapKind.Double) {
                val action = if (kind is TapKind.Long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                clickableAncestor(node, xPx.toInt(), yPx.toInt(), action)?.let {
                    if (it.performAction(action)) return "click_action"
                }
            }
            val holdMs = (kind as? TapKind.Long)?.ms?.toLong() ?: TAP_MS
            val secondGap = if (kind is TapKind.Double) DOUBLE_GAP_MS else 0L
            return withContext(Dispatchers.IO) {
                if (vd.tap(xPx, yPx, holdMs, secondGap)) "virtual_gesture" else null
            }
        }
        val s = service ?: return null
        return GestureDriver(s, display).tap(x, y, kind, target?.ref as? AccessibilityNodeInfo)
    }

    override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            return withContext(Dispatchers.IO) {
                vd.swipe(display.toPx(fromX), display.toPx(fromY), display.toPx(toX), display.toPx(toY), durationMs)
            }
        }
        val s = service ?: return false
        return GestureDriver(s, display).swipe(fromX, fromY, toX, toY, durationMs)
    }

    override suspend fun global(action: GlobalAction): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val keyCode = GlobalKeys.virtualKeyCode(action) ?: return false
            return withContext(Dispatchers.IO) { vd.keyEvent(keyCode) }
        }
        return service?.performGlobalAction(GlobalKeys.id(action) ?: return false) == true
    }

    override suspend fun scroll(forward: Boolean): Boolean = withContext(Dispatchers.Default) {
        val s = service ?: return@withContext false
        val node = verticalScrollable(s, targetDisplayId()) ?: return@withContext false
        val direct = if (forward) AccessibilityAction.ACTION_SCROLL_DOWN else AccessibilityAction.ACTION_SCROLL_UP
        if (node.actionList.any { it.id == direct.id }) return@withContext node.performAction(direct.id)
        node.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    override suspend fun launcherApps(): List<LauncherApp> = withContext(Dispatchers.Default) { launcher.apps() }

    override suspend fun launch(app: LauncherApp): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val component = launcher.componentName(app)
            return withContext(Dispatchers.IO) { vd.launchApp(app.packageName, component) }
        }
        return AppLauncher(service ?: return false).launch(app)
    }

    override fun homePackages(): Set<String> = launcher.homePackages()

    override suspend fun screenshot(maxSide: Int, quality: Double): Screenshot {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val jpeg = withContext(Dispatchers.IO) { vd.captureJpeg(maxSide, quality) }
            if (jpeg != null && jpeg.isNotEmpty()) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
                val w = if (opts.outWidth > 0) opts.outWidth else vd.widthPx
                val h = if (opts.outHeight > 0) opts.outHeight else vd.heightPx
                return Screenshot.Jpeg(jpeg, w, h)
            }
            val s = service ?: return Screenshot.Unavailable("virtual_capture_failed")
            val shooter = screenshotter?.takeIf { it.first === s }?.second ?: Screenshotter(s).also { screenshotter = s to it }
            return shooter.jpeg(maxSide, quality, targetDisplayId())
        }
        val s = service ?: return Screenshot.Unavailable("accessibility_off")
        val shooter = screenshotter?.takeIf { it.first === s }?.second ?: Screenshotter(s).also { screenshotter = s to it }
        return shooter.jpeg(maxSide, quality)
    }

    override suspend fun focusedField(): TextField? = service?.let { textEntry(it).focused() }
    override suspend fun reread(field: TextField): TextField? = service?.let { textEntry(it).reread(field) }
    override suspend fun setText(field: TextField, value: String, caret: Int) = service?.let { textEntry(it).setText(field, value, caret) } == true
    override suspend fun paste(field: TextField, text: String, replaceAll: Boolean) = service?.let { textEntry(it).paste(field, text, replaceAll) } == true
    override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean) = withContext(Dispatchers.IO) {
        service?.let { textEntry(it).imeCommit(field, text, replaceAll) } == true
    }

    override suspend fun enter(field: TextField): String? = withContext(Dispatchers.IO) {
        service?.let { textEntry(it).enter(field) }
    }

    override suspend fun key(action: KeyAction, field: TextField?): String? = withContext(Dispatchers.IO) {
        val s = service ?: return@withContext null
        GlobalKeys.press(s, textEntry(s), action, field, activeVirtualDisplay())
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo, x: Int, y: Int, action: Int): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth++ < MAX_DEPTH) {
            if (current.actionList.any { it.id == action }) {
                val box = Rect().also(current::getBoundsInScreen)
                return if (box.contains(x, y)) current else null
            }
            current = current.parent
        }
        return null
    }

    private fun verticalScrollable(s: AccessibilityService, displayId: Int): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val candidates = mutableListOf<ScrollPick.Candidate>()
        fun walk(node: AccessibilityNodeInfo, budget: IntArray) {
            if (budget[0]-- <= 0) return
            if (node.isScrollable && node.isVisibleToUser) {
                val r = Rect().also(node::getBoundsInScreen)
                nodes += node
                candidates += ScrollPick.Candidate(r.width() * r.height(), sideways(node), upDown(node))
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, budget) }
        }
        val root = if (displayId == Display.DEFAULT_DISPLAY) {
            s.rootInActiveWindow
        } else {
            windowsFor(s, displayId)
                .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .maxByOrNull { it.layer }
                ?.root
        }
        root?.let { walk(it, intArrayOf(4_000)) }
        return ScrollPick.vertical(candidates)?.let(nodes::get)
    }

    private fun upDown(node: AccessibilityNodeInfo): Boolean {
        val ids = node.actionList.map { it.id }
        val paging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listOf(AccessibilityAction.ACTION_PAGE_UP.id, AccessibilityAction.ACTION_PAGE_DOWN.id)
        } else {
            emptyList()
        }
        return (listOf(AccessibilityAction.ACTION_SCROLL_UP.id, AccessibilityAction.ACTION_SCROLL_DOWN.id) + paging).any { it in ids }
    }

    private fun sideways(node: AccessibilityNodeInfo): Boolean {
        val ids = node.actionList.map { it.id }
        val paging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listOf(AccessibilityAction.ACTION_PAGE_LEFT.id, AccessibilityAction.ACTION_PAGE_RIGHT.id)
        } else {
            emptyList()
        }
        val oneRow = node.collectionInfo?.let { it.rowCount == 1 && it.columnCount > 1 } == true
        return oneRow || (listOf(AccessibilityAction.ACTION_SCROLL_LEFT.id, AccessibilityAction.ACTION_SCROLL_RIGHT.id) + paging).any { it in ids }
    }

    private companion object {
        const val TAP_MS = 50L
        const val DOUBLE_GAP_MS = 100L
        const val MAX_DEPTH = 12
    }
}
