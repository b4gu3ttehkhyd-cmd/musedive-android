// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.plan

import gg.neighbor.musedive.core.command.AppMatcher
import gg.neighbor.musedive.core.command.Clock
import gg.neighbor.musedive.core.command.GlobalAction
import gg.neighbor.musedive.core.command.OwnerPolicy
import gg.neighbor.musedive.core.command.PhoneActions
import gg.neighbor.musedive.core.command.ScreenSnapshot
import gg.neighbor.musedive.core.command.ScreenText
import gg.neighbor.musedive.core.command.Settle
import gg.neighbor.musedive.core.command.SwipeGeometry
import gg.neighbor.musedive.core.command.TapKind
import gg.neighbor.musedive.core.command.TextTyper
import gg.neighbor.musedive.core.command.TreeSignature
import gg.neighbor.musedive.core.command.TypeMethod
import gg.neighbor.musedive.core.plan.PilotPlan.Step
import gg.neighbor.musedive.core.plan.RunReport.Reason

/**
 * Runs a plan step by step on Android, checking each on the screen before the next (the iPhone's PlanExecutor,
 * with accessibility actions instead of a pointer). "verified" only when the plan's last action was confirmed:
 * HOME and OPEN check themselves, SEE checks what came before it.
 */
class PlanExecutor(
    private val phone: PhoneActions,
    private val clock: Clock,
    /** Checked before every step and every look at the screen: a pause or a blocked app on screen stops the plan. */
    private val owner: () -> OwnerPolicy = { OwnerPolicy() },
    private val typer: TextTyper = TextTyper(phone, clock),
    private val tuning: Tuning = Tuning(),
) {
    data class Tuning(
        /** How long a page may take to show a label a TAP names. */
        val loadMs: Long = 3_000,
        /** How long a SEE waits for its label (a page that loads its content after opening). */
        val seeMs: Long = 6_000,
        /** How long an app may take to come to the front after launch. */
        val openMs: Long = 8_000,
        val pollMs: Long = 150,
    )

    private class Stop(val reason: Reason) : Exception(reason.wire)

    @Volatile private var cancelled = false
    private var deadlineMs = Long.MAX_VALUE
    /** The screen before the last unconfirmed action; a SEE must find the label on a screen that differs from it. */
    private var baseline: Int? = null
    private var unchecked = false

    fun cancel() {
        cancelled = true
    }

    suspend fun run(plan: PilotPlan, deadlineMs: Long): RunReport {
        this.deadlineMs = deadlineMs
        val done = mutableListOf<RunReport.StepResult>()
        plan.steps.forEachIndexed { index, step ->
            val started = clock.nowMs()
            val reason = try {
                check()
                perform(step)
                Reason.OK
            } catch (stop: Stop) {
                stop.reason
            }
            done += RunReport.StepResult(index, reason, clock.nowMs() - started)
            if (reason != Reason.OK) return RunReport(RunReport.Outcome.NOT_VERIFIED, reason, index, done)
        }
        if (unchecked) return RunReport(RunReport.Outcome.NOT_VERIFIED, Reason.NOTHING_CHECKED, null, done)
        return RunReport(RunReport.Outcome.VERIFIED, Reason.OK, null, done)
    }

    private suspend fun perform(step: Step) {
        when (step) {
            Step.Home -> home()
            is Step.Open -> open(step.names)
            is Step.Tap -> tap(step.labels)
            is Step.See -> see(step.labels)
            Step.Back -> stroke { phone.global(GlobalAction.BACK) }
            is Step.Scroll -> stroke { scroll(step.direction) }
            is Step.Wait -> clock.sleep(minOf((step.seconds * 1000).toLong(), remaining()))
            is Step.Type -> act(verified = true) {
                val field = typer.focused() ?: throw Stop(Reason.INPUT_FAILED)
                val methods = if (phone.currentDisplay().isBackground) {
                    if (phone.readiness().imeAccess) listOf(TypeMethod.SET_TEXT, TypeMethod.IME) else listOf(TypeMethod.SET_TEXT)
                } else {
                    TypeMethod.chain(null, phone.readiness().imeAccess)!!
                }
                typer.type(field, step.text, methods, clear = false).committed
            }
            Step.Enter -> act {
                val field = typer.focused() ?: throw Stop(Reason.INPUT_FAILED)
                phone.enter(field) != null
            }
        }
    }

    private suspend fun home() {
        val start = clock.nowMs()
        if (!phone.global(GlobalAction.HOME)) throw Stop(Reason.INPUT_FAILED)
        verifyWindow(start, tuning.loadMs, Reason.HOME_NOT_REACHED, phone.homePackages()::contains)
        confirmed()
    }

    private suspend fun open(names: List<String>) {
        val apps = phone.launcherApps()
        val app = names.firstNotNullOfOrNull { (AppMatcher.match(apps, it) as? AppMatcher.Result.Found)?.app }
            ?: throw Stop(Reason.APP_NOT_FOUND)
        if (app.packageName in owner().blockedPackages) throw Stop(Reason.POLICY)
        val start = clock.nowMs()
        if (!phone.launch(app)) throw Stop(Reason.APP_NOT_OPENED)
        verifyWindow(start, tuning.openMs, Reason.APP_NOT_OPENED) { it == app.packageName }
        confirmed()
    }

    private suspend fun tap(labels: List<String>) {
        var found = emptyList<gg.neighbor.musedive.core.command.ScreenItem>()
        val shown = waitFor(tuning.loadMs) { snap -> ScreenText.exactMatches(snap.items, labels).also { found = it }.isNotEmpty() }
            ?: throw Stop(Reason.LABEL_NOT_FOUND)
        val spots = found.map { it.centerX.toInt() to it.centerY.toInt() }.distinct()
        if (spots.size > 1) throw Stop(Reason.LABEL_AMBIGUOUS)
        val target = found.first()
        baseline = TreeSignature.of(shown)
        val start = clock.nowMs()
        phone.tap(target.centerX, target.centerY, TapKind.Single, target) ?: throw Stop(Reason.INPUT_FAILED)
        Settle.waitForQuiet(phone, clock, start)
        unchecked = true
    }

    private suspend fun see(labels: List<String>) {
        val before = baseline
        waitFor(minOf(tuning.seeMs, remaining())) { snap ->
            ScreenText.exactMatches(snap.items, labels).isNotEmpty() && (before == null || TreeSignature.of(snap) != before)
        } ?: throw Stop(Reason.NOT_SEEN)
        confirmed()
    }

    /** BACK and SCROLL: the screen must change, or the stroke did nothing. */
    private suspend fun stroke(action: suspend () -> Boolean) {
        val before = snapshot()?.let(TreeSignature::of)
        val start = clock.nowMs()
        if (!action()) throw Stop(Reason.NO_EFFECT)
        Settle.waitForQuiet(phone, clock, start)
        val after = snapshot()?.let(TreeSignature::of)
        if (before != null && after == before) throw Stop(Reason.NO_EFFECT)
        baseline = before
        unchecked = true
    }

    private suspend fun act(verified: Boolean = false, action: suspend () -> Boolean) {
        baseline = snapshot()?.let(TreeSignature::of)
        val start = clock.nowMs()
        if (!action()) throw Stop(Reason.INPUT_FAILED)
        Settle.waitForQuiet(phone, clock, start, verified)
        unchecked = true
    }

    private suspend fun scroll(direction: PilotPlan.Direction): Boolean {
        val forward = direction == PilotPlan.Direction.DOWN
        if (phone.scroll(forward)) return true
        val snap = snapshot() ?: return false
        val (from, to) = SwipeGeometry.direction(if (forward) "down" else "up", snap.width, snap.height) ?: return false
        return phone.swipe(from.x, from.y, to.x, to.y, SwipeGeometry.durationMs(null))
    }

    private suspend fun verifyWindow(start: Long, timeout: Long, failure: Reason, matches: (String) -> Boolean) {
        // A splash or chooser can replace the first matching window during the transition.
        val until = clock.nowMs() + timeout
        while (true) {
            waitFor((until - clock.nowMs()).coerceAtLeast(0)) { it.packageName?.let(matches) == true }
                ?: throw Stop(failure)
            Settle.waitForQuiet(phone, clock, start, verified = true)
            check()
            if (snapshot()?.packageName?.let(matches) == true) return
            if (clock.nowMs() >= until) throw Stop(failure)
        }
    }

    private fun confirmed() {
        baseline = null
        unchecked = false
    }

    private suspend fun waitFor(ms: Long, test: (ScreenSnapshot) -> Boolean): ScreenSnapshot? {
        val until = clock.nowMs() + minOf(ms, remaining())
        while (true) {
            check()
            snapshot()?.takeIf(test)?.let { return it }
            if (clock.nowMs() >= until) return null
            clock.sleep(tuning.pollMs)
        }
    }

    private fun remaining() = (deadlineMs - clock.nowMs()).coerceAtLeast(0)

    private fun check() {
        if (cancelled) throw Stop(Reason.CANCELLED)
        if (clock.nowMs() >= deadlineMs) throw Stop(Reason.DEADLINE)
        allowed(phone.visiblePackages())
    }

    /** The screen, unless the owner paused or a blocked app shows on it: then the plan stops before reading it. */
    private suspend fun snapshot(): ScreenSnapshot? = phone.snapshot()?.also { allowed(it.visiblePackages) }

    private fun allowed(visible: Set<String>) {
        val policy = owner()
        if (policy.paused || policy.blocksAny(visible)) throw Stop(Reason.POLICY)
    }
}
