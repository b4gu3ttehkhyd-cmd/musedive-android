// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The tool surface must stay identical to MuseDive for iPhone's `MuseBridge.registeredCommands()` so the same Muse
 * instructions work on both phones. The table below is copied from the iPhone app (names, parameter names, types,
 * required or optional, timeouts).
 */
class GadgetToolsTest {
    companion object {
        val IPHONE_TOOLS = setOf(
            "camera.capture", "phone.screen", "phone.tap", "phone.type", "phone.key", "phone.swipe", "phone.open",
            "phone.home", "phone.back", "phone.run", "phone.app_lock", "phone.parent_sync", "device.health", "device.guide",
        )

        private val IPHONE_PARAMS: Map<String, Triple<Map<String, String>, Map<String, String>, Int>> = mapOf(
            "camera.capture" to Triple(emptyMap(), mapOf("quality" to "number", "display" to "string"), 30000),
            "phone.screen" to Triple(emptyMap(), mapOf("include_image" to "boolean", "upload" to "boolean", "display" to "string"), 30000),
            "phone.tap" to Triple(emptyMap(), mapOf("x" to "number", "y" to "number", "label" to "string", "index" to "integer",
                "double" to "boolean", "long_press_ms" to "integer", "wait_s" to "number", "display" to "string"), 45000),
            "phone.type" to Triple(mapOf("text" to "string"), mapOf("x" to "number", "y" to "number", "label" to "string",
                "index" to "number", "enter" to "boolean", "clear" to "boolean", "refocus" to "boolean", "method" to "string", "display" to "string"), 60000),
            "phone.key" to Triple(mapOf("key" to "string"), mapOf("display" to "string"), 15000),
            "phone.swipe" to Triple(emptyMap(), mapOf("direction" to "string", "from_x" to "number", "from_y" to "number",
                "to_x" to "number", "to_y" to "number", "speed" to "integer", "display" to "string"), 30000),
            "phone.open" to Triple(mapOf("name" to "string"), mapOf("display" to "string"), 45000),
            "phone.home" to Triple(emptyMap(), mapOf("display" to "string"), 30000),
            "phone.back" to Triple(emptyMap(), mapOf("display" to "string"), 20000),
            "phone.run" to Triple(mapOf("plan" to "string"), mapOf("display" to "string"), 120000),
            "phone.app_lock" to Triple(
                mapOf("action" to "string"),
                mapOf(
                    "package" to "string",
                    "name" to "string",
                    "group" to "string",
                    "target" to "string",
                    "mode" to "string",
                    "request_id" to "string",
                    "expires_at_ms" to "integer",
                    "source" to "string",
                    "night_lock_time" to "string",
                    "morning_unlock_time" to "string",
                    "days" to "string",
                    "minutes" to "integer",
                    "duration_min" to "integer",
                    "category" to "string",
                    "all" to "boolean",
                    "enabled" to "boolean",
                    "pin" to "string",
                ),
                45000,
            ),
            "phone.parent_sync" to Triple(
                mapOf("action" to "string"),
                mapOf(
                    "req_id" to "string",
                    "child_name" to "string",
                    "status_json" to "string",
                    "apps_json" to "string",
                    "jpeg_base64" to "string",
                    "width" to "integer",
                    "height" to "integer",
                    "current_app" to "string",
                    "code" to "string",
                    "message" to "string",
                    "epoch_ms" to "integer",
                    "last_seen_ms" to "integer",
                    "battery_pct" to "integer",
                    "charging" to "boolean",
                ),
                20000,
            ),
            "device.health" to Triple(emptyMap(), emptyMap(), 15000),
            "device.guide" to Triple(emptyMap(), emptyMap(), 15000),
        )
    }

    private fun types(section: JsonObject?) =
        section.orEmpty().mapValues { it.value.jsonObject["type"]!!.jsonPrimitive.content }

    @Test
    fun namesParametersAndTimeoutsMatchTheIphone() {
        assertEquals(IPHONE_TOOLS, GadgetTools.names)
        for ((name, spec) in IPHONE_PARAMS) {
            val tool = GadgetTools.commands[name]!!.jsonObject
            assertEquals(spec.first, types(tool["required"]?.jsonObject), "$name required")
            assertEquals(spec.second, types(tool["optional"]?.jsonObject), "$name optional")
            assertEquals(spec.third / 1000.0, GadgetTools.timeoutSeconds(name), "$name timeout")
            assertTrue(tool["description"]!!.jsonPrimitive.content.isNotBlank())
        }
        assertEquals(null, GadgetTools.timeoutSeconds("phone.unknown"))
    }

    @Test
    fun descriptionsSpeakOfAndroidNotIphoneMechanics() {
        val text = GadgetTools.commands.toString()
        for (ios in listOf("ESP32", "HID board", "Spotlight", "ScreenCaptureKit", "iPhone MuseDive", "OCR texts", "logical points")) {
            assertFalse(ios in text, "no '$ios' in the Android tool descriptions")
        }
        assertTrue("dp" in text)
        assertTrue("gadget-data/android-screen.jpg" in text)
    }

    @Test
    fun guideIsTheAndroidController() {
        val guide = DeviceGuide.text
        assertTrue(guide.startsWith("# MuseDive Android Controller\n"))
        for (ios in listOf("ESP32", "ScreenCaptureKit", "AssistiveTouch", "iPhone", "390 x 844")) assertFalse(ios in guide, ios)
        assertTrue("Observe -> Act -> Verify" in guide)
        assertTrue("lock screen" in guide)
    }
}
