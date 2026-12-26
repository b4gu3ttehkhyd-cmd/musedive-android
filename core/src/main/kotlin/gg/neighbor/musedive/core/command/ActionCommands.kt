// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import gg.neighbor.musedive.core.command.ActionResults.Companion.fail
import gg.neighbor.musedive.core.link.LinkResult
import gg.neighbor.musedive.core.plan.RunReport
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive

/** `phone.tap`, `phone.key`, `phone.swipe`, `phone.back`, `phone.home` and `phone.open` (DESIGN.md 6.2). */
internal class ActionCommands(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val results: ActionResults,
    private val owner: () -> OwnerPolicy,
) {
    /** With [focus], only taps and waits for quiet: `phone.type` reads the field next. */
    suspend fun tap(p: Params, focus: Boolean = false): JsonObject {
        val snap = results.readable() ?: return fail("could not read screen for label")
        var target: ScreenItem? = null
        val raw: Point = p.label()?.let { label ->
            val found = ScreenText.matches(snap.items, label)
            val index = (p.int("index") ?: 0).coerceAtLeast(0)
            val hit = found.getOrNull(index) ?: return fail("label not found on screen: $label")
            target = hit
            Point(hit.centerX, hit.centerY)
        } ?: run {
            val x = p.number("x")
            val y = p.number("y")
            if (x == null || y == null) return fail("phone.tap requires x and y, or label")
            Point(x, y)
        }
        val goal = SwipeGeometry.clamp(raw, snap.width, snap.height)
        val longMs = p.int("long_press_ms")
        val kind = when {
            longMs != null && longMs >= 100 -> TapKind.Long(longMs.coerceAtMost(2000))
            p.flag("double") == true -> TapKind.Double
            else -> TapKind.Single
        }
        val fixedMs = p.number("wait_s")?.coerceIn(0.1, 5.0)?.let { (it * 1000).toLong() }
        val before = TreeSignature.of(snap)
        val start = clock.nowMs()
        val via = phone.tap(goal.x, goal.y, kind, target) ?: return fail("tap failed: the touch could not be delivered")
        val fields = mapOf(
            "tapped_x" to JsonPrimitive(goal.x.roundToInt()),
            "tapped_y" to JsonPrimitive(goal.y.roundToInt()),
            "confirmed_pointer" to JsonPrimitive(true),
            "width" to JsonPrimitive(snap.width.roundToInt()),
            "height" to JsonPrimitive(snap.height.roundToInt()),
            "via" to JsonPrimitive(via),
        )
        if (focus) {
            Settle.waitForQuiet(phone, clock, start)
            return LinkResult.ok(JsonObject(fields))
        }
        return results.finish(start, before, fields, fixedMs)
    }

    suspend fun key(p: Params): JsonObject {
        val name = p.string("key")?.trim()?.ifEmpty { null }
            ?: return fail("phone.key requires a valid key name (e.g. enter, backspace, back, ctrl+v)")
        val action = KeyMap.resolve(name) ?: return fail(KeyMap.unsupportedMessage(name))
        val disp = phone.currentDisplay()
        if (action is KeyAction.Global && disp.isBackground) {
            when (action.action) {
                GlobalAction.LOCK_SCREEN,
                GlobalAction.POWER_DIALOG,
                GlobalAction.NOTIFICATIONS,
                GlobalAction.QUICK_SETTINGS,
                GlobalAction.TAKE_SCREENSHOT,
                -> return fail(
                    "front_display_only: $name only works on display=\"front\"",
                    mapOf("code" to JsonPrimitive("front_display_only"), "display" to JsonPrimitive("background")),
                )
                GlobalAction.HOME, GlobalAction.RECENTS -> if (!disp.trusted) {
                    return fail(
                        "unsupported_on_background_display: $name is not supported on an untrusted background display; use phone.open with display=\"background\" or target display=\"front\"",
                        mapOf("code" to JsonPrimitive("unsupported_on_background_display"), "display" to JsonPrimitive("background")),
                    )
                }
                GlobalAction.BACK -> Unit
            }
        }
        val before = results.signature()
        val start = clock.nowMs()
        val via = when (action) {
            is KeyAction.Global -> if (phone.global(action.action)) {
                if (disp.isBackground) "virtual_key" else "global_action"
            } else {
                null
            }
            KeyAction.Enter -> phone.focusedField()?.let { phone.enter(it) }
            else -> phone.key(action, phone.focusedField())
        } ?: return fail("key failed: $name is not available on this screen (is a text field focused?)")
        return results.finish(start, before, mapOf("key" to JsonPrimitive(name), "via" to JsonPrimitive(via)))
    }

    suspend fun swipe(p: Params): JsonObject {
        val size = phone.displaySizeDp()
        val stroke = p.string("direction")?.let { dir ->
            SwipeGeometry.direction(dir, size.x, size.y) ?: return fail("unknown direction: $dir (use down, up, left, right)")
        } ?: run {
            val fx = p.number("from_x")
            val fy = p.number("from_y")
            val tx = p.number("to_x")
            val ty = p.number("to_y")
            if (fx == null || fy == null || tx == null || ty == null) {
                return fail("phone.swipe requires direction or from_x/from_y/to_x/to_y")
            }
            SwipeGeometry.clamp(Point(fx, fy), size.x, size.y) to SwipeGeometry.clamp(Point(tx, ty), size.x, size.y)
        }
        val before = results.signature()
        val start = clock.nowMs()
        val (from, to) = stroke
        if (!phone.swipe(from.x, from.y, to.x, to.y, SwipeGeometry.durationMs(p.int("speed")))) {
            return fail("swipe failed: the gesture could not be delivered")
        }
        return results.finish(start, before)
    }

    suspend fun back(): JsonObject {
        val before = results.signature()
        val start = clock.nowMs()
        if (!phone.global(GlobalAction.BACK)) return fail("back failed: Android refused the Back action")
        return results.finish(start, before)
    }

    suspend fun home(): JsonObject {
        val disp = phone.currentDisplay()
        if (disp.isBackground && !disp.trusted) {
            return fail(
                "background_home_unsupported: untrusted background display has no secondary launcher; use phone.open with display=\"background\" or target display=\"front\"",
                mapOf("code" to JsonPrimitive("background_home_unsupported"), "display" to JsonPrimitive("background")),
            )
        }
        val before = results.signature()
        val start = clock.nowMs()
        val pressed = phone.global(GlobalAction.HOME)
        val reached = pressed && waitUntil(HOME_WAIT_MS) {
            val pkg = phone.activePackage()
            pkg in phone.homePackages() || (disp.isBackground && pkg == null)
        }
        val report = if (reached) {
            RunReport(RunReport.Outcome.VERIFIED, RunReport.Reason.OK)
        } else {
            RunReport(RunReport.Outcome.NOT_VERIFIED, if (pressed) RunReport.Reason.HOME_NOT_REACHED else RunReport.Reason.INPUT_FAILED, 0)
        }
        val fields = mapOf("outcome" to JsonPrimitive(report.outcome.wire), "reason" to JsonPrimitive(report.reason.wire))
        return results.finish(start, before, fields, verified = reached, error = report.failureText(1))
    }

    suspend fun open(p: Params): JsonObject {
        val name = p.string("name")?.trim()?.ifEmpty { null } ?: return fail("phone.open requires app name")
        val app = when (val match = AppMatcher.match(phone.launcherApps(), name)) {
            is AppMatcher.Result.Found -> match.app
            is AppMatcher.Result.NotFound -> return fail(notFound(name, match.closest))
        }
        if (app.packageName in owner().blockedPackages) return fail(BLOCKED)
        val before = results.signature()
        val start = clock.nowMs()
        if (!phone.launch(app) || !waitUntil(OPEN_WAIT_MS) { phone.activePackage() == app.packageName }) {
            return fail("could not open $name: appNotOpened")
        }
        val fields = mapOf<String, JsonElement>(
            "opened" to JsonPrimitive(app.label),
            "package" to JsonPrimitive(app.packageName),
            "outcome" to JsonPrimitive("verified"),
            "reason" to JsonPrimitive("ok"),
        )
        return results.finish(start, before, fields, verified = true)
    }

    private suspend fun waitUntil(ms: Long, test: () -> Boolean): Boolean {
        val until = clock.nowMs() + ms
        while (!test()) {
            if (clock.nowMs() >= until) return false
            clock.sleep(POLL_MS)
        }
        return true
    }

    companion object {
        const val BLOCKED = "blocked by the owner's settings"
        const val HOME_WAIT_MS = 3_000L
        /** An app's first window can take several seconds on a cold start of a slow phone. */
        const val OPEN_WAIT_MS = 8_000L
        const val POLL_MS = 100L

        /** Muse tends to ask for system apps by their English name, which a Japanese phone does not show. */
        fun notFound(name: String, closest: List<String>): String {
            val base = "could not open $name: appNotFound"
            val similar = if (closest.isEmpty()) "" else ". Similar app names on this phone: ${closest.joinToString(", ")}"
            val hint = if (name.all { it.code < 0x80 }) {
                ". Use the name shown under the app's icon on this phone, or its package name; system apps may carry a " +
                    "translated name (設定 for Settings)."
            } else {
                ""
            }
            return base + similar + hint
        }

        fun isOk(result: JsonObject) = result["ok"]?.jsonPrimitive?.boolean == true
    }
}
