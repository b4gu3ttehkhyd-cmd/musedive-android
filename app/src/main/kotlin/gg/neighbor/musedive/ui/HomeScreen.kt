// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.R
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.ui.theme.ActionRow
import gg.neighbor.musedive.ui.theme.Key
import gg.neighbor.musedive.ui.theme.Lamp
import gg.neighbor.musedive.ui.theme.LocalPalette
import gg.neighbor.musedive.ui.theme.Module
import gg.neighbor.musedive.ui.theme.MuseType
import gg.neighbor.musedive.ui.theme.Signal
import gg.neighbor.musedive.ui.theme.Space
import gg.neighbor.musedive.ui.theme.StatusRow
import gg.neighbor.musedive.vdisplay.VirtualDisplayController.DisplayState
import gg.neighbor.musedive.vdisplay.VirtualDisplayController.ShizukuState
import kotlinx.coroutines.launch

/** Simple home screen: easy-to-find Start/Stop button and clean menu entries into each settings page. */
@Composable
fun HomeScreen(
    setup: SetupState,
    onPair: () -> Unit,
    onOpenPage: (Screen) -> Unit = {},
    onLockChildMode: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val link by app.status.link.collectAsState()
    val working by app.status.working.collectAsState()
    val running by MuseLinkService.running.collectAsState()
    val backgroundDisplay by app.prefs.backgroundDisplay.collectAsState()
    val parentMode by app.prefs.parentMode.collectAsState()
    val parentAlerts by app.parentSync.unreadAlerts.collectAsState()
    val parentChildPresence by app.parentSync.childPresence.collectAsState()
    val shizukuState by app.virtualDisplay.shizuku.collectAsState()
    val embeddedRunning by app.virtualDisplay.embeddedRunning.collectAsState()
    val displayState by app.virtualDisplay.displayState.collectAsState()
    val cleanRemovalState by app.appLock.cleanRemovalState.collectAsState()
    val scope = rememberCoroutineScope()
    var retryingClean by remember { mutableStateOf(false) }
    val deviceAdminActive = remember(setup) { app.appLock.isDeviceAdminActive() }
    val lockSummary = remember(setup, parentMode) { app.appLock.readLocalSummary() }
    var showServicePinDialog by remember { mutableStateOf(false) }

    val canStart = if (parentMode) setup.agreed && setup.paired else setup.essentials
    val needsPair = !setup.paired || link == AppStatus.Link.PairAgain
    val lampColor = when {
        !running -> Signal.socket
        link == AppStatus.Link.Ready -> Signal.done
        link == AppStatus.Link.PairAgain || link == AppStatus.Link.NotPaired -> Signal.stop
        else -> Signal.hero
    }
    val statusTitle = stringResource(if (running) R.string.controller_running else R.string.controller_stopped)
    val statusDetail = when {
        !running && !setup.agreed -> "Tap Agree below to finish setup."
        !running && !canStart -> "Open Connection & Start to finish setup."
        !running -> stringResource(R.string.controller_stopped_hint)
        working -> stringResource(R.string.controller_working)
        link == AppStatus.Link.Ready -> stringResource(R.string.controller_connected)
        link is AppStatus.Link.Retrying -> stringResource(R.string.controller_reconnecting)
        link == AppStatus.Link.PairAgain -> stringResource(R.string.link_pair_again)
        link == AppStatus.Link.NotPaired -> stringResource(R.string.link_not_paired)
        else -> stringResource(R.string.controller_connecting)
    }

    val connectionSummary = when {
        needsPair -> "Not paired — tap to pair"
        !setup.accessibility && !parentMode -> "Paired • Accessibility is off"
        running && link == AppStatus.Link.Ready -> "Connected to Muse"
        running -> "Connecting…"
        else -> "Paired • Ready to start"
    }
    val displaySummary = when {
        !backgroundDisplay -> "Real screen only"
        displayState == DisplayState.ACTIVE -> "Hidden screen active"
        displayState == DisplayState.ACTIVE_COMPAT -> "Hidden screen active (compat)"
        shizukuState != ShizukuState.READY -> "On • Needs Built-in Server"
        else -> "Hidden screen enabled"
    }
    val appLockSummary = when {
        parentMode -> "Managed from Parent Mode"
        else -> {
            val base = if (!lockSummary.enabled) {
                "Paused"
            } else {
                val g = lockSummary.gamesLimitMin?.let { "${it}m" } ?: "Unlimited"
                val s = lockSummary.socialLimitMin?.let { "${it}m" } ?: "Unlimited"
                "On • Games $g, Social $s"
            }
            val sched = lockSummary.schedule
            if (sched.enabled) "$base • Night ${sched.nightLockTime}–${sched.morningUnlockTime}" else base
        }
    }
    val parentSummary = when {
        parentMode && parentAlerts > 0 -> "Child ${parentChildPresence.statusLabel} • $parentAlerts new alerts"
        parentMode -> "Child ${parentChildPresence.statusLabel} • Open Parent Dashboard"
        else -> "Off (Child phone • PIN required)"
    }
    val serverSummary = when {
        embeddedRunning -> "Running (built-in)"
        shizukuState == ShizukuState.READY -> "Running"
        else -> "Not running — tap to start wirelessly or by USB"
    }
    val otherSummary = when {
        cleanRemovalState.isBlocked ->
            "Clean removal blocked • ${cleanRemovalState.pendingPackages.size} app(s)/store(s) pending"
        parentMode -> "Owner removal, repair & app info"
        else -> "Uninstall lock: ${if (deviceAdminActive) "On" else "Off"} • Repair & removal"
    }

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

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(horizontal = Space.side, vertical = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.l),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.app_name),
                    style = MuseType.brand,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                if (parentMode) {
                    Text("Parent", style = MuseType.mono, color = Signal.hero)
                } else if (onLockChildMode != null) {
                    Text("Owner Unlocked", style = MuseType.mono, color = Signal.stop)
                }
            }

            if (cleanRemovalState.isBlocked) {
                Module {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Lamp(color = Signal.stop, lit = true, size = 10.dp)
                        Spacer(Modifier.width(Space.s))
                        Text("Clean Removal Blocked — Apps Still Suspended", style = MuseType.phase)
                    }
                    Text(
                        cleanRemovalState.message
                            ?: "Reconnect Built-in Server (Shizuku) before uninstalling so suspended apps and app stores are not left stuck.",
                        style = MuseType.small,
                        color = Signal.stop,
                    )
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
                        onClick = { onOpenPage(Screen.SERVER) },
                        modifier = Modifier.fillMaxWidth(),
                        fill = Signal.hero,
                    )
                    Key(
                        text = if (retryingClean) "Retrying Unsuspend…" else "Retry Unsuspend All Now",
                        enabled = !retryingClean,
                        onClick = {
                            retryingClean = true
                            scope.launch {
                                app.appLock.retryPendingCleanRemovalSuspend()
                                retryingClean = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (onLockChildMode != null) {
                Module {
                    Text("Child Mode Unlocked (Parent Setup)", style = MuseType.phase)
                    Text(
                        "Settings are visible only until you lock Child Mode or leave the app.",
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                    Key(
                        text = "Finish & Lock Child Mode",
                        onClick = onLockChildMode,
                        modifier = Modifier.fillMaxWidth(),
                        fill = Signal.hero,
                    )
                }
            }

            // Easy-to-find Start / Stop card
            Module {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Lamp(color = lampColor, lit = running, size = 12.dp)
                    Spacer(Modifier.width(Space.m))
                    Text(statusTitle, style = MuseType.phase)
                }
                Text(statusDetail, style = MuseType.note, color = palette.ink2)
                Spacer(Modifier.height(Space.s))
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
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                    fill = if (running) Signal.stop else Signal.hero,
                    enabled = running || canStart,
                    style = MuseType.button,
                )
                if (!setup.agreed) {
                    Text(
                        stringResource(R.string.controller_disclosure_summary),
                        style = MuseType.small,
                        color = palette.ink2,
                        modifier = Modifier.padding(top = Space.s),
                    )
                    Key(
                        text = stringResource(R.string.agree),
                        onClick = { app.prefs.setAgreed(true) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (setup.agreed && needsPair) {
                    Key(
                        text = stringResource(R.string.controller_pair_action),
                        onClick = onPair,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Clean settings menu: tap into each area
            Module {
                HomeMenuRow(
                    title = "Connection & Start",
                    summary = connectionSummary,
                    ok = !needsPair && (parentMode || setup.accessibility),
                    onClick = { onOpenPage(Screen.CONNECTION) },
                )
                HomeMenuRow(
                    title = "Display Control",
                    summary = displaySummary,
                    ok = !backgroundDisplay || displayState == DisplayState.ACTIVE || displayState == DisplayState.ACTIVE_COMPAT,
                    onClick = { onOpenPage(Screen.DISPLAY) },
                )
                HomeMenuRow(
                    title = "App Locking & Groups",
                    summary = appLockSummary,
                    ok = parentMode || lockSummary.enabled,
                    alert = !parentMode && lockSummary.alerts.isNotEmpty(),
                    onClick = { onOpenPage(Screen.APP_LOCK) },
                )
                HomeMenuRow(
                    title = "Parent Mode",
                    summary = parentSummary,
                    ok = parentMode,
                    alert = parentMode && parentAlerts > 0,
                    onClick = { onOpenPage(Screen.PARENT_SETTINGS) },
                )
                HomeMenuRow(
                    title = "Built-in Server (Shizuku)",
                    summary = serverSummary,
                    ok = shizukuState == ShizukuState.READY,
                    onClick = { onOpenPage(Screen.SERVER) },
                )
                HomeMenuRow(
                    title = "Other Settings",
                    summary = otherSummary,
                    ok = !cleanRemovalState.isBlocked && (parentMode || deviceAdminActive),
                    alert = cleanRemovalState.isBlocked,
                    onClick = { onOpenPage(Screen.OTHER) },
                )
            }
        }
    }
}

@Composable
internal fun ControllerHome(
    setup: SetupState,
    running: Boolean,
    link: AppStatus.Link,
    working: Boolean,
    backgroundDisplay: Boolean = false,
    shizukuState: ShizukuState = ShizukuState.NOT_RUNNING,
    displayState: DisplayState = DisplayState.OFF,
    virtualError: String? = null,
    showProtection: Boolean = false,
    deviceAdminActive: Boolean = false,
    deviceAdminNotice: String? = null,
    embeddedRunning: Boolean = false,
    externalShizukuInstalled: Boolean = true,
    adbStartCommand: String? = null,
    adbCopied: Boolean = false,
    parentMode: Boolean = false,
    parentAlertCount: Int = 0,
    onToggle: () -> Unit,
    onBackgroundDisplayChange: (Boolean) -> Unit = {},
    onGrantShizuku: () -> Unit = {},
    onOpenShizuku: () -> Unit = {},
    onCopyAdbCommand: () -> Unit = {},
    onEnableDeviceAdmin: () -> Unit = {},
    onOwnerUninstall: () -> Unit = {},
    onParentModeChange: (Boolean) -> Unit = {},
    onOpenParentDashboard: () -> Unit = {},
    onPair: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onAgree: () -> Unit,
) {
    val palette = LocalPalette.current
    val needsPair = !setup.paired || link == AppStatus.Link.PairAgain
    val lampColor = when {
        !running -> Signal.socket
        link == AppStatus.Link.Ready -> Signal.done
        link == AppStatus.Link.PairAgain || link == AppStatus.Link.NotPaired -> Signal.stop
        else -> Signal.hero
    }
    val statusTitle = stringResource(if (running) R.string.controller_running else R.string.controller_stopped)
    val canStart = if (parentMode) setup.agreed && setup.paired else setup.essentials
    val statusDetail = when {
        !running && !canStart -> stringResource(R.string.controller_setup_hint)
        !running -> stringResource(R.string.controller_stopped_hint)
        working -> stringResource(R.string.controller_working)
        link == AppStatus.Link.Ready -> stringResource(R.string.controller_connected)
        link == AppStatus.Link.Connecting || link == AppStatus.Link.Off -> stringResource(R.string.controller_connecting)
        link is AppStatus.Link.Retrying -> stringResource(R.string.controller_reconnecting)
        link == AppStatus.Link.PairAgain -> stringResource(R.string.link_pair_again)
        link == AppStatus.Link.NotPaired -> stringResource(R.string.link_not_paired)
        else -> stringResource(R.string.controller_connecting)
    }
    val connectionValue = when {
        needsPair -> stringResource(R.string.controller_status_not_paired)
        running && link == AppStatus.Link.Ready -> stringResource(R.string.controller_status_connected)
        running && link is AppStatus.Link.Retrying -> stringResource(R.string.controller_status_reconnecting)
        running -> stringResource(R.string.controller_status_connecting)
        else -> stringResource(R.string.controller_status_paired)
    }
    val connectionOk = !needsPair && (!running || link == AppStatus.Link.Ready)
    val retryReason = (link as? AppStatus.Link.Retrying)?.reason.takeIf { running }

    val displayModeText = when {
        !backgroundDisplay -> stringResource(R.string.vdisplay_mode_real)
        shizukuState == ShizukuState.NOT_INSTALLED -> stringResource(R.string.vdisplay_mode_not_installed)
        shizukuState == ShizukuState.NOT_RUNNING -> stringResource(R.string.vdisplay_mode_not_running)
        shizukuState == ShizukuState.NEEDS_PERMISSION -> stringResource(R.string.vdisplay_mode_needs_perm)
        displayState == DisplayState.ACTIVE -> stringResource(R.string.vdisplay_mode_active)
        displayState == DisplayState.ACTIVE_COMPAT -> stringResource(R.string.vdisplay_mode_active_compat)
        displayState == DisplayState.STARTING -> stringResource(R.string.vdisplay_mode_starting)
        displayState == DisplayState.ERROR -> stringResource(R.string.vdisplay_mode_error)
        else -> stringResource(R.string.vdisplay_mode_real)
    }
    val shizukuValue = when (shizukuState) {
        ShizukuState.READY -> stringResource(R.string.vdisplay_shizuku_ready)
        ShizukuState.NEEDS_PERMISSION -> stringResource(R.string.vdisplay_shizuku_needs_perm)
        ShizukuState.NOT_RUNNING -> stringResource(R.string.vdisplay_shizuku_not_running)
        ShizukuState.NOT_INSTALLED -> stringResource(R.string.vdisplay_shizuku_not_installed)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(horizontal = Space.side, vertical = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.l),
        ) {
            Text(
                stringResource(R.string.app_name),
                style = MuseType.brand,
                modifier = Modifier.semantics { heading() },
            )

            Module {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Lamp(color = lampColor, lit = running, size = 12.dp)
                    Spacer(Modifier.width(Space.m))
                    Text(statusTitle, style = MuseType.phase)
                }
                Text(statusDetail, style = MuseType.note, color = palette.ink2)
                retryReason?.let {
                    Text(stringResource(R.string.link_retrying_reason, it), style = MuseType.small, color = palette.ink2)
                }
                Spacer(Modifier.height(Space.s))
                Key(
                    text = stringResource(if (running) R.string.controller_stop else R.string.controller_start),
                    onClick = onToggle,
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                    fill = if (running) Signal.stop else Signal.hero,
                    enabled = running || canStart,
                    style = MuseType.button,
                )
            }

            Module {
                StatusRow(
                    name = stringResource(R.string.controller_status_connection),
                    ok = connectionOk,
                    value = connectionValue,
                    onOff = connectionValue,
                )
                if (needsPair) {
                    Key(
                        text = stringResource(R.string.controller_pair_action),
                        onClick = onPair,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                StatusRow(
                    name = stringResource(R.string.controller_status_accessibility),
                    ok = setup.accessibility,
                    value = stringResource(if (setup.accessibility) R.string.state_on else R.string.state_off),
                    onOff = stringResource(if (setup.accessibility) R.string.state_on else R.string.state_off),
                )
                if (!setup.accessibility && !parentMode) {
                    Key(
                        text = stringResource(R.string.controller_open_a11y),
                        onClick = onOpenAccessibility,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    ActionRow(
                        title = stringResource(R.string.controller_restricted_help),
                        onClick = onOpenAppInfo,
                    )
                }

                if (!parentMode) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = Space.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.vdisplay_toggle), style = MuseType.note)
                            Text(displayModeText, style = MuseType.small, color = palette.ink2)
                        }
                        Spacer(Modifier.width(Space.m))
                        Switch(checked = backgroundDisplay, onCheckedChange = onBackgroundDisplayChange)
                    }

                    if (backgroundDisplay) {
                        val serverRowLabel = if (showProtection && !externalShizukuInstalled) {
                            "Embedded server"
                        } else {
                            stringResource(R.string.vdisplay_shizuku_label)
                        }
                        val serverRowValue = when {
                            showProtection && embeddedRunning -> "Running (embedded)"
                            else -> shizukuValue
                        }
                        StatusRow(
                            name = serverRowLabel,
                            ok = shizukuState == ShizukuState.READY && displayState != DisplayState.ERROR,
                            value = serverRowValue,
                            onOff = serverRowValue,
                            raw = virtualError?.takeIf { displayState == DisplayState.ERROR },
                        )
                        if (shizukuState == ShizukuState.NEEDS_PERMISSION) {
                            Key(
                                text = stringResource(R.string.vdisplay_grant_shizuku),
                                onClick = onGrantShizuku,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else if (shizukuState == ShizukuState.NOT_RUNNING && (!showProtection || externalShizukuInstalled)) {
                            Key(
                                text = stringResource(R.string.vdisplay_open_shizuku),
                                onClick = onOpenShizuku,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                if (showProtection) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = Space.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Parent Mode", style = MuseType.note)
                            Text(
                                if (parentMode) "Control & monitor the child's phone via Tofu/Muse"
                                else "Turn on only on the owner's phone",
                                style = MuseType.small,
                                color = palette.ink2,
                            )
                        }
                        Spacer(Modifier.width(Space.m))
                        Switch(checked = parentMode, onCheckedChange = onParentModeChange)
                    }

                    if (parentMode) {
                        val dashLabel = if (parentAlertCount > 0) {
                            "Open Parent Dashboard ($parentAlertCount alerts)"
                        } else {
                            "Open Parent Dashboard"
                        }
                        Key(
                            text = dashLabel,
                            onClick = onOpenParentDashboard,
                            modifier = Modifier.fillMaxWidth(),
                            fill = if (parentAlertCount > 0) Signal.stop else Signal.hero,
                        )
                    } else {
                        if (!backgroundDisplay) {
                            val embValue = when {
                                embeddedRunning -> "Running (embedded)"
                                shizukuState == ShizukuState.READY -> "Running"
                                else -> "Not running (ADB once)"
                            }
                            StatusRow(
                                name = "Embedded server",
                                ok = shizukuState == ShizukuState.READY,
                                value = embValue,
                                onOff = embValue,
                            )
                        }
                        if (shizukuState != ShizukuState.READY && !adbStartCommand.isNullOrBlank()) {
                            Text(
                                "Start built-in server once via PC ADB (unplug after):\n$adbStartCommand",
                                style = MuseType.small,
                                color = palette.ink2,
                            )
                            Key(
                                text = if (adbCopied) "Copied ADB Command" else "Copy ADB Start Command",
                                onClick = onCopyAdbCommand,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        StatusRow(
                            name = "Uninstall lock (Device Admin)",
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
                                onClick = onEnableDeviceAdmin,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        ActionRow(
                            title = "Owner Remove / Uninstall (PIN)",
                            onClick = onOwnerUninstall,
                        )
                    }
                }

                if (!setup.agreed) {
                    Text(
                        stringResource(R.string.controller_disclosure_summary),
                        style = MuseType.small,
                        color = palette.ink2,
                        modifier = Modifier.padding(top = Space.s),
                    )
                    Key(
                        text = stringResource(R.string.agree),
                        onClick = onAgree,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
