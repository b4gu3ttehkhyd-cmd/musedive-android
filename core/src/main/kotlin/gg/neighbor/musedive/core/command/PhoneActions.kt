// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

/** Time for commands; tests use a virtual one. Milliseconds on a monotonic clock. */
interface Clock {
    fun nowMs(): Long
    suspend fun sleep(ms: Long)
}

/** What the phone can do right now, for `device.health` and the not-ready guard. */
data class Readiness(
    val accessibility: Boolean,
    val sdkInt: Int,
    val screenshotSupported: Boolean,
    val imeAccess: Boolean,
)

enum class GlobalAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, POWER_DIALOG, LOCK_SCREEN, TAKE_SCREENSHOT }

sealed class TapKind {
    data object Single : TapKind()
    data object Double : TapKind()
    data class Long(val ms: Int) : TapKind()
}

/** An installed app as its launcher icon shows it. */
data class LauncherApp(val label: String, val packageName: String)

sealed class Screenshot {
    class Jpeg(val bytes: ByteArray, val width: Int, val height: Int) : Screenshot()
    /** [reason]: `api_level`, `secure_window`, `rate_limited`, `failed`. */
    data class Unavailable(val reason: String) : Screenshot()
}

/** The field that has input focus. [text] is "" while it shows its hint; a selection of -1 means unknown. */
data class TextField(
    val text: String,
    val selectionStart: Int,
    val selectionEnd: Int,
    val password: Boolean = false,
    val ref: Any? = null,
)

/** Which display a command targets. */
enum class DisplayTarget(val wire: String) {
    AUTO("auto"),
    FRONT("front"),
    BACKGROUND("background");

    companion object {
        fun parse(raw: String?): DisplayTarget? = when (raw?.trim()?.lowercase()) {
            null, "", "auto" -> AUTO
            "front" -> FRONT
            "background" -> BACKGROUND
            else -> null
        }
    }
}

/** One display's live status for `device.health`. */
data class DisplayEndpoint(
    val name: String,
    val available: Boolean,
    val displayId: Int?,
    val widthDp: Int?,
    val heightDp: Int?,
    val activePackage: String? = null,
    val state: String = if (available) "active" else "off",
    val trusted: Boolean = true,
    val error: String? = null,
)

/** Simultaneous status of both front and background displays. */
data class DisplaysInfo(
    val front: DisplayEndpoint,
    val background: DisplayEndpoint,
)

/** Result of resolving a requested [DisplayTarget] for the current command. */
sealed class DisplaySelection {
    data class Selected(
        val name: String,
        val displayId: Int,
        val isBackground: Boolean,
        val trusted: Boolean = true,
    ) : DisplaySelection()

    data class Unavailable(val code: String, val message: String) : DisplaySelection()
}

/**
 * The Android side of every command, in dp. Implemented by the app over its accessibility service, and by fakes
 * in tests. Every call returns false or null instead of throwing when the phone cannot do it.
 */
interface PhoneActions {
    fun readiness(): Readiness

    /** Selects the display for the current serialized command; callers reset to AUTO in finally. */
    fun selectDisplay(target: DisplayTarget): DisplaySelection = when (target) {
        DisplayTarget.BACKGROUND -> DisplaySelection.Unavailable(
            "background_display_unavailable",
            "background display is not active",
        )
        DisplayTarget.AUTO, DisplayTarget.FRONT -> DisplaySelection.Selected(
            name = "front",
            displayId = 0,
            isBackground = false,
            trusted = true,
        )
    }

    /** The display selected for the running command. */
    fun currentDisplay(): DisplaySelection.Selected =
        DisplaySelection.Selected(name = "front", displayId = 0, isBackground = false, trusted = true)

    /** Simultaneous status of both front and background displays (safe to call outside command lock). */
    fun displaysInfo(): DisplaysInfo {
        val size = displaySizeDp()
        return DisplaysInfo(
            front = DisplayEndpoint(
                name = "front",
                available = readiness().accessibility,
                displayId = 0,
                widthDp = size.x.toInt(),
                heightDp = size.y.toInt(),
                activePackage = activePackage(),
            ),
            background = DisplayEndpoint(
                name = "background",
                available = false,
                displayId = null,
                widthDp = null,
                heightDp = null,
                state = "off",
                trusted = false,
            ),
        )
    }

    /** Optional child app-lock engine for `phone.app_lock` and `device.health`. */
    fun appLock(): AppLockActions? = null

    /** Optional parent-mode sync receiver for `phone.parent_sync` and `device.health`. */
    fun parentSync(): ParentSyncActions? = null

    /** Monotonic time of the latest window, content or scroll event: the settle wait watches it. */
    fun lastEventMs(): Long

    /** The whole display in dp, without reading any window. */
    fun displaySizeDp(): Point

    /** The app of the active window, without reading its content. */
    fun activePackage(): String?

    /** The apps of every window on the screen (split screen, dialogs over an app), without reading their content. */
    fun visiblePackages(): Set<String>

    suspend fun snapshot(): ScreenSnapshot?

    /** Returns how the tap went out (`click_action` or `gesture`), or null when it could not be delivered. */
    suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String?

    suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long): Boolean

    suspend fun global(action: GlobalAction): Boolean

    /** Scrolls the largest scrollable view; false when there is none or it would not move. */
    suspend fun scroll(forward: Boolean): Boolean

    suspend fun launcherApps(): List<LauncherApp>

    suspend fun launch(app: LauncherApp): Boolean

    /** Packages of the default launcher (Home). */
    fun homePackages(): Set<String>

    suspend fun screenshot(maxSide: Int, quality: Double): Screenshot

    suspend fun focusedField(): TextField?

    /** The same field read again, or null when it went away. */
    suspend fun reread(field: TextField): TextField?

    suspend fun setText(field: TextField, value: String, caret: Int): Boolean

    suspend fun paste(field: TextField, text: String, replaceAll: Boolean): Boolean

    /** Through the accessibility input method (Android 13+). */
    suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean): Boolean

    /** Returns how Enter went out, or null when the field takes no Enter. */
    suspend fun enter(field: TextField): String?

    /** Returns how the key went out, or null when this phone cannot press it. */
    suspend fun key(action: KeyAction, field: TextField?): String?
}
