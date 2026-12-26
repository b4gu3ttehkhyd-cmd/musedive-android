// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import gg.neighbor.musedive.core.command.ActionResults.Companion.fail
import gg.neighbor.musedive.core.plan.PlanChars
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** `phone.type` (DESIGN.md 6.3): optional tap on the field, insert, read back, optional Enter. */
internal class TypeCommand(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val results: ActionResults,
    private val actions: ActionCommands,
) {
    private val typer = TextTyper(phone, clock)

    suspend fun run(p: Params): JsonObject {
        val text = p.string("text")?.takeIf { it.isNotEmpty() } ?: return fail("phone.type requires non-empty text")
        val requested = p.string("method")?.trim()?.ifEmpty { null } ?: "auto"
        val methods = if (requested.equals("auto", ignoreCase = true) && phone.currentDisplay().isBackground) {
            if (phone.readiness().imeAccess) listOf(TypeMethod.SET_TEXT, TypeMethod.IME) else listOf(TypeMethod.SET_TEXT)
        } else {
            TypeMethod.chain(requested, phone.readiness().imeAccess)
                ?: return fail("unknown method: $requested (use auto, set_text, paste or ime)")
        }
        val fields = linkedMapOf<String, JsonElement>("requested_method" to JsonPrimitive(requested))
        val before = results.signature()
        val start = clock.nowMs()

        val label = p.label()
        val x = p.number("x")
        val y = p.number("y")
        if (label != null || x != null || y != null) {
            if (label == null && (x == null || y == null)) return fail("phone.type needs both x and y, or a label, to tap first")
            val tapped = actions.tap(p, focus = true)
            if (!ActionCommands.isOk(tapped)) return withStage(tapped, "focus")
            tapped["payload"]?.jsonObject?.let { payload ->
                payload["tapped_x"]?.let { fields["tapped_x"] = it }
                payload["tapped_y"]?.let { fields["tapped_y"] = it }
            }
        }
        val field = typer.focused()
            ?: return fail("no text field has focus: tap the field first (give x,y or label)", fields + ("stage" to JsonPrimitive("focus")))

        val outcome = typer.type(field, text, methods, p.flag("clear") == true)
        fields["method"] = JsonPrimitive(outcome.method?.wire ?: methods.first().wire)
        fields["length"] = JsonPrimitive(PlanChars.length(text))
        fields["committed"] = JsonPrimitive(outcome.committed)
        if (!outcome.committed) {
            fields["stage"] = JsonPrimitive(outcome.stage ?: "insert")
            val error = if (outcome.maskedPassword) {
                "type failed (insert): this password field already has text that cannot be read; retype the whole password with clear=true"
            } else {
                "type failed (${outcome.stage}). Check the field before retrying."
            }
            return results.finish(start, before, fields, error = error)
        }
        if (p.flag("enter") == true) {
            val current = phone.reread(field) ?: field
            val via = phone.enter(current)
            fields["enter_sent"] = JsonPrimitive(via != null)
            if (via == null) {
                fields["stage"] = JsonPrimitive("enter")
                return results.finish(start, before, fields,
                    error = "enter failed after the text was committed: do not type the text again; tap the send button instead")
            }
        }
        return results.finish(start, before, fields, verified = p.flag("enter") != true)
    }

    private fun withStage(result: JsonObject, stage: String): JsonObject {
        val payload = (result["payload"] as? JsonObject).orEmpty() + ("stage" to JsonPrimitive(stage))
        return JsonObject(result + ("payload" to JsonObject(payload)))
    }
}
