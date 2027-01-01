// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.BuildConfig
import gg.neighbor.musedive.R
import gg.neighbor.musedive.applock.LockScheduleManager
import gg.neighbor.musedive.applock.MuseDeviceAdminReceiver
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppLockPolicy
import gg.neighbor.musedive.core.command.AppOverrideMode
import gg.neighbor.musedive.core.command.LockAllMode
import gg.neighbor.musedive.core.command.LockSchedule
import gg.neighbor.musedive.core.command.Params
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.ui.theme.ActionRow
import gg.neighbor.musedive.ui.theme.ContinuousShape
import gg.neighbor.musedive.ui.theme.Key
import gg.neighbor.musedive.ui.theme.Lamp
import gg.neighbor.musedive.ui.theme.LocalPalette
import gg.neighbor.musedive.ui.theme.Module
import gg.neighbor.musedive.ui.theme.MuseType
import gg.neighbor.musedive.ui.theme.Signal
import gg.neighbor.musedive.ui.theme.Space
import gg.neighbor.musedive.ui.theme.StatusRow
import gg.neighbor.musedive.vdisplay.AdbMdnsDiscovery
import gg.neighbor.musedive.vdisplay.EmbeddedAdbStarter
import gg.neighbor.musedive.vdisplay.LocalAdbClient
import gg.neighbor.musedive.vdisplay.VirtualDisplayController
import gg.neighbor.musedive.vdisplay.VirtualDisplayController.DisplayState
import gg.neighbor.musedive.vdisplay.VirtualDisplayController.ShizukuState
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Shared frame for every dedicated settings page: obvious Back button, page title, and clean scroll layout. */
@Composable
internal fun SubPageFrame(
    title: String,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(horizontal = Space.side, vertical = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.l),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PageChip(text = "‹ Back", selected = false, onClick = onBack)
                Spacer(Modifier.width(Space.m))
                Text(
                    title,
                    style = MuseType.brand,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
            }
            content()
        }
    }
}

/** One clear menu entry on the Home screen showing title, plain live summary, status lamp, and › arrow. */
@Composable
internal fun HomeMenuRow(
    title: String,
    summary: String,
    ok: Boolean? = null,
    alert: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .defaultMinSize(minHeight = 52.dp)
            .padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (ok != null || alert) {
            Lamp(
                color = if (alert) Signal.stop else Signal.done,
                lit = alert || ok == true,
                size = 8.dp,
                modifier = Modifier.clearAndSetSemantics { },
            )
            Spacer(Modifier.width(Space.s + Space.xs))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MuseType.note, color = palette.ink)
            Text(
                summary,
                style = MuseType.small,
                color = if (alert) Signal.stop else palette.ink2,
            )
        }
        Spacer(Modifier.width(Space.s))
        Text(
            "›",
            style = MuseType.mono,
            color = palette.ink,
            modifier = Modifier
                .background(palette.key, ContinuousShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp)
                .clearAndSetSemantics { },
        )
    }
}

@Composable
private fun PageChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier
            .background(if (selected) Signal.hero else palette.key, ContinuousShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(text = text, style = MuseType.small, color = if (selected) Color.White else palette.ink)
    }
}

/** Page 1: Connection, Pairing, Accessibility, and Start/Stop. */
@Composable
fun ConnectionPage(setup: SetupState, onPair: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val link by app.status.link.collectAsState()
    val working by app.status.working.collectAsState()
    val running by MuseLinkService.running.collectAsState()
    val parentMode by app.prefs.parentMode.collectAsState()
    var showServicePinDialog by remember { mutableStateOf(false) }

    val canStart = if (parentMode) setup.agreed && setup.paired else setup.essentials
    val needsPair = !setup.paired || link == AppStatus.Link.PairAgain
    val connectionValue = when {
        needsPair -> stringResource(R.string.controller_status_not_paired)
        running && link == AppStatus.Link.Ready -> stringResource(R.string.controller_status_connected)
        running && link is AppStatus.Link.Retrying -> stringResource(R.string.controller_status_reconnecting)
        running -> stringResource(R.string.controller_status_connecting)
        else -> stringResource(R.string.controller_status_paired)
    }
    val connectionOk = !needsPair && (!running || link == AppStatus.Link.Ready)
    val retryReason = (link as? AppStatus.Link.Retrying)?.reason.takeIf { running }

    if (showServicePinDialog) {
        PinGateDialog(
            title = if (running) "Stop MuseDive (Owner PIN)" else "Start MuseDive (Owner PIN)",
            subtitle = "Enter the Owner PIN to ${if (running) "stop" else "start"} MuseDive on this child phone.",
            onDismiss = { showServicePinDialog = false },
            onVerify = { pin ->
                val ok = PinAuth.verifyPin(app, pin, failAlertCode = "tamper_attempt:stop_attempt")
                if (ok) {
                    showServicePinDialog = false
                    if (running) MuseLinkService.quit(context, pinAuthorized = true)
                    else MuseLinkService.start(context)
                }
                ok
            },
        )
    }

    SubPageFrame(title = "Connection & Start", onBack = onBack) {
        Module {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Lamp(
                    color = when {
                        !running -> Signal.socket
                        link == AppStatus.Link.Ready -> Signal.done
                        link == AppStatus.Link.PairAgain || link == AppStatus.Link.NotPaired -> Signal.stop
                        else -> Signal.hero
                    },
                    lit = running,
                    size = 12.dp,
                )
                Spacer(Modifier.width(Space.m))
                Text(stringResource(if (running) R.string.controller_running else R.string.controller_stopped), style = MuseType.phase)
            }
            Text(
                when {
                    !running && !canStart -> "Finish pairing and permissions below before starting."
                    !running -> "Stopped. Press Start to connect to Muse in the background."
                    working -> stringResource(R.string.controller_working)
                    link == AppStatus.Link.Ready -> stringResource(R.string.controller_connected)
                    link is AppStatus.Link.Retrying -> stringResource(R.string.controller_reconnecting)
                    else -> stringResource(R.string.controller_connecting)
                },
                style = MuseType.small,
                color = palette.ink2,
            )
            retryReason?.let {
                Text(stringResource(R.string.link_retrying_reason, it), style = MuseType.small, color = palette.ink2)
            }
            Spacer(Modifier.height(Space.xs))
            Key(
                text = stringResource(if (running) R.string.controller_stop else R.string.controller_start),
                onClick = {
                    if (app.prefs.isChildRole() && PinAuth.hasPin(app)) {
                        showServicePinDialog = true
                    } else if (running) {
                        MuseLinkService.quit(context, pinAuthorized = true)
                    } else {
                        MuseLinkService.start(context)
                    }
                },
                modifier = Modifier.fillMaxWidth().height(56.dp),
                fill = if (running) Signal.stop else Signal.hero,
                enabled = running || canStart,
                style = MuseType.button,
            )
        }

        Module {
            Text("Muse Pairing", style = MuseType.phase)
            StatusRow(
                name = "Connection",
                ok = connectionOk,
                value = connectionValue,
                onOff = connectionValue,
            )
            Key(
                text = if (needsPair) stringResource(R.string.controller_pair_action) else "Pair Again / Change Muse",
                onClick = onPair,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Module {
            Text("Screen Control Permission", style = MuseType.phase)
            Text(
                if (parentMode) "Optional on a Parent phone. Only needed if you also want Tofu to operate this phone."
                else "Required so MuseDive can read the screen and protect apps on this phone.",
                style = MuseType.small,
                color = palette.ink2,
            )
            StatusRow(
                name = stringResource(R.string.controller_status_accessibility),
                ok = setup.accessibility,
                value = stringResource(if (setup.accessibility) R.string.state_on else R.string.state_off),
                onOff = stringResource(if (setup.accessibility) R.string.state_on else R.string.state_off),
            )
            if (!setup.accessibility) {
                Key(
                    text = stringResource(R.string.controller_open_a11y),
                    onClick = { SettingsLinks.open(context, SettingsLinks.accessibility()) },
                    modifier = Modifier.fillMaxWidth(),
                )
                ActionRow(
                    title = stringResource(R.string.controller_restricted_help),
                    onClick = { SettingsLinks.open(context, SettingsLinks.appInfo(context)) },
                )
            }
        }
    }
}

/** Page 2: Dual / Hidden Background Display Control. */
@Composable
fun DisplayPage(onOpenServer: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val running by MuseLinkService.running.collectAsState()
    val backgroundDisplay by app.prefs.backgroundDisplay.collectAsState()
    val shizukuState by app.virtualDisplay.shizuku.collectAsState()
    val displayState by app.virtualDisplay.displayState.collectAsState()
    val virtualError by app.virtualDisplay.error.collectAsState()

    val modeSummary = when {
        !backgroundDisplay -> "Off — using the real screen"
        shizukuState != ShizukuState.READY -> "Waiting for Built-in Server (using real screen for now)"
        displayState == DisplayState.ACTIVE -> "Active — hidden screen ready"
        displayState == DisplayState.ACTIVE_COMPAT -> "Active — hidden screen (compat mode)"
        displayState == DisplayState.STARTING -> "Starting hidden screen…"
        displayState == DisplayState.ERROR -> "Hidden screen unavailable — using real screen"
        else -> "Ready — will activate when MuseDive starts"
    }

    SubPageFrame(title = "Display Control", onBack = onBack) {
        Module {
            Text("Hidden Background Screen", style = MuseType.phase)
            Text(
                "Lets Tofu open and operate apps on a hidden screen in the background while the person holding the phone keeps using the real screen normally.",
                style = MuseType.small,
                color = palette.ink2,
            )
            Row(
                Modifier.fillMaxWidth().padding(top = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Use hidden background display", style = MuseType.note)
                    Text(modeSummary, style = MuseType.small, color = palette.ink2)
                }
                Spacer(Modifier.width(Space.m))
                Switch(
                    checked = backgroundDisplay,
                    onCheckedChange = { enabled ->
                        app.prefs.setBackgroundDisplay(enabled)
                        if (enabled) {
                            val state = app.virtualDisplay.refreshShizukuStatus()
                            if (state == ShizukuState.NEEDS_PERMISSION) {
                                app.virtualDisplay.requestPermission()
                            } else if (state == ShizukuState.READY && running) {
                                app.virtualDisplay.start()
                            }
                        } else {
                            app.virtualDisplay.stop()
                        }
                    },
                )
            }
            StatusRow(
                name = "Current display",
                ok = !backgroundDisplay || displayState == DisplayState.ACTIVE || displayState == DisplayState.ACTIVE_COMPAT,
                value = when {
                    !backgroundDisplay -> "Real screen"
                    displayState == DisplayState.ACTIVE -> "Hidden + Front"
                    displayState == DisplayState.ACTIVE_COMPAT -> "Hidden (compat) + Front"
                    displayState == DisplayState.STARTING -> "Starting…"
                    else -> "Real screen fallback"
                },
                onOff = modeSummary,
                raw = virtualError?.takeIf { backgroundDisplay && displayState == DisplayState.ERROR },
            )
            if (backgroundDisplay && shizukuState != ShizukuState.READY) {
                ActionRow(
                    title = "Set up Built-in Server (required for hidden screen)",
                    onClick = onOpenServer,
                    outward = false,
                )
            }
        }
    }
}

/** Page 3: App Locking & Shared Group Limits on this device. */
@Composable
fun AppLockPage(onOpenParentDashboard: () -> Unit, onOpenServer: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    val parentMode by app.prefs.parentMode.collectAsState()
    val shizukuState by app.virtualDisplay.shizuku.collectAsState()
    val embeddedRunning by app.virtualDisplay.embeddedRunning.collectAsState()
    val cleanRemovalState by app.appLock.cleanRemovalState.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    var repairBusy by remember { mutableStateOf(false) }
    var repairResult by remember { mutableStateOf<gg.neighbor.musedive.applock.AppLockController.CleanRemovalResult?>(null) }
    val summary = remember(refreshTick, parentMode) { app.appLock.readLocalSummary() }
    val savedSchedule = summary.schedule
    var schedEnabled by remember(savedSchedule) { mutableStateOf(savedSchedule.enabled) }
    var schedNight by remember(savedSchedule) { mutableStateOf(savedSchedule.nightLockTime) }
    var schedMorning by remember(savedSchedule) { mutableStateOf(savedSchedule.morningUnlockTime) }
    var schedMode by remember(savedSchedule) { mutableStateOf(savedSchedule.nightLockMode) }
    var schedError by remember { mutableStateOf<String?>(null) }
    var schedNotice by remember { mutableStateOf<String?>(null) }

    fun runLockAction(vararg pairs: Pair<String, JsonPrimitive>) {
        scope.launch {
            app.appLock.handleAppLock(Params(JsonObject(pairs.toMap())))
            refreshTick++
        }
    }

    fun saveLocalSchedule(targetEnabled: Boolean, targetMode: LockAllMode = schedMode) {
        val normalized = LockSchedule.normalizeWindow(schedNight, schedMorning)
        if (normalized == null) {
            if (!targetEnabled) {
                schedEnabled = false
                schedError = null
                scope.launch {
                    val res = app.appLock.handleAppLock(
                        Params(
                            JsonObject(
                                mapOf(
                                    "action" to JsonPrimitive("set_schedule"),
                                    "enabled" to JsonPrimitive(false),
                                    "mode" to JsonPrimitive(targetMode.wire),
                                ),
                            ),
                        ),
                    )
                    val ok = (res["ok"] as? JsonPrimitive)?.content == "true"
                    if (ok) {
                        schedNotice = "Night schedule disabled."
                        schedError = null
                    } else {
                        schedNotice = null
                        schedError = (res["error"] as? JsonPrimitive)?.content ?: "Could not save schedule."
                    }
                    refreshTick++
                }
            } else {
                schedError = "Enter valid, different 24h times like 23:30 and 06:00."
                schedNotice = null
            }
            return
        }
        schedError = null
        schedEnabled = targetEnabled
        schedNight = normalized.first
        schedMorning = normalized.second
        schedMode = targetMode
        scope.launch {
            val res = app.appLock.handleAppLock(
                Params(
                    JsonObject(
                        mapOf(
                            "action" to JsonPrimitive("set_schedule"),
                            "enabled" to JsonPrimitive(targetEnabled),
                            "night_lock_time" to JsonPrimitive(normalized.first),
                            "morning_unlock_time" to JsonPrimitive(normalized.second),
                            "mode" to JsonPrimitive(targetMode.wire),
                        ),
                    ),
                ),
            )
            val ok = (res["ok"] as? JsonPrimitive)?.content == "true"
            if (ok) {
                schedError = null
                schedNotice = if (targetEnabled) {
                    "Night schedule enabled (${normalized.first}–${normalized.second})."
                } else {
                    "Night schedule disabled."
                }
            } else {
                schedNotice = null
                schedError = (res["error"] as? JsonPrimitive)?.content ?: "Could not save schedule."
            }
            refreshTick++
        }
    }

    SubPageFrame(title = "App Locking & Groups", onBack = onBack) {
        if (parentMode) {
            Module {
                Text("Parent Phone Active", style = MuseType.phase)
                Text(
                    "Local app locking is turned off on this phone because Parent Mode is on. Open the Parent Dashboard to view and edit the child's apps and limits.",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                Key(
                    text = "Open Parent Dashboard",
                    onClick = onOpenParentDashboard,
                    modifier = Modifier.fillMaxWidth(),
                    fill = Signal.hero,
                )
            }
            return@SubPageFrame
        }

        Module {
            Text("Protection Status", style = MuseType.phase)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("App locking enabled", style = MuseType.note)
                    Text(
                        "Auto-groups Games and Social apps into shared daily limits. New installs join their group automatically. All other apps stay unlimited.",
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                }
                Spacer(Modifier.width(Space.m))
                Switch(
                    checked = summary.enabled,
                    onCheckedChange = { enabled ->
                        runLockAction("action" to JsonPrimitive("set_enabled"), "enabled" to JsonPrimitive(enabled))
                    },
                )
            }
            val methodLabel = when {
                !summary.enabled -> "Paused"
                embeddedRunning || shizukuState == ShizukuState.READY -> "System app suspend (strongest)"
                else -> "Screen shield fallback"
            }
            StatusRow(
                name = "Enforcement method",
                ok = summary.enabled && (embeddedRunning || shizukuState == ShizukuState.READY),
                value = methodLabel,
                onOff = methodLabel,
            )
            val usageGranted = remember(refreshTick, shizukuState, embeddedRunning) { app.appLock.hasUsageStatsPermission() }
            StatusRow(
                name = "Usage access",
                ok = usageGranted,
                value = if (usageGranted) "On (system screen time)" else "Off (fallback counter)",
                onOff = if (usageGranted) "On" else "Off",
            )
            if (!usageGranted) {
                ActionRow(
                    title = "Enable Usage access in Settings (auto-granted when Built-in Server runs)",
                    onClick = { SettingsLinks.open(context, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
                )
            }
            if (shizukuState != ShizukuState.READY) {
                ActionRow(
                    title = "Start Built-in Server for stronger app suspend",
                    onClick = onOpenServer,
                    outward = false,
                )
            }
            ActionRow(
                title = if (repairBusy) "Unsuspending all apps & app stores…" else "Unsuspend all apps & app stores (Repair)",
                onClick = {
                    if (!repairBusy) {
                        repairBusy = true
                        scope.launch {
                            repairResult = app.appLock.repairSuspendedAppsSuspend()
                            repairBusy = false
                            refreshTick++
                        }
                    }
                },
                outward = false,
            )
            val feedbackText = repairResult?.message ?: cleanRemovalState.message.takeIf { cleanRemovalState.isBlocked }
            val feedbackOk = repairResult?.complete ?: cleanRemovalState.isComplete
            if (!feedbackText.isNullOrBlank()) {
                Text(
                    feedbackText,
                    style = MuseType.small,
                    color = if (feedbackOk) Signal.done else Signal.stop,
                )
            }
        }

        Module {
            val activeNow = summary.lockAll.isLocked && summary.lockAll.source == "schedule"
            val scheduleStatus = when {
                activeNow -> "Active now (${savedSchedule.nightLockTime}–${savedSchedule.morningUnlockTime})"
                savedSchedule.enabled -> "On (${savedSchedule.nightLockTime}–${savedSchedule.morningUnlockTime})"
                else -> "Off"
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Night-Lock Schedule", style = MuseType.phase)
                    Text(
                        "Locks apps automatically on this device at night and restores normal limits in the morning. Works locally offline without Muse pairing.",
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                }
                Spacer(Modifier.width(Space.m))
                Switch(
                    checked = schedEnabled,
                    onCheckedChange = { saveLocalSchedule(targetEnabled = it) },
                )
            }
            StatusRow(
                name = "Night schedule",
                ok = savedSchedule.enabled,
                value = scheduleStatus,
                onOff = scheduleStatus,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                OutlinedTextField(
                    value = schedNight,
                    onValueChange = { schedNight = it.take(5); schedError = null; schedNotice = null },
                    label = { Text("Night lock (HH:mm)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = schedMorning,
                    onValueChange = { schedMorning = it.take(5); schedError = null; schedNotice = null },
                    label = { Text("Morning unlock") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                PageChip("Lock all", schedMode == LockAllMode.ALL) {
                    schedMode = LockAllMode.ALL
                    if (schedEnabled) saveLocalSchedule(targetEnabled = true, targetMode = LockAllMode.ALL)
                }
                PageChip("Except Camera + Gallery", schedMode == LockAllMode.EXCEPT_CAMERA_GALLERY) {
                    schedMode = LockAllMode.EXCEPT_CAMERA_GALLERY
                    if (schedEnabled) saveLocalSchedule(targetEnabled = true, targetMode = LockAllMode.EXCEPT_CAMERA_GALLERY)
                }
            }
            schedError?.let { Text(it, style = MuseType.small, color = Signal.stop) }
            schedNotice?.let { Text(it, style = MuseType.small, color = Signal.done) }
            Key(
                text = "Save Schedule",
                onClick = { saveLocalSchedule(targetEnabled = schedEnabled) },
                modifier = Modifier.fillMaxWidth(),
                fill = Signal.hero,
            )
            val exactAlarmsOk = remember(refreshTick) { LockScheduleManager.canScheduleExactAlarms(context) }
            if (savedSchedule.enabled && !exactAlarmsOk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ActionRow(
                    title = "Allow Exact Alarms in Settings for on-the-minute night lock",
                    onClick = {
                        SettingsLinks.open(
                            context,
                            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")),
                        )
                    },
                )
            }
        }

        Module {
            Text("Shared Daily Limits", style = MuseType.phase)
            LocalLimitGroupCard(
                title = "Games (shared pool)",
                usedSec = summary.gamesUsedSec,
                limitMin = summary.gamesLimitMin,
                presets = listOf(0 to "Block", 30 to "30m", 60 to "60m", 90 to "90m", -1 to "Unlimited"),
                onPick = { mins ->
                    runLockAction(
                        "action" to JsonPrimitive("set_group_limit"),
                        "group" to JsonPrimitive(AppGroup.GAMES.wire),
                        "minutes" to JsonPrimitive(mins),
                    )
                },
            )
            LocalLimitGroupCard(
                title = "Social media (shared pool)",
                usedSec = summary.socialUsedSec,
                limitMin = summary.socialLimitMin,
                presets = listOf(0 to "Block", 30 to "30m", 60 to "60m", 90 to "90m", -1 to "Unlimited"),
                onPick = { mins ->
                    runLockAction(
                        "action" to JsonPrimitive("set_group_limit"),
                        "group" to JsonPrimitive(AppGroup.SOCIAL.wire),
                        "minutes" to JsonPrimitive(mins),
                    )
                },
            )
            LocalLimitGroupCard(
                title = "YouTube (individual limit)",
                usedSec = summary.youtubeUsedSec,
                limitMin = when (summary.youtubeMode) {
                    AppOverrideMode.BLOCK -> 0
                    AppOverrideMode.LIMIT -> summary.youtubeLimitMin
                    AppOverrideMode.UNLIMITED -> null
                    AppOverrideMode.INHERIT -> null
                },
                presets = listOf(0 to "Block", 15 to "15m", 20 to "20m", 30 to "30m", -1 to "Unlimited"),
                onPick = { mins ->
                    if (mins == 0) {
                        runLockAction(
                            "action" to JsonPrimitive("block"),
                            "package" to JsonPrimitive(AppLockPolicy.YOUTUBE_PACKAGE),
                        )
                    } else if (mins < 0) {
                        runLockAction(
                            "action" to JsonPrimitive("set_unlimited"),
                            "package" to JsonPrimitive(AppLockPolicy.YOUTUBE_PACKAGE),
                        )
                    } else {
                        runLockAction(
                            "action" to JsonPrimitive("set_limit"),
                            "package" to JsonPrimitive(AppLockPolicy.YOUTUBE_PACKAGE),
                            "minutes" to JsonPrimitive(mins),
                        )
                    }
                },
            )
            ActionRow(
                title = "Reset today's usage counters",
                onClick = { runLockAction("action" to JsonPrimitive("reset_usage"), "all" to JsonPrimitive(true)) },
                outward = false,
            )
        }

        if (summary.alerts.isNotEmpty()) {
            Module {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Lamp(color = Signal.stop, lit = true, size = 10.dp)
                    Spacer(Modifier.width(Space.s))
                    Text("Alerts (${summary.alerts.size})", style = MuseType.phase, modifier = Modifier.weight(1f))
                    PageChip(
                        text = "Clear",
                        selected = false,
                        onClick = { runLockAction("action" to JsonPrimitive("clear_alerts")) },
                    )
                }
                summary.alerts.asReversed().take(5).forEach { alert ->
                    Text("${alert.code}: ${alert.message}", style = MuseType.small, color = palette.ink2)
                }
            }
        }
    }
}

@Composable
private fun LocalLimitGroupCard(
    title: String,
    usedSec: Int,
    limitMin: Int?,
    presets: List<Pair<Int, String>>,
    onPick: (Int) -> Unit,
) {
    val palette = LocalPalette.current
    val limitText = when (limitMin) {
        null -> "Unlimited"
        0 -> "Blocked"
        else -> "${limitMin}m/day"
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(palette.paper, ContinuousShape(8.dp))
            .padding(Space.s),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MuseType.note, modifier = Modifier.weight(1f))
            Text("${usedSec / 60}m / $limitText", style = MuseType.mono, color = palette.ink2)
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            presets.forEach { (mins, label) ->
                val selected = (mins < 0 && limitMin == null) || (mins >= 0 && limitMin == mins)
                PageChip(text = label, selected = selected, onClick = { onPick(mins) })
            }
        }
    }
}

/** Page 4: Parent Mode toggle, PIN change, & entry to the remote Parent Dashboard. */
@Composable
fun ParentSettingsPage(onOpenParentDashboard: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val parentMode by app.prefs.parentMode.collectAsState()
    val childLabel by app.prefs.parentChildLabel.collectAsState()
    val unreadAlerts by app.parentSync.unreadAlerts.collectAsState()
    val childPresence by app.parentSync.childPresence.collectAsState()

    LaunchedEffect(Unit) {
        app.parentSync.refreshPresence()
    }

    var showSwitchToParentPin by remember { mutableStateOf(false) }
    var showChangePin by remember { mutableStateOf(false) }
    var pinNotice by remember { mutableStateOf<String?>(null) }

    if (showSwitchToParentPin) {
        PinGateDialog(
            title = "Switch to Parent Mode",
            subtitle = "Enter the Owner PIN to switch this Child phone into Parent Mode.",
            onDismiss = { showSwitchToParentPin = false },
            onVerify = { pin ->
                val ok = PinAuth.verifyPin(app, pin, failAlertCode = "tamper_attempt:switch_to_parent")
                if (ok) {
                    showSwitchToParentPin = false
                    app.prefs.setParentMode(true)
                    app.appLock.onSwitchedToParentMode()
                }
                ok
            },
        )
    }

    if (showChangePin) {
        PinSetupDialog(
            title = "Change Owner PIN",
            description = "Set a new 4–8 digit PIN for Parent Mode and Child Mode controls on this phone.",
            onDismiss = { showChangePin = false },
            onSave = { pin ->
                if (PinAuth.savePin(app, pin)) {
                    showChangePin = false
                    pinNotice = "Owner PIN updated."
                }
            },
        )
    }

    SubPageFrame(title = "Parent Mode", onBack = onBack) {
        Module {
            Text("Device Role", style = MuseType.phase)
            Text(
                "Turn Parent Mode on only on your own phone. Switching a Child phone to Parent Mode requires the owner PIN.",
                style = MuseType.small,
                color = palette.ink2,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Use this phone as Parent phone", style = MuseType.note)
                    Text(
                        if (parentMode) "Parent Mode is On (PIN required on every open)" else "Off — this phone is a locked Child phone",
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                }
                Spacer(Modifier.width(Space.m))
                Switch(
                    checked = parentMode,
                    onCheckedChange = { enabled ->
                        if (enabled && !parentMode && PinAuth.hasPin(app)) {
                            showSwitchToParentPin = true
                        } else {
                            app.prefs.setParentMode(enabled)
                            if (enabled) app.appLock.onSwitchedToParentMode()
                        }
                    },
                )
            }
            ActionRow(
                title = if (PinAuth.hasPin(app)) "Change Owner PIN" else "Set Owner PIN",
                onClick = { showChangePin = true },
                outward = false,
            )
            pinNotice?.let { Text(it, style = MuseType.small, color = Signal.done) }
        }

        if (parentMode) {
            Module {
                Text("Remote Child Control", style = MuseType.phase)
                StatusRow(
                    name = childLabel,
                    ok = childPresence.isOnline,
                    value = childPresence.statusLabel,
                    onOff = childPresence.statusLabel,
                )
                val dashLabel = if (unreadAlerts > 0) {
                    "Open Parent Dashboard ($unreadAlerts alerts)"
                } else {
                    "Open Parent Dashboard"
                }
                Key(
                    text = dashLabel,
                    onClick = onOpenParentDashboard,
                    modifier = Modifier.fillMaxWidth(),
                    fill = if (unreadAlerts > 0) Signal.stop else Signal.hero,
                )
            }
        }
    }
}

/** Page 5: Built-in Server (Embedded Shizuku) — Wireless Debugging, Huawei Wi-Fi ADB, and USB fallback. */
@Composable
fun ServerPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()

    val shizukuState by app.virtualDisplay.shizuku.collectAsState()
    val embeddedRunning by app.virtualDisplay.embeddedRunning.collectAsState()
    val cleanRemovalState by app.appLock.cleanRemovalState.collectAsState()
    val externalInstalled = remember { app.virtualDisplay.isExternalShizukuInstalled }
    val adbCmd = remember { app.virtualDisplay.adbStartCommand }
    val supportsWireless = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    val mdns = remember(context) { AdbMdnsDiscovery(context) }
    val discoveredPairPort by mdns.pairingPort.collectAsState()
    val discoveredConnectPort by mdns.connectPort.collectAsState()
    DisposableEffect(mdns) {
        if (supportsWireless) mdns.start()
        onDispose { mdns.stop() }
    }

    var pairPortInput by remember { mutableStateOf("") }
    var pairCodeInput by remember { mutableStateOf("") }
    var connectPortInput by remember { mutableStateOf("") }
    var wirelessBusy by remember { mutableStateOf(false) }
    var wirelessOutcome by remember { mutableStateOf<EmbeddedAdbStarter.Outcome?>(null) }

    LaunchedEffect(discoveredPairPort) {
        if (discoveredPairPort != null) pairPortInput = discoveredPairPort.toString()
    }
    LaunchedEffect(discoveredConnectPort) {
        if (discoveredConnectPort != null) connectPortInput = discoveredConnectPort.toString()
    }

    val detectedWifiIp = remember { LocalAdbClient.detectLocalWifiIp() }
    var wifiIpInput by remember { mutableStateOf(detectedWifiIp) }
    var wifiPortInput by remember { mutableStateOf("5555") }
    var wifiBusy by remember { mutableStateOf(false) }
    var wifiOutcome by remember { mutableStateOf<EmbeddedAdbStarter.Outcome?>(null) }
    var copiedTcpip by remember { mutableStateOf(false) }
    var copiedUsb by remember { mutableStateOf(false) }

    fun copyText(label: String, value: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
    }

    val statusText = when {
        embeddedRunning -> "Running (built-in)"
        shizukuState == ShizukuState.READY -> "Running"
        shizukuState == ShizukuState.NEEDS_PERMISSION -> "Permission needed"
        else -> "Not running"
    }

    SubPageFrame(title = "Built-in Server (Shizuku)", onBack = onBack) {
        if (cleanRemovalState.isBlocked || cleanRemovalState.isComplete) {
            Module {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Lamp(
                        color = if (cleanRemovalState.isBlocked) Signal.stop else Signal.done,
                        lit = true,
                        size = 10.dp,
                    )
                    Spacer(Modifier.width(Space.s))
                    Text(
                        if (cleanRemovalState.isBlocked) {
                            "Pending Clean Removal (${cleanRemovalState.pendingPackages.size} apps/stores)"
                        } else {
                            "Clean Removal Verified Complete"
                        },
                        style = MuseType.phase,
                    )
                }
                Text(
                    if (cleanRemovalState.isBlocked) {
                        "Start or reconnect the Built-in Server below. MuseDive will automatically unsuspend all remaining apps and app stores and verify none stay stuck."
                    } else {
                        cleanRemovalState.message ?: "All suspended apps and app stores were automatically unsuspended and verified clear."
                    },
                    style = MuseType.small,
                    color = if (cleanRemovalState.isBlocked) Signal.stop else Signal.done,
                )
            }
        }

        // 1. Live Status
        Module {
            Text("Status", style = MuseType.phase)
            Text(
                "MuseDive includes its own built-in server — no separate Shizuku app is needed. It powers the hidden background screen and strong app locking.",
                style = MuseType.small,
                color = palette.ink2,
            )
            StatusRow(
                name = "Built-in server",
                ok = shizukuState == ShizukuState.READY,
                value = statusText,
                onOff = statusText,
            )
            Key(
                text = "Check Status Again",
                onClick = {
                    val state = app.virtualDisplay.refreshShizukuStatus()
                    if (state == ShizukuState.READY) {
                        app.virtualDisplay.ensureShellService()
                        if (app.appLock.hasPendingCleanRemoval() || app.appLock.hasSuspendedPackages()) {
                            app.appLock.retryPendingCleanRemovalAsync()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // 2. Wireless Debugging (Android 11+ / Samsung — no computer)
        if (supportsWireless) {
            Module {
                Text("Start Wirelessly (No Computer)", style = MuseType.phase)
                Text(
                    "For Android 11+ phones (like Samsung). Pair once with Wireless debugging, then after any reboot just turn on Wireless debugging and tap Start Wirelessly.",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                ActionRow(
                    title = "Open Developer options > Wireless debugging",
                    onClick = {
                        SettingsLinks.open(context, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    },
                )

                Text("Step 1: Pair once (first time only)", style = MuseType.note)
                Text(
                    if (discoveredPairPort != null) "Pairing port detected ($discoveredPairPort). Enter the 6-digit code from 'Pair device with pairing code'."
                    else "In Wireless debugging, tap 'Pair device with pairing code' (split-screen makes this easy), then enter the port and 6-digit code.",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    OutlinedTextField(
                        value = pairPortInput,
                        onValueChange = { pairPortInput = it.filter(Char::isDigit).take(5) },
                        label = { Text("Pairing port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = pairCodeInput,
                        onValueChange = { pairCodeInput = it.filter(Char::isDigit).take(6) },
                        label = { Text("6-digit code") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Key(
                    text = if (wirelessBusy) "Working…" else "Pair with Code",
                    enabled = !wirelessBusy && pairPortInput.isNotBlank() && pairCodeInput.length == 6,
                    onClick = {
                        val port = pairPortInput.toIntOrNull() ?: 0
                        wirelessBusy = true
                        wirelessOutcome = null
                        scope.launch {
                            wirelessOutcome = EmbeddedAdbStarter.pairWireless(context, port, pairCodeInput)
                            wirelessBusy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(Space.xs))
                Text("Step 2: Start built-in server", style = MuseType.note)
                Text(
                    if (discoveredConnectPort != null) "Wireless debugging port detected ($discoveredConnectPort). Tap Start Wirelessly."
                    else "Make sure Wireless debugging is switched On (port appears under IP address & Port).",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                OutlinedTextField(
                    value = connectPortInput,
                    onValueChange = { connectPortInput = it.filter(Char::isDigit).take(5) },
                    label = { Text("Wireless debugging port") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Key(
                    text = if (wirelessBusy) "Starting…" else "Start Wirelessly",
                    enabled = !wirelessBusy && connectPortInput.isNotBlank(),
                    fill = Signal.hero,
                    onClick = {
                        val port = connectPortInput.toIntOrNull() ?: 0
                        wirelessBusy = true
                        wirelessOutcome = null
                        scope.launch {
                            wirelessOutcome = EmbeddedAdbStarter.startOverWireless(context, port)
                            wirelessBusy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                wirelessOutcome?.let { res ->
                    Text(
                        res.message,
                        style = MuseType.small,
                        color = if (res.ok) Signal.done else Signal.stop,
                    )
                }
            }
        }

        // 3. Huawei / HarmonyOS Wi-Fi ADB (adb tcpip 5555)
        Module {
            Text("Huawei / HarmonyOS (Wi-Fi ADB)", style = MuseType.phase)
            Text(
                "Huawei phones don't have Wireless debugging pairing. Enabling Wi-Fi ADB keeps the built-in server running after you unplug the cable:\n" +
                    "1. Plug the phone into a computer once and run:  adb tcpip 5555\n" +
                    "2. Unplug the USB cable (keep Wi-Fi on).\n" +
                    "3. Check the IP and port below and tap Start over Wi-Fi (tap Allow on the first-time prompt).",
                style = MuseType.small,
                color = palette.ink2,
            )
            Key(
                text = if (copiedTcpip) "Copied: adb tcpip 5555" else "Copy: adb tcpip 5555",
                onClick = {
                    copyText("ADB tcpip command", "adb tcpip 5555")
                    copiedTcpip = true
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                OutlinedTextField(
                    value = wifiIpInput,
                    onValueChange = { wifiIpInput = it.trim() },
                    label = { Text("Phone Wi-Fi IP") },
                    singleLine = true,
                    modifier = Modifier.weight(1.6f),
                )
                OutlinedTextField(
                    value = wifiPortInput,
                    onValueChange = { wifiPortInput = it.filter(Char::isDigit).take(5) },
                    label = { Text("Port") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                PageChip("Wi-Fi IP ($detectedWifiIp)", wifiIpInput == detectedWifiIp) {
                    wifiIpInput = LocalAdbClient.detectLocalWifiIp()
                }
                PageChip("127.0.0.1", wifiIpInput == "127.0.0.1") {
                    wifiIpInput = "127.0.0.1"
                }
            }
            Key(
                text = if (wifiBusy) "Starting over Wi-Fi…" else "Start over Wi-Fi",
                enabled = !wifiBusy && wifiIpInput.isNotBlank() && wifiPortInput.isNotBlank(),
                fill = Signal.hero,
                onClick = {
                    val port = wifiPortInput.toIntOrNull() ?: 5555
                    wifiBusy = true
                    wifiOutcome = null
                    scope.launch {
                        wifiOutcome = EmbeddedAdbStarter.startOverWifiTcpip(context, wifiIpInput, port)
                        wifiBusy = false
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            wifiOutcome?.let { res ->
                Text(
                    res.message,
                    style = MuseType.small,
                    color = if (res.ok) Signal.done else Signal.stop,
                )
            }
        }

        // 4. USB Cable Fallback
        Module {
            Text("USB Cable Fallback (Computer)", style = MuseType.phase)
            Text(
                "You can also start the built-in server directly over USB from a computer:",
                style = MuseType.small,
                color = palette.ink2,
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(palette.paper, ContinuousShape(8.dp))
                    .padding(Space.m),
            ) {
                Text(adbCmd, style = MuseType.mono, color = palette.ink)
            }
            Key(
                text = if (copiedUsb) "Copied USB Command" else "Copy USB Start Command",
                onClick = {
                    copyText("MuseDive USB ADB command", adbCmd)
                    copiedUsb = true
                },
                modifier = Modifier.fillMaxWidth(),
            )

            if (externalInstalled && shizukuState == ShizukuState.NEEDS_PERMISSION) {
                Key(
                    text = stringResource(R.string.vdisplay_grant_shizuku),
                    onClick = { app.virtualDisplay.requestPermission() },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (externalInstalled && shizukuState == ShizukuState.NOT_RUNNING) {
                ActionRow(
                    title = "Open external Shizuku app (optional fallback)",
                    onClick = {
                        val intent = context.packageManager.getLaunchIntentForPackage(VirtualDisplayController.SHIZUKU_PACKAGE)
                        if (intent != null) {
                            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                    },
                )
            }
        }
    }
}

/** Page 6: Other Settings — Uninstall Lock, Owner PIN clean removal, Suspended-App Repair, and App Info. */
@Composable
fun OtherSettingsPage(
    setup: SetupState,
    onOpenServer: () -> Unit = {},
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    val parentMode by app.prefs.parentMode.collectAsState()
    val cleanRemovalState by app.appLock.cleanRemovalState.collectAsState()
    val shizukuState by app.virtualDisplay.shizuku.collectAsState()
    var deviceAdminActive by remember(setup) { mutableStateOf(app.appLock.isDeviceAdminActive()) }
    var deviceAdminNotice by remember { mutableStateOf<String?>(null) }
    var showUninstallDialog by remember { mutableStateOf(false) }
    var removingBusy by remember { mutableStateOf(false) }
    var repairBusy by remember { mutableStateOf(false) }
    var repairFeedback by remember { mutableStateOf<gg.neighbor.musedive.applock.AppLockController.CleanRemovalResult?>(null) }
    var blockedResult by remember { mutableStateOf<gg.neighbor.musedive.applock.AppLockController.CleanRemovalResult?>(null) }
    var pinInput by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }

    val deviceAdminLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        app.appLock.clearDeviceAdminActivation()
        val activeNow = app.appLock.isDeviceAdminActive()
        deviceAdminActive = activeNow
        deviceAdminNotice = if (activeNow) {
            "Uninstall lock is now On."
        } else {
            "Uninstall lock did not turn on — tap Activate on the system prompt to enable it."
        }
    }

    fun launchSystemUninstall() {
        val del = Intent(Intent.ACTION_DELETE, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(del) }
    }

    blockedResult?.let { blocked ->
        val sample = blocked.remainingSuspendedPackages.take(5).joinToString(", ")
        val extra = (blocked.remainingSuspendedPackages.size - 5).coerceAtLeast(0)
        AlertDialog(
            onDismissRequest = { blockedResult = null },
            title = {
                Text(
                    if (blocked.serverWasOffline) "Clean Removal Blocked — Server Offline"
                    else "Clean Removal Blocked — Apps Still Suspended",
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    Text(
                        if (blocked.serverWasOffline) {
                            "Built-in Server (Shizuku / ADB shell) is offline, so MuseDive cannot unsuspend or verify ${blocked.remainingSuspendedCount} app(s)/store(s). Do NOT uninstall yet or suspended apps and app stores will remain stuck. Reconnect Built-in Server and MuseDive will automatically finish unsuspending them."
                        } else {
                            "${blocked.remainingSuspendedCount} app(s)/store(s) still report suspended after retry. Do NOT uninstall until all packages verify unsuspended."
                        },
                        style = MuseType.small,
                    )
                    if (sample.isNotBlank()) {
                        Text(
                            "Pending: $sample" + if (extra > 0) " +$extra more" else "",
                            style = MuseType.mono,
                            color = Signal.stop,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    blockedResult = null
                    onOpenServer()
                }) { Text("Open Built-in Server") }
            },
            dismissButton = {
                TextButton(onClick = { blockedResult = null }) { Text("Close") }
            },
        )
    }

    if (showUninstallDialog) {
        val needsPin = !parentMode && app.appLock.hasOwnerPin()
        AlertDialog(
            onDismissRequest = {
                if (!removingBusy) {
                    showUninstallDialog = false
                    pinInput = ""
                    pinError = null
                }
            },
            title = { Text("Owner Remove & Uninstall") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    Text(
                        if (removingBusy) "Unsuspending all apps & app stores and verifying OS state…"
                        else if (needsPin) "Enter the Owner PIN to pause protection, unsuspend ALL locked apps and app stores, verify nothing stays suspended, remove Uninstall Lock, and uninstall MuseDive."
                        else "This will unsuspend ALL apps and app stores MuseDive suspended, verify nothing stays suspended, remove Uninstall Lock, and open Uninstall.",
                        style = MuseType.small,
                    )
                    if (needsPin && !removingBusy) {
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { pinInput = it.filter(Char::isDigit).take(8); pinError = null },
                            label = { Text("Owner PIN") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                        )
                    }
                    pinError?.let { Text(it, style = MuseType.small, color = Signal.stop) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !removingBusy,
                    onClick = {
                        removingBusy = true
                        pinError = null
                        val enteredPin = if (needsPin) pinInput else null
                        scope.launch {
                            val res = app.appLock.prepareCleanRemovalSuspend(enteredPin)
                            removingBusy = false
                            if (!res.pinValid) {
                                pinError = "Incorrect Owner PIN"
                                pinInput = ""
                            } else {
                                showUninstallDialog = false
                                pinInput = ""
                                pinError = null
                                deviceAdminActive = app.appLock.isDeviceAdminActive()
                                if (res.complete) {
                                    launchSystemUninstall()
                                } else {
                                    blockedResult = res
                                }
                            }
                        }
                    },
                ) {
                    Text(if (removingBusy) "Verifying…" else "Remove & Uninstall")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !removingBusy,
                    onClick = {
                        showUninstallDialog = false
                        pinInput = ""
                        pinError = null
                    },
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    SubPageFrame(title = "Other Settings", onBack = onBack) {
        if (cleanRemovalState.isBlocked || cleanRemovalState.isComplete) {
            Module {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Lamp(
                        color = if (cleanRemovalState.isBlocked) Signal.stop else Signal.done,
                        lit = true,
                        size = 10.dp,
                    )
                    Spacer(Modifier.width(Space.s))
                    Text(
                        if (cleanRemovalState.isBlocked) "Clean Removal Blocked"
                        else "Clean Removal Complete",
                        style = MuseType.phase,
                    )
                }
                Text(
                    cleanRemovalState.message ?: if (cleanRemovalState.isBlocked) {
                        "Reconnect Built-in Server (Shizuku) before uninstalling so suspended apps and app stores are not left stuck."
                    } else {
                        "All apps and app stores are verified unsuspended. Safe to uninstall."
                    },
                    style = MuseType.small,
                    color = if (cleanRemovalState.isBlocked) Signal.stop else Signal.done,
                )
                if (cleanRemovalState.isBlocked) {
                    if (cleanRemovalState.pendingPackages.isNotEmpty()) {
                        val sample = cleanRemovalState.pendingPackages.take(5).joinToString(", ")
                        val extra = (cleanRemovalState.pendingPackages.size - 5).coerceAtLeast(0)
                        Text(
                            "Pending (${cleanRemovalState.pendingPackages.size}): $sample" +
                                if (extra > 0) " +$extra more" else "",
                            style = MuseType.mono,
                            color = palette.ink2,
                        )
                    }
                    Key(
                        text = "Open Built-in Server (Shizuku)",
                        onClick = onOpenServer,
                        modifier = Modifier.fillMaxWidth(),
                        fill = Signal.hero,
                    )
                    Key(
                        text = if (repairBusy) "Retrying Unsuspend…" else "Retry Unsuspend All Now",
                        enabled = !repairBusy,
                        onClick = {
                            repairBusy = true
                            scope.launch {
                                repairFeedback = app.appLock.retryPendingCleanRemovalSuspend()
                                repairBusy = false
                                deviceAdminActive = app.appLock.isDeviceAdminActive()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (!parentMode) {
            Module {
                Text("Uninstall Protection", style = MuseType.phase)
                Text(
                    "Prevents uninstalling MuseDive from Android Settings without the Owner PIN.",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                StatusRow(
                    name = "Uninstall lock",
                    ok = deviceAdminActive,
                    value = if (deviceAdminActive) stringResource(R.string.state_on) else stringResource(R.string.state_off),
                    onOff = if (deviceAdminActive) stringResource(R.string.state_on) else stringResource(R.string.state_off),
                )
                deviceAdminNotice?.let { notice ->
                    Text(
                        notice,
                        style = MuseType.small,
                        color = if (deviceAdminActive) Signal.done else Signal.stop,
                    )
                }
                if (!deviceAdminActive) {
                    Key(
                        text = "Enable Uninstall Lock",
                        onClick = {
                            deviceAdminNotice = null
                            app.appLock.allowDeviceAdminActivation()
                            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, MuseDeviceAdminReceiver.component(context))
                                putExtra(
                                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                    "Protects MuseDive from accidental removal without the Owner PIN.",
                                )
                            }
                            runCatching { deviceAdminLauncher.launch(intent) }
                                .onFailure { err ->
                                    app.appLock.clearDeviceAdminActivation()
                                    deviceAdminNotice = "Could not open Uninstall lock prompt: ${err.message ?: err.javaClass.simpleName}"
                                }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        Module {
            Text("Repair Suspended Apps", style = MuseType.phase)
            Text(
                "Unsuspend every app and app store (Play Store, AppGallery, Honor AppMarket) suspended by MuseDive without uninstalling. Requires Built-in Server (Shizuku) to be running.",
                style = MuseType.small,
                color = palette.ink2,
            )
            StatusRow(
                name = "Built-in server",
                ok = shizukuState == ShizukuState.READY,
                value = if (shizukuState == ShizukuState.READY) "Running" else "Offline",
                onOff = if (shizukuState == ShizukuState.READY) "Running" else "Offline",
            )
            Key(
                text = if (repairBusy) "Unsuspending & Verifying…" else "Unsuspend All Apps & Stores (Repair)",
                enabled = !repairBusy,
                onClick = {
                    repairBusy = true
                    scope.launch {
                        repairFeedback = app.appLock.repairSuspendedAppsSuspend()
                        repairBusy = false
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (shizukuState != ShizukuState.READY) {
                ActionRow(
                    title = "Open Built-in Server (Shizuku) to reconnect",
                    onClick = onOpenServer,
                    outward = false,
                )
            }
            repairFeedback?.let { res ->
                Text(
                    res.message,
                    style = MuseType.small,
                    color = if (res.complete) Signal.done else Signal.stop,
                )
            }
        }

        Module {
            Text("Owner Removal & App Info", style = MuseType.phase)
            Text(
                "To uninstall MuseDive cleanly and verify all suspended apps and app stores are restored first, use Owner Remove below.",
                style = MuseType.small,
                color = palette.ink2,
            )
            ActionRow(
                title = "Owner Remove & Uninstall (PIN)",
                onClick = { showUninstallDialog = true },
            )
            ActionRow(
                title = "Open Android App Info",
                onClick = { SettingsLinks.open(context, SettingsLinks.appInfo(context)) },
            )
            Text(
                "MuseDive ${BuildConfig.VERSION_NAME}",
                style = MuseType.small,
                color = palette.ink2,
            )
        }
    }
}
