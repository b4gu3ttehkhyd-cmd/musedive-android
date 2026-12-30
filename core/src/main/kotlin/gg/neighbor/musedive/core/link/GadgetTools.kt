// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The tools this phone registers with Muse (`commands_v2`). Names, parameter names, types and timeouts are those
 * of MuseDive for iPhone, so instructions written for the iPhone keep working; descriptions say how Android does it.
 */
object GadgetTools {
    const val SCREEN_UPLOAD_PATH = "gadget-data/android-screen.jpg"
    const val BACKGROUND_SCREEN_UPLOAD_PATH = "gadget-data/android-background-screen.jpg"

    private const val DISPLAY_DESC =
        "Target display: auto (default: background when virtual display is active, else front), front (real screen), or background (hidden virtual display; fails if inactive)."

    private const val RESULT =
        " Waits for the screen to settle. Returns display, display_id, screen texts, settled and, when known, screen_changed."

    val commands: JsonObject = buildJsonObject {
        tool("camera.capture", "Get a JPEG of the screen for icons or images, without reading texts. Needs Android 11 or later.", 30000,
            optional = {
                param("quality", "number", "JPEG quality 0.3-0.85 (default 0.65).")
                param("display", "string", DISPLAY_DESC)
            })
        tool("phone.screen",
            "Read the screen size in dp and its texts from the accessibility tree: x, y is each text's centre to tap, w, h its size; " +
                "entries may add editable, focused, checked, selected, hint or password. Use include_image=false, upload=false for text. " +
                "Only request a JPEG for icons or images.", 30000,
            optional = {
                param("include_image", "boolean", "Include jpeg-base64 in payload (default true). Android 11 or later; otherwise image_unavailable says why.")
                param("upload", "boolean", "Also upload JPEG to $SCREEN_UPLOAD_PATH (front) or $BACKGROUND_SCREEN_UPLOAD_PATH (background) (default true).")
                param("display", "string", DISPLAY_DESC)
            })
        tool("phone.tap", "Tap a point (x, y) in dp or an exact or partial screen text label.$RESULT", 45000,
            optional = {
                param("x", "number", "Horizontal coordinate in dp (0..width, e.g. 0..411).")
                param("y", "number", "Vertical coordinate in dp (0..height, e.g. 0..914).")
                param("label", "string", "Visible text label to locate and tap instead of x,y.")
                param("index", "integer", "0-based match index when multiple labels match (default 0).")
                param("double", "boolean", "Double-tap instead of single tap (default false).")
                param("long_press_ms", "integer", "Long-press duration in ms (100..2000).")
                param("wait_s", "number", "Fixed delay in seconds (0.1-5); omit to wait until the screen settles (recommended).")
                param("display", "string", DISPLAY_DESC)
            })
        tool("phone.type",
            "Type in the focused field, or give x,y or label with optional index to tap the field first. Use enter=true to type and " +
                "press Enter in one call. Japanese, emoji and newlines go in one step. Returns method, committed (true when the field " +
                "reads back the text), tapped_x and tapped_y when tapped, and enter_sent when Enter was asked. Failures include " +
                "payload.stage (focus, insert, verify or enter). If committed is false, check the field before retrying; if Enter " +
                "failed after committed=true, do not type the text again.$RESULT", 60000,
            required = { param("text", "string", "Exact UTF-8 text to enter (supports Japanese, Kanji, English, spaces, emoji, newlines).") },
            optional = {
                param("x", "number", "Field x in dp, paired with y.")
                param("y", "number", "Field y in dp, paired with x.")
                param("label", "string", "Tap this screen text label before typing.")
                param("index", "number", "Zero-based label match (default 0).")
                param("enter", "boolean", "Press Enter/Return after entering text (default false).")
                param("clear", "boolean", "Replace the field's existing text instead of adding to it (default false).")
                param("refocus", "boolean", "Accepted for iPhone compatibility; ignored on Android.")
                param("method", "string",
                    "auto (default) tries set_text, then paste, then ime until the text is verified (on background display, avoids clipboard paste in auto mode). Explicit options are set_text, " +
                        "paste and ime (Android 13 or later). iPhone names map: keyboard_ext to set_text, clipboard_hop to paste, hid and romaji to ime.")
                param("display", "string", DISPLAY_DESC)
            })
        tool("phone.key", "Press a key or shortcut (e.g. enter, backspace, back, home, recents, notifications, ctrl+a, ctrl+v).$RESULT", 15000,
            required = { param("key", "string", "Key name or modifier combo joined by +.") },
            optional = { param("display", "string", DISPLAY_DESC) })
        tool("phone.swipe", "Swipe by direction or from (from_x, from_y) to (to_x, to_y) in dp.$RESULT", 30000,
            optional = {
                param("direction", "string", "Scroll/swipe direction: down, up, left, right.")
                param("from_x", "number", "Start x in dp.")
                param("from_y", "number", "Start y in dp.")
                param("to_x", "number", "End x in dp.")
                param("to_y", "number", "End y in dp.")
                param("speed", "integer", "Gesture speed 1..40 (default 12).")
                param("display", "string", DISPLAY_DESC)
            })
        tool("phone.open", "Open an installed app by its launcher name or package name.$RESULT", 45000,
            required = {
                param("name", "string",
                    "App name as shown under its icon on this phone, or its package name (e.g. com.android.settings). " +
                        "System apps follow the phone's language (設定 for Settings).")
            },
            optional = { param("display", "string", DISPLAY_DESC) })
        tool("phone.home", "Go to the Home screen.$RESULT", 30000,
            optional = { param("display", "string", DISPLAY_DESC) })
        tool("phone.back", "Press Android Back.$RESULT", 20000,
            optional = { param("display", "string", DISPLAY_DESC) })
        tool("phone.run",
            "Start with ADVPILOT 1, then up to 16 steps, then END. Separate by newlines or semicolons. HOME, OPEN name, TAP exact " +
                "text label only, SEE label, BACK, SCROLL UP or DOWN, WAIT 0.2-5, TYPE text, ENTER. Use | for alternate names or " +
                "labels. Verify the last action with SEE. Returns final screen texts and settled.", 120000,
            required = { param("plan", "string", "ADVPILOT 1 plan text.") },
            optional = { param("display", "string", DISPLAY_DESC) })
        tool("phone.app_lock",
            "Inspect or manage app locking, one-pass lock_all (all / except_camera_gallery) & restore_normal, night-lock/morning-unlock schedule, today-only extra time, Games/Social shared daily limits, per-app rules, Owner PIN, and tamper alerts.",
            45000,
            required = {
                param("action", "string", "One of: status, snapshot, list_apps, lock_all, restore_normal, grant_extra_time, set_schedule, block, unblock, set_limit, set_unlimited, set_group_limit, move_group, reset_usage, set_enabled, set_pin, set_hide_recents, clear_alerts.")
            },
            optional = {
                param("package", "string", "Target app package name (e.g. com.google.android.youtube).")
                param("name", "string", "App launcher label when package is not given.")
                param("group", "string", "Group name: games, social, or ungrouped.")
                param("target", "string", "Target for grant_extra_time: group:games, group:social, or package name.")
                param("mode", "string", "Lock-all mode: all or except_camera_gallery.")
                param("request_id", "string", "Idempotency key for queued lock_all, restore_normal, or grant_extra_time commands.")
                param("expires_at_ms", "integer", "Optional epoch-ms expiry; expired commands are rejected instead of applied.")
                param("source", "string", "Command origin tag: manual, schedule, or queued.")
                param("night_lock_time", "string", "Daily night-lock time HH:mm local (default 23:30) for action=set_schedule.")
                param("morning_unlock_time", "string", "Daily morning-unlock time HH:mm local (default 06:00) for action=set_schedule.")
                param("days", "string", "Comma-separated ISO weekdays 1-7 for action=set_schedule (default 1,2,3,4,5,6,7).")
                param("minutes", "integer", "Daily limit in minutes (>= 0, or -1 for unlimited) or today-only bonus minutes for grant_extra_time.")
                param("duration_min", "integer", "Temporary unlock duration in minutes for action=unblock or grant_extra_time.")
                param("category", "string", "Filter for list_apps: games_social (default) or all.")
                param("all", "boolean", "Reset usage for all apps when action=reset_usage.")
                param("enabled", "boolean", "Enable/disable flag for set_enabled, set_hide_recents, or set_schedule.")
                param("pin", "string", "4-8 digit Owner PIN for action=set_pin.")
            })
        tool("phone.parent_sync",
            "Push child app-lock snapshots, front-screen JPEG frames, online presence heartbeats, or immediate tamper/server alerts to an owner's Parent Mode MuseDive device, or query Parent Mode status.",
            20000,
            required = {
                param("action", "string", "One of: status, push_snapshot, push_frame, push_alert, child_online.")
            },
            optional = {
                param("req_id", "string", "Correlation ID from a [MUSEDIVE_PARENT_SYNC req=...] request.")
                param("child_name", "string", "Display label of the child device.")
                param("status_json", "string", "JSON string (or object) from child phone.app_lock(action=\"snapshot\" or \"status\").")
                param("apps_json", "string", "Optional JSON string (or array) from child phone.app_lock(action=\"list_apps\", category=\"all\").")
                param("jpeg_base64", "string", "Base64 JPEG of the child's front screen for action=push_frame.")
                param("width", "integer", "Frame width in px for action=push_frame.")
                param("height", "integer", "Frame height in px for action=push_frame.")
                param("current_app", "string", "Child foreground package name for action=push_frame.")
                param("code", "string", "Alert code for action=push_alert (e.g. shizuku_server_died, settings_guard_triggered).")
                param("message", "string", "Alert message for action=push_alert.")
                param("epoch_ms", "integer", "Alert timestamp in epoch ms for action=push_alert.")
                param("last_seen_ms", "integer", "Child device last-seen timestamp in epoch ms for action=child_online.")
                param("battery_pct", "integer", "Child battery percentage 0-100 for action=child_online.")
                param("charging", "boolean", "Whether child device is charging for action=child_online.")
            })
        tool("device.health",
            "Report Android MuseDive status: accessibility service, screenshots, input method access, Muse link, live status for both front and background displays, app-lock/tamper alerts, and parent-mode sync state.", 15000)
        tool("device.guide", "Return the Markdown guide explaining how to see and operate any app on this Android phone.", 15000)
    }

    val names: Set<String> get() = commands.keys

    fun timeoutSeconds(command: String): Double? =
        commands[command]?.jsonObject?.get("timeout_ms")?.jsonPrimitive?.int?.let { it / 1000.0 }

    private fun JsonObjectBuilder.tool(
        name: String,
        description: String,
        timeoutMs: Int,
        required: JsonObjectBuilder.() -> Unit = {},
        optional: JsonObjectBuilder.() -> Unit = {},
    ) {
        put(name, buildJsonObject {
            put("description", JsonPrimitive(description))
            put("required", buildJsonObject(required))
            put("optional", buildJsonObject(optional))
            put("timeout_ms", JsonPrimitive(timeoutMs))
        })
    }

    private fun JsonObjectBuilder.param(name: String, type: String, description: String) {
        put(name, buildJsonObject {
            put("type", JsonPrimitive(type))
            put("description", JsonPrimitive(description))
        })
    }
}
