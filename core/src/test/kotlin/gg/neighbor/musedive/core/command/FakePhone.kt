// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

/** Virtual time: sleeping moves the clock forward at once. */
class FakeClock(var now: Long = 1_000) : Clock {
    override fun nowMs() = now
    override suspend fun sleep(ms: Long) {
        now += ms.coerceAtLeast(1)
    }
}

/**
 * A phone in memory: a screen of items per app, a focused field, and actions that change them. Every change is
 * stamped as an accessibility event at the current virtual time.
 */
class FakePhone(val clock: FakeClock) : PhoneActions {
    var accessibility = true
    var imeAccess = true
    var items = mutableListOf<ScreenItem>()
    var pkg: String? = "com.example.app"
    var lastEvent = 0L
    var field: TextField? = null
    var onTap: (Double, Double) -> Unit = { _, _ -> }
    var taps = mutableListOf<Pair<Double, Double>>()
    var globals = mutableListOf<GlobalAction>()
    var setTextWorks = true
    var pasteWorks = true
    /** What a field does to set_text (e.g. a phone-number field that formats its input). */
    var transform: (String) -> String = { it }
    var apps = listOf(LauncherApp("Settings", "com.android.settings"), LauncherApp("Chrome", "com.android.chrome"))
    var launched = mutableListOf<String>()
    var enterSent = 0
    var shot: Screenshot = Screenshot.Jpeg(byteArrayOf(1, 2, 3), 320, 640)
    /** When set, screenshots depend on the size and quality asked for; every request is noted in [shotsAsked]. */
    var shooter: ((maxSide: Int, quality: Double) -> Screenshot)? = null
    val shotsAsked = mutableListOf<Pair<Int, Double>>()
    /** Packages of every visible window; the active one by default. */
    var visible: Set<String>? = null
    /** Optional simulated hidden virtual display for dual-display unit tests. */
    var backgroundActive = false
    var backgroundTrusted = true
    var backgroundDisplayId = 2
    var backgroundPkg: String? = "com.android.settings"
    var backgroundItems = mutableListOf<ScreenItem>()
    var backgroundVisible: Set<String>? = null
    private var selectedTarget: DisplayTarget = DisplayTarget.AUTO

    private fun onBackground(): Boolean = when (selectedTarget) {
        DisplayTarget.FRONT -> false
        DisplayTarget.BACKGROUND, DisplayTarget.AUTO -> backgroundActive
    }

    override fun selectDisplay(target: DisplayTarget): DisplaySelection = when (target) {
        DisplayTarget.FRONT -> {
            selectedTarget = DisplayTarget.FRONT
            DisplaySelection.Selected("front", 0, isBackground = false, trusted = true)
        }
        DisplayTarget.BACKGROUND -> if (!backgroundActive) {
            DisplaySelection.Unavailable("background_display_unavailable", "Background display is turned off in MuseDive.")
        } else {
            selectedTarget = DisplayTarget.BACKGROUND
            DisplaySelection.Selected("background", backgroundDisplayId, isBackground = true, trusted = backgroundTrusted)
        }
        DisplayTarget.AUTO -> {
            selectedTarget = DisplayTarget.AUTO
            currentDisplay()
        }
    }

    override fun currentDisplay(): DisplaySelection.Selected = if (onBackground()) {
        DisplaySelection.Selected("background", backgroundDisplayId, isBackground = true, trusted = backgroundTrusted)
    } else {
        DisplaySelection.Selected("front", 0, isBackground = false, trusted = true)
    }

    override fun displaysInfo(): DisplaysInfo = DisplaysInfo(
        front = DisplayEndpoint("front", accessibility, 0, 411, 914, pkg, if (accessibility) "active" else "off", true),
        background = DisplayEndpoint(
            name = "background",
            available = backgroundActive,
            displayId = if (backgroundActive) backgroundDisplayId else null,
            widthDp = if (backgroundActive) 360 else null,
            heightDp = if (backgroundActive) 640 else null,
            activePackage = if (backgroundActive) backgroundPkg else null,
            state = when {
                !backgroundActive -> "off"
                backgroundTrusted -> "active"
                else -> "active_compat"
            },
            trusted = backgroundActive && backgroundTrusted,
        ),
    )

    fun show(vararg texts: Pair<String, Pair<Double, Double>>) {
        items = texts.map { (t, c) -> ScreenItem(t, c.first - 40, c.second - 10, c.first + 40, c.second + 10) }.toMutableList()
        changed()
    }

    fun showBackground(vararg texts: Pair<String, Pair<Double, Double>>) {
        backgroundItems = texts.map { (t, c) -> ScreenItem(t, c.first - 40, c.second - 10, c.first + 40, c.second + 10) }.toMutableList()
        changed()
    }

    fun changed() {
        lastEvent = clock.now
    }

    override fun readiness() = Readiness(accessibility, 35, true, imeAccess)
    override fun lastEventMs() = lastEvent
    override fun displaySizeDp() = if (onBackground()) Point(360.0, 640.0) else Point(411.0, 914.0)
    override fun activePackage() = if (onBackground()) backgroundPkg else pkg
    override fun visiblePackages() = if (onBackground()) (backgroundVisible ?: setOfNotNull(backgroundPkg)) else (visible ?: setOfNotNull(pkg))
    override suspend fun snapshot(): ScreenSnapshot {
        val sz = displaySizeDp()
        val snapItems = if (onBackground()) backgroundItems.toList() else items.toList()
        return ScreenSnapshot(sz.x, sz.y, snapItems, activePackage(), field != null, visiblePackages())
    }

    override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String {
        taps += x to y
        onTap(x, y)
        return if (target != null) "click_action" else "gesture"
    }

    override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long): Boolean {
        items = items.map { it.copy(top = it.top - 100, bottom = it.bottom - 100) }.toMutableList()
        changed()
        return true
    }

    override suspend fun global(action: GlobalAction): Boolean {
        globals += action
        if (onBackground()) {
            if (!backgroundTrusted && (action == GlobalAction.HOME || action == GlobalAction.RECENTS)) return false
            if (action == GlobalAction.HOME) backgroundPkg = "com.android.launcher"
            return true
        }
        if (action == GlobalAction.HOME) {
            pkg = "com.android.launcher"
            show("Phone" to (50.0 to 800.0))
        } else if (action == GlobalAction.BACK) {
            show("Previous" to (200.0 to 100.0))
        }
        return true
    }

    override suspend fun scroll(forward: Boolean) = swipe(0.0, 0.0, 0.0, 0.0, 300)
    override suspend fun launcherApps() = apps
    override suspend fun launch(app: LauncherApp): Boolean {
        launched += app.packageName
        if (onBackground()) {
            backgroundPkg = app.packageName
            showBackground(app.label to (180.0 to 60.0))
        } else {
            pkg = app.packageName
            show(app.label to (200.0 to 60.0))
        }
        return true
    }

    override fun homePackages() = setOf("com.android.launcher")
    override suspend fun screenshot(maxSide: Int, quality: Double): Screenshot {
        shotsAsked += maxSide to quality
        return shooter?.invoke(maxSide, quality) ?: shot
    }
    override suspend fun focusedField() = field
    override suspend fun reread(field: TextField) = this.field

    override suspend fun setText(field: TextField, value: String, caret: Int): Boolean {
        if (!setTextWorks) return false
        this.field = field.copy(text = transform(value), selectionStart = caret, selectionEnd = caret)
        changed()
        return true
    }

    override suspend fun paste(field: TextField, text: String, replaceAll: Boolean): Boolean {
        if (!pasteWorks) return false
        val edit = TextInsert.apply(field, text, replaceAll)
        this.field = field.copy(text = edit.value, selectionStart = edit.caret, selectionEnd = edit.caret)
        changed()
        return true
    }

    override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean) = paste(field, text, replaceAll)

    override suspend fun enter(field: TextField): String {
        enterSent++
        changed()
        return "ime_action"
    }

    override suspend fun key(action: KeyAction, field: TextField?): String? = when (action) {
        KeyAction.Backspace -> field?.let { f -> TextInsert.backspace(f)?.let { setText(f, it.value, it.caret); "set_text" } }
        else -> null
    }
}
