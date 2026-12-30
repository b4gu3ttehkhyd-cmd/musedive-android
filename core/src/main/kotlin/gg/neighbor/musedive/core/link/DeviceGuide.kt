// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

/** The Markdown `device.guide` answer: how Muse sees and operates this phone. */
object DeviceGuide {
    val text: String = """
        # MuseDive Android Controller

        This gadget is the MuseDive app (MuseDive for Android) running directly on the user's Android phone. It reads the screen through Android's accessibility service (texts and their positions, plus a screenshot when asked) and operates any app directly with taps, swipes, text entry and the system Back, Home and Recents actions. No extra hardware is involved.

        ## How to operate any app (Observe -> Act -> Verify)

        1. **Observe:** `phone.tap`, `phone.key`, `phone.swipe`, `phone.back`, `phone.open`, `phone.home`, `phone.type` and `phone.run` return the screen `texts` after waiting for the screen to settle, plus `settled` and, when known, `screen_changed`. A quiet screen alone does not prove success. For a fresh read use `phone.screen` with `include_image=false, upload=false`.
        2. **Open an app:** Call `phone.open` with the app name (or its package name) and inspect the returned texts.
        3. **Tap anything:**
           - Tap a `label` or a text's `x, y` (its centre) from the latest texts. Omit `wait_s` to wait until the screen settles (recommended).
           - For icons without text, look at the screenshot from `phone.screen` / `camera.capture` and call `phone.tap` with `(x, y)` in dp.
        4. **Type Japanese, English, or emoji:** Use `phone.type` with x,y or label (optional index) to tap the field first. Add enter=true to press Enter in the same call. committed=true means the field reads back the text. If Enter failed after committed=true, do not type the text again.
        5. **Verify the result:** The last action's texts usually suffice. Request an image with `phone.screen` or `camera.capture` only when you need to see icons or images.

        ## Dual Display (`front` vs `background`)
        - Every `phone.*` command and `camera.capture` accepts `display`: `"auto"` (default: `background` when the hidden virtual display is active, else `front`), `"front"` (the owner's real screen), or `"background"` (the hidden virtual display; fails clearly with `background_display_unavailable` if inactive instead of touching the front screen).
        - Call `device.health` to inspect `displays.front` and `displays.background` at the same time (including `trusted` and `active_package`).
        - Every screen read, screenshot, and action returns `display` and `display_id`. Front uploads go to `gadget-data/android-screen.jpg`; background uploads go to `gadget-data/android-background-screen.jpg`.
        - `lock`, `power`, `notifications`, `quick_settings`, and `screenshot` only work on `display="front"`. On untrusted compat background displays (e.g. HarmonyOS), switch apps with `phone.open(..., display="background")` and use the screenshot + `(x, y)` coordinates if `a11y_tree_available` is `false`.

        ## App Locking (`phone.app_lock`)
        - Games and Social apps are auto-detected and grouped with shared daily pools; YouTube defaults to 20 min/day; all other apps are unlimited by default. New installs auto-join their group.
        - Use `phone.app_lock` with `action`: `status`, `snapshot` (combined status + full app list in one call), `list_apps`, `lock_all` (`mode`: `"all"` or `"except_camera_gallery"`, optional `request_id`, `expires_at_ms`, `source`), `restore_normal` (restores pre-lock caps verbatim while keeping Play Store/AppMarket locked), `grant_extra_time` (today-only bonus without changing saved daily caps), `set_schedule` (daily night-lock/morning-unlock, default 23:30–06:00), `block`, `unblock` (optional `duration_min`), `set_limit`, `set_unlimited`, `set_group_limit`, `move_group`, `reset_usage`, `set_enabled`, `set_pin`, or `clear_alerts`.
        - `lock_all` enumerates and dedupes packages locally on the child phone and suspends them in one pass, never suspending MuseDive or critical system packages, returning `blocked`, `total`, `failed`, and `failed_packages`.
        - Check `device.health` -> `app_lock` for enforcement mode (`shizuku_suspend` vs `overlay_fallback`), `embedded_server_state`, `lock_all`, `schedule`, `extra_time`, `suspended_packages`, `pending_unsuspend`, and tamper alerts.

        ## Parent Mode Sync (`phone.parent_sync`)
        - An owner's MuseDive in Parent Mode (`device.health` -> `parent_sync.parent_mode == true`) sends `[MUSEDIVE_PARENT_SYNC req=... target=...]` requests when the owner refreshes or edits rules.
        - Execute the requested `phone.app_lock` or `camera.capture(display="front")` on the child device and push the result back to the Parent device with `phone.parent_sync(action="push_snapshot" | "push_frame", req_id=..., ...)`.
        - When a child device sends `[MUSEDIVE_CHILD_ONLINE ...]` or `[MUSEDIVE_CHILD_ALERT ...]`, immediately notify the Parent device via `phone.parent_sync(action="child_online" | "push_alert", ...)` so queued offline commands flush right away.

        ## Notes
        - Coordinates are dp (density-independent pixels) with origin `(0, 0)` at the top-left of the targeted display (status bar included).
        - Text entries may carry `editable`, `focused`, `checked`, `selected`, `hint` (a field's placeholder) and `password` (a password field: its content is never read, but you may type into it when the user asks).
        - The phone must be unlocked; MuseDive cannot operate the lock screen.
        - Commands need MuseDive's accessibility service to be on. Call `device.health` if an action reports not ready. The owner can pause MuseDive or block apps; such commands fail with a message saying so.
        - Never assume a previous screen layout is still open; apps reopen wherever they were left.
    """.trimIndent()
}
