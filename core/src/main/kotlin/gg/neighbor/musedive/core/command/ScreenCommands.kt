// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import gg.neighbor.musedive.core.command.ActionResults.Companion.fail
import gg.neighbor.musedive.core.link.GadgetTools
import gg.neighbor.musedive.core.link.LinkResult
import java.util.Base64
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** `phone.screen`, `camera.capture` and `device.health`. */
internal class ScreenCommands(
    private val phone: PhoneActions,
    private val results: ActionResults,
    private val owner: () -> OwnerPolicy,
    private val museConnected: () -> Boolean,
    /** Stores a JPEG at the given VM path; returns its path there, or null. */
    private val upload: suspend (String, ByteArray) -> String?,
) {
    suspend fun screen(p: Params): JsonObject {
        val snap = results.readable() ?: return fail("could not read the screen")
        val disp = phone.currentDisplay()
        val payload = linkedMapOf<String, JsonElement>(
            "display" to JsonPrimitive(disp.name),
            "display_id" to JsonPrimitive(disp.displayId),
            "width" to JsonPrimitive(snap.width.roundToInt()),
            "height" to JsonPrimitive(snap.height.roundToInt()),
            "texts" to ScreenItems.toJson(snap.items),
        )
        if (disp.isBackground && !disp.trusted && snap.items.isEmpty()) {
            payload["a11y_tree_available"] = JsonPrimitive(false)
        }
        if (snap.keyboardVisible) payload["keyboard_visible"] = JsonPrimitive(true)
        val inline = p.flag("include_image") != false
        val toVm = p.flag("upload") != false
        val uploadPath = if (disp.isBackground) GadgetTools.BACKGROUND_SCREEN_UPLOAD_PATH else GadgetTools.SCREEN_UPLOAD_PATH
        if (inline || toVm) {
            when (val shot = shot(SCREEN_SIDE, SCREEN_QUALITY)) {
                is Screenshot.Jpeg -> {
                    if (inline) {
                        payload["format"] = JsonPrimitive("jpeg-base64")
                        payload["data_base64"] = JsonPrimitive(Base64.getEncoder().encodeToString(shot.bytes))
                    }
                    if (toVm) upload(uploadPath, shot.bytes)?.let { payload["vm_image_path"] = JsonPrimitive(it) }
                }
                is Screenshot.Unavailable -> payload["image_unavailable"] = JsonPrimitive(shot.reason)
            }
        }
        return LinkResult.ok(JsonObject(payload))
    }

    suspend fun capture(p: Params): JsonObject {
        val quality = p.number("quality")?.coerceIn(0.3, 0.85) ?: 0.65
        val disp = phone.currentDisplay()
        return when (val shot = fittedShot(quality)) {
            is Screenshot.Jpeg -> LinkResult.ok(JsonObject(mapOf(
                "display" to JsonPrimitive(disp.name),
                "display_id" to JsonPrimitive(disp.displayId),
                "format" to JsonPrimitive("jpeg-base64"),
                "data_base64" to JsonPrimitive(Base64.getEncoder().encodeToString(shot.bytes)),
                "width" to JsonPrimitive(shot.width),
                "height" to JsonPrimitive(shot.height),
            )))
            is Screenshot.Unavailable -> fail("camera.capture unavailable: ${shot.reason}")
        }
    }

    fun health(): JsonObject {
        val r = phone.readiness()
        val displays = phone.displaysInfo()
        val defaultDisp = if (displays.background.available) displays.background else displays.front
        val fallbackSize = phone.displaySizeDp()
        val paused = owner().paused
        val health = linkedMapOf<String, JsonElement>(
            "ready" to JsonPrimitive(r.accessibility && !paused),
            "platform" to JsonPrimitive("android"),
            "sdk_int" to JsonPrimitive(r.sdkInt),
            "accessibility_enabled" to JsonPrimitive(r.accessibility),
            "screen_sharing" to JsonPrimitive(r.accessibility),
            "screenshot_supported" to JsonPrimitive(r.screenshotSupported),
            "ime_access" to JsonPrimitive(r.imeAccess),
            "muse_connected" to JsonPrimitive(museConnected()),
            "paused" to JsonPrimitive(paused),
            "screen_width" to JsonPrimitive(defaultDisp.widthDp ?: fallbackSize.x.roundToInt()),
            "screen_height" to JsonPrimitive(defaultDisp.heightDp ?: fallbackSize.y.roundToInt()),
            "displays" to JsonObject(mapOf(
                "front" to endpointJson(displays.front),
                "background" to endpointJson(displays.background),
            )),
        )
        phone.appLock()?.appLockHealthJson()?.let { health["app_lock"] = it }
        phone.parentSync()?.parentSyncHealthJson()?.let { health["parent_sync"] = it }
        return LinkResult.ok(JsonObject(health))
    }

    private fun endpointJson(ep: DisplayEndpoint): JsonObject {
        val map = linkedMapOf<String, JsonElement>(
            "available" to JsonPrimitive(ep.available),
            "state" to JsonPrimitive(ep.state),
            "trusted" to JsonPrimitive(ep.trusted),
            "display_id" to (ep.displayId?.let(::JsonPrimitive) ?: JsonNull),
            "width" to (ep.widthDp?.let(::JsonPrimitive) ?: JsonNull),
            "height" to (ep.heightDp?.let(::JsonPrimitive) ?: JsonNull),
            "active_package" to (ep.activePackage?.let(::JsonPrimitive) ?: JsonNull),
        )
        ep.error?.takeIf { it.isNotBlank() }?.let { map["error"] = JsonPrimitive(it) }
        return JsonObject(map)
    }

    /** A screenshot while any window of a blocked app is on screen is never taken. */
    private suspend fun shot(side: Int, quality: Double): Screenshot =
        if (owner().blocksAny(phone.visiblePackages())) Screenshot.Unavailable("blocked_app") else phone.screenshot(side, quality)

    /** Lower quality, then a smaller side, until the inline JPEG fits Muse's control budget. */
    private suspend fun fittedShot(quality: Double): Screenshot {
        val tries = listOf(CAPTURE_SIDE to quality) +
            FALLBACK_QUALITIES.filter { it < quality }.map { CAPTURE_SIDE to it } +
            (FALLBACK_SIDE to FALLBACK_QUALITIES.last())
        var last: Screenshot = Screenshot.Unavailable("failed")
        for ((side, q) in tries) {
            last = shot(side, q)
            if (last !is Screenshot.Jpeg || last.bytes.size <= INLINE_JPEG_BUDGET) return last
        }
        return last
    }

    companion object {
        /** Longest side and quality of `phone.screen`'s JPEG (the iPhone's 768 px at 0.62: about 60–120 KB). */
        const val SCREEN_SIDE = 768
        const val SCREEN_QUALITY = 0.62
        /** `camera.capture`'s longest side, as the iPhone's. */
        const val CAPTURE_SIDE = 768
        /**
         * Largest JPEG sent inline: base64 makes it about 253 KB, which leaves room for the JSON around it inside
         * the 256 KiB `link.result` budget (LinkResult.fitted).
         */
        const val INLINE_JPEG_BUDGET = 190_000
        private val FALLBACK_QUALITIES = listOf(0.5, 0.35)
        private const val FALLBACK_SIDE = 512
    }
}
