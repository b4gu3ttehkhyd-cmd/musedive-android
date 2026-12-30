// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import gg.neighbor.musedive.core.command.ActionResults.Companion.fail
import gg.neighbor.musedive.core.link.GadgetTools
import gg.neighbor.musedive.core.plan.PlanExecutor
import gg.neighbor.musedive.core.plan.PlanText
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive

/** Told when Muse starts and ends a command, for the working and finished cues. */
interface CommandListener {
    fun started(command: String) {}
    fun finished(command: String, ok: Boolean) {}

    object None : CommandListener
}

/**
 * Carries out Muse's `phone.*`, `camera.capture` and `device.health` calls on [phone], one at a time in arrival
 * order, and answers with the iPhone's result shapes. `device.guide` is answered by the session itself.
 */
class PhoneDispatcher(
    private val phone: PhoneActions,
    private val clock: Clock,
    private val owner: () -> OwnerPolicy = { OwnerPolicy() },
    museConnected: () -> Boolean = { true },
    upload: suspend (ByteArray) -> String? = { null },
    private val listener: CommandListener = CommandListener.None,
    val trace: CommandTrace = CommandTrace(),
    uploadTo: (suspend (String, ByteArray) -> String?)? = null,
) {
    private val gate = CommandGate()
    private val results = ActionResults(phone, clock, owner)
    private val actions = ActionCommands(phone, clock, results, owner)
    private val typing = TypeCommand(phone, clock, results, actions)
    private val screens = ScreenCommands(phone, results, owner, museConnected, uploadTo ?: { _, bytes -> upload(bytes) })
    @Volatile private var running: Deferred<JsonObject>? = null
    @Volatile private var stopping = false

    suspend fun handle(command: String, params: JsonObject): JsonObject {
        if (command == "device.health") return screens.health()
        if (command == "phone.parent_sync") {
            val arrived = clock.nowMs()
            val result = phone.parentSync()?.handleParentSync(params) ?: fail("parent_sync_unavailable")
            return done(command, arrived, result)
        }
        if (command == "phone.app_lock") {
            val arrived = clock.nowMs()
            val result = phone.appLock()?.handleAppLock(Params(params)) ?: fail("app_lock_unavailable")
            return done(command, arrived, result)
        }
        if (command !in GadgetTools.names) return fail("unknown command: $command")
        val arrived = clock.nowMs()
        val p = Params(params)
        val rawDisplay = p.string("display")
        val targetDisplay = DisplayTarget.parse(rawDisplay)
            ?: return done(command, arrived, fail("invalid display: $rawDisplay (use auto, front, or background)"))
        val ticket = gate.reserve(CommandLimits.queueLimitMs(GadgetTools.timeoutSeconds(command), command))
        listener.started(command)
        if (!gate.enter(ticket)) {
            return done(command, arrived, fail("another phone action is still running (queue timeout)"))
        }
        val result = try {
            notAllowedBeforeDisplay()
                ?: selectDisplay(targetDisplay)
                ?: blockedOnSelectedDisplay(command)
                ?: stoppable { perform(command, p, arrived) }
        } finally {
            phone.selectDisplay(DisplayTarget.AUTO)
            gate.leave()
        }
        return done(command, arrived, result)
    }

    /** The owner pressed Stop: the running command ends and the waiting ones are dropped. */
    fun stopAll() {
        stopping = true
        gate.expireAll()
        running?.cancel()
    }

    /** Muse went away: what waits in line would run for no one. */
    fun museGone() = gate.expireAll()

    private fun done(command: String, arrived: Long, result: JsonObject): JsonObject {
        val ok = result["ok"]?.jsonPrimitive?.boolean == true
        val error = (result["error"] as? JsonPrimitive)?.content
        trace.note(CommandTrace.Entry(command, ok, CommandTrace.code(if (ok) null else error), clock.nowMs() - arrived, arrived))
        listener.finished(command, ok)
        return result
    }

    private fun notAllowedBeforeDisplay(): JsonObject? {
        if (!phone.readiness().accessibility) return fail(NOT_READY)
        if (owner().paused) return fail("paused by the owner")
        return null
    }

    private fun selectDisplay(target: DisplayTarget): JsonObject? = when (val sel = phone.selectDisplay(target)) {
        is DisplaySelection.Selected -> null
        is DisplaySelection.Unavailable -> fail(
            "${sel.code}: ${sel.message}",
            mapOf(
                "code" to JsonPrimitive(sel.code),
                "requested_display" to JsonPrimitive(target.wire),
            ),
        )
    }

    private fun blockedOnSelectedDisplay(command: String): JsonObject? {
        // Leaving a blocked app or managing app locks is always allowed.
        val leaves = command == "phone.home" || command == "phone.back" || command == "phone.open" || command == "phone.app_lock"
        if (!leaves && owner().blocksAny(phone.visiblePackages())) return fail(ActionCommands.BLOCKED)
        return null
    }

    private suspend fun stoppable(work: suspend () -> JsonObject): JsonObject = coroutineScope {
        stopping = false
        val job = async { work() }
        running = job
        try {
            job.await()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive || !stopping) throw e
            fail("stopped by the owner")
        } finally {
            running = null
        }
    }

    private suspend fun perform(command: String, p: Params, arrived: Long): JsonObject = when (command) {
        "phone.screen" -> screens.screen(p)
        "camera.capture" -> screens.capture(p)
        "phone.tap" -> actions.tap(p)
        "phone.type" -> typing.run(p)
        "phone.key" -> actions.key(p)
        "phone.swipe" -> actions.swipe(p)
        "phone.back" -> actions.back()
        "phone.home" -> actions.home()
        "phone.open" -> actions.open(p)
        "phone.run" -> runPlan(p, arrived)
        "phone.app_lock" -> phone.appLock()?.handleAppLock(p) ?: fail("app_lock_unavailable")
        else -> fail("unknown command: $command")
    }

    private suspend fun runPlan(p: Params, arrived: Long): JsonObject {
        val text = p.string("plan") ?: return fail("phone.run requires plan")
        val plan = try {
            PlanText.parse(text)
        } catch (e: PlanText.ParseError) {
            return fail("invalid plan: ${e.message}")
        }
        val limit = CommandLimits.planLimitMs(GadgetTools.timeoutSeconds("phone.run") ?: 120.0, clock.nowMs() - arrived)
        val start = clock.nowMs()
        val executor = PlanExecutor(phone, clock, owner)
        val report = try {
            executor.run(plan, start + limit)
        } catch (e: CancellationException) {
            executor.cancel()
            throw e
        }
        val fields = mapOf(
            "outcome" to JsonPrimitive(report.outcome.wire),
            "reason" to JsonPrimitive(report.reason.wire),
            "failed_step" to (report.failedStep?.let { JsonPrimitive(it) } ?: JsonNull),
        )
        return results.finish(start, null, fields, verified = report.outcome.wire == "verified",
            error = report.failureText(plan.steps.size))
    }

    companion object {
        const val NOT_READY = "Android not ready: turn on MuseDive in Settings > Accessibility"
    }
}
