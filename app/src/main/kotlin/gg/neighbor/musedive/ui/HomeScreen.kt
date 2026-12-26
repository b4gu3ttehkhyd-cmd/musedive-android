// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.R
import gg.neighbor.musedive.applock.MuseDeviceAdminReceiver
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
import gg.neighbor.musedive.vdisplay.VirtualDisplayController
import gg.neighbor.musedive.vdisplay.VirtualDisplayController.DisplayState
import gg.neighbor.musedive.vdisplay.VirtualDisplayController.ShizukuState

/** Minimal background controller screen: one Start/Stop button, clear Running/Stopped status, and essential setup. */
@Composable
fun HomeScreen(setup: SetupState, onPair: () -> Unit, onParentDashboard: () -> Unit = {}) {
    val context = LocalContext.current
    val app = context.museDive
    val link by app.status.link.collectAsState()
    val working by app.status.working.collectAsState()
    val running by MuseLinkService.running.collectAsState()
    val backgroundDisplay by app.prefs.backgroundDisplay.collectAsState()
    val parentMode by app.prefs.parentMode.collectAsState()
    val parentAlerts by app.parentSync.unreadAlerts.collectAsState()
    val shizukuState by app.virtualDisplay.shizuku.collectAsState()
    val embeddedRunning by app.virtualDisplay.embeddedRunning.collectAsState()
    val displayState by app.virtualDisplay.displayState.collectAsState()
    val virtualError by app.virtualDisplay.error.collectAsState()
    var deviceAdminActive by remember(setup) { mutableStateOf(app.appLock.isDeviceAdminActive()) }
    var deviceAdminNotice by remember { mutableStateOf<String?>(null) }
    var adbCopied by remember { mutableStateOf(false) }
    var showUninstallDialog by remember { mutableStateOf(false) }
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

    if (showUninstallDialog) {
        val needsPin = app.appLock.hasOwnerPin()
        AlertDialog(
            onDismissRequest = {
                showUninstallDialog = false
                pinInput = ""
                pinError = null
            },
            title = { Text("Owner Remove & Uninstall") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    Text(
                        if (needsPin) "Enter the Owner PIN to pause protection, unsuspend locked apps, remove Device Admin, and uninstall MuseDive."
                        else "This will pause protection, unsuspend locked apps, remove Device Admin, and open Uninstall.",
                        style = MuseType.small,
                    )
                    if (needsPin) {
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
                TextButton(onClick = {
                    val ok = app.appLock.prepareCleanRemoval(if (needsPin) pinInput else null)
                    if (!ok) {
                        pinError = "Incorrect Owner PIN"
                        pinInput = ""
                    } else {
                        showUninstallDialog = false
                        pinInput = ""
                        pinError = null
                        val del = Intent(Intent.ACTION_DELETE, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(del) }
                    }
                }) {
                    Text("Remove & Uninstall")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showUninstallDialog = false
                    pinInput = ""
                    pinError = null
                }) {
                    Text("Cancel")
                }
            },
        )
    }

    ControllerHome(
        setup = setup,
        running = running,
        link = link,
        working = working,
        backgroundDisplay = backgroundDisplay,
        shizukuState = shizukuState,
        displayState = displayState,
        virtualError = virtualError,
        showProtection = true,
        deviceAdminActive = deviceAdminActive,
        deviceAdminNotice = deviceAdminNotice,
        embeddedRunning = embeddedRunning,
        externalShizukuInstalled = app.virtualDisplay.isExternalShizukuInstalled,
        adbStartCommand = app.virtualDisplay.adbStartCommand,
        adbCopied = adbCopied,
        parentMode = parentMode,
        parentAlertCount = parentAlerts,
        onToggle = {
            if (running) {
                MuseLinkService.quit(context)
            } else {
                MuseLinkService.start(context)
            }
        },
        onBackgroundDisplayChange = { enabled ->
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
        onGrantShizuku = {
            if (!app.virtualDisplay.requestPermission()) {
                val intent = context.packageManager.getLaunchIntentForPackage(VirtualDisplayController.SHIZUKU_PACKAGE)
                if (intent != null) {
                    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            }
        },
        onOpenShizuku = {
            val intent = context.packageManager.getLaunchIntentForPackage(VirtualDisplayController.SHIZUKU_PACKAGE)
            if (intent != null) {
                runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        },
        onCopyAdbCommand = {
            val cmd = app.virtualDisplay.adbStartCommand
            val cm = context.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("MuseDive ADB command", cmd))
            adbCopied = true
        },
        onEnableDeviceAdmin = {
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
        onOwnerUninstall = { showUninstallDialog = true },
        onParentModeChange = { enabled -> app.prefs.setParentMode(enabled) },
        onOpenParentDashboard = onParentDashboard,
        onPair = onPair,
        onOpenAccessibility = { SettingsLinks.open(context, SettingsLinks.accessibility()) },
        onOpenAppInfo = { SettingsLinks.open(context, SettingsLinks.appInfo(context)) },
        onAgree = { app.prefs.setAgreed(true) },
    )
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
