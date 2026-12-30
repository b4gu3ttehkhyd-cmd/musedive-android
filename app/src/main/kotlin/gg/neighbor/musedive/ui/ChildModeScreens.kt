// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppPrefs.DeviceRole
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.MuseDiveApp
import gg.neighbor.musedive.applock.AppLockController.ChildTimeItem
import gg.neighbor.musedive.core.command.OwnerPinCrypto
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.ui.theme.ContinuousShape
import gg.neighbor.musedive.ui.theme.Key
import gg.neighbor.musedive.ui.theme.Lamp
import gg.neighbor.musedive.ui.theme.LocalPalette
import gg.neighbor.musedive.ui.theme.Module
import gg.neighbor.musedive.ui.theme.MuseType
import gg.neighbor.musedive.ui.theme.Signal
import gg.neighbor.musedive.ui.theme.Space
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Shared Owner PIN verification & setup for Child Mode, Start/Stop gating, and Parent Mode. */
internal object PinAuth {
    fun hasPin(app: MuseDiveApp): Boolean = app.appLock.hasOwnerPin() || app.prefs.hasParentPin()

    fun savePin(app: MuseDiveApp, pin: String): Boolean {
        val clean = pin.trim()
        if (clean.length !in 4..8 || !clean.all(Char::isDigit)) return false
        val salt = OwnerPinCrypto.createSaltHex()
        val hash = OwnerPinCrypto.hashPin(clean, salt)
        app.prefs.saveParentPin(salt, hash)
        app.appLock.setOwnerPin(clean)
        return true
    }

    fun verifyPin(app: MuseDiveApp, pin: String, failAlertCode: String? = null): Boolean {
        val clean = pin.trim()
        if (clean.isEmpty()) return false
        val appLockHas = app.appLock.hasOwnerPin()
        val parentHas = app.prefs.hasParentPin()
        val ok = when {
            appLockHas && app.appLock.verifyOwnerPin(clean) -> true
            parentHas && OwnerPinCrypto.verifyPin(clean, app.prefs.loadParentPinSalt(), app.prefs.loadParentPinHash()) -> {
                if (!appLockHas) app.appLock.setOwnerPin(clean)
                app.appLock.grantOwnerMaintenanceWindow()
                true
            }
            else -> false
        }
        if (!ok && failAlertCode != null && app.prefs.isChildRole()) {
            app.appLock.recordAlert(failAlertCode, "Failed Owner PIN attempt ($failAlertCode).")
        }
        return ok
    }
}

/** First-launch role picker: asks whether this phone is for a Child or a Parent. */
@Composable
fun RolePickerScreen(
    onPickedChild: () -> Unit,
    onPickedParent: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    var pendingRole by remember { mutableStateOf<DeviceRole?>(null) }

    pendingRole?.let { chosen ->
        PinSetupDialog(
            title = if (chosen == DeviceRole.CHILD) "Create Owner PIN for Child Mode" else "Create Owner PIN for Parent Mode",
            description = if (chosen == DeviceRole.CHILD) {
                "Set a 4–8 digit PIN. It protects settings, Start/Stop, Parent Mode, and uninstall on this child phone."
            } else {
                "Set a 4–8 digit PIN. Parent Mode will ask for this PIN every time it is opened."
            },
            onDismiss = { pendingRole = null },
            onSave = { pin ->
                if (PinAuth.savePin(app, pin)) {
                    app.prefs.setDeviceRole(chosen)
                    pendingRole = null
                    if (chosen == DeviceRole.CHILD) {
                        app.appLock.grantOwnerMaintenanceWindow(10 * 60_000L)
                        onPickedChild()
                    } else {
                        app.appLock.onSwitchedToParentMode()
                        onPickedParent()
                    }
                }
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
            Text(
                "MuseDive Setup",
                style = MuseType.brand,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "Choose who uses this phone. You can only change a Child phone to Parent Mode later with the owner PIN.",
                style = MuseType.note,
                color = palette.ink2,
            )

            Module {
                Text("Child's Phone", style = MuseType.phase)
                Text(
                    "Locks apps by daily limits, hides all settings and stop controls behind the owner PIN, and alerts the parent on any tamper attempt.",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                Key(
                    text = "Set Up as Child's Phone",
                    onClick = {
                        if (PinAuth.hasPin(app)) {
                            app.prefs.setDeviceRole(DeviceRole.CHILD)
                            app.appLock.grantOwnerMaintenanceWindow(10 * 60_000L)
                            onPickedChild()
                        } else {
                            pendingRole = DeviceRole.CHILD
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    fill = Signal.hero,
                    style = MuseType.button,
                )
            }

            Module {
                Text("Parent's Phone", style = MuseType.phase)
                Text(
                    "Monitor and control the child's phone remotely through Tofu/Muse without locking apps on this phone. Protected by PIN every time Parent Mode opens.",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                Key(
                    text = "Set Up as Parent's Phone",
                    onClick = {
                        if (PinAuth.hasPin(app)) {
                            app.prefs.setDeviceRole(DeviceRole.PARENT)
                            app.appLock.onSwitchedToParentMode()
                            onPickedParent()
                        } else {
                            pendingRole = DeviceRole.PARENT
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    style = MuseType.button,
                )
            }
        }
    }
}

/**
 * Locked Child Mode home screen: hides all settings, limit editors, and unblock controls.
 * Only displays remaining time, a "Request More Time" form, and PIN-gated Owner/Start-Stop actions.
 */
@Composable
fun ChildHomeScreen(
    setup: SetupState,
    onOwnerUnlocked: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.museDive
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()

    val running by MuseLinkService.running.collectAsState()
    val link by app.status.link.collectAsState()

    var refreshTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(3_000L)
            refreshTick++
        }
    }

    val timeSummary = remember(refreshTick) { app.appLock.readChildTimeSummary() }
    val targets = timeSummary.requestTargets

    var selectedTargetKey by remember { mutableStateOf("group:games") }
    LaunchedEffect(targets) {
        if (targets.isNotEmpty() && targets.none { it.key == selectedTargetKey }) {
            selectedTargetKey = targets.first().key
        }
    }
    var selectedMinutes by remember { mutableIntStateOf(15) }
    var noteInput by remember { mutableStateOf("") }
    var sendingRequest by remember { mutableStateOf(false) }
    var requestFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    var showUnlockPin by remember { mutableStateOf(false) }
    var showToggleServicePin by remember { mutableStateOf(false) }
    var showCreatePinFirst by remember { mutableStateOf(false) }

    if (showCreatePinFirst) {
        PinSetupDialog(
            title = "Set Owner PIN First",
            description = "Create a 4–8 digit Owner PIN to unlock settings and protect Start/Stop on this phone.",
            onDismiss = { showCreatePinFirst = false },
            onSave = { pin ->
                if (PinAuth.savePin(app, pin)) {
                    showCreatePinFirst = false
                    app.appLock.grantOwnerMaintenanceWindow()
                    onOwnerUnlocked()
                }
            },
        )
    }

    if (showUnlockPin) {
        PinGateDialog(
            title = "Parent Unlock",
            subtitle = "Enter the Owner PIN to open settings or switch modes.",
            onDismiss = { showUnlockPin = false },
            onVerify = { pin ->
                val ok = PinAuth.verifyPin(app, pin, failAlertCode = "tamper_attempt:unlock_settings")
                if (ok) {
                    showUnlockPin = false
                    onOwnerUnlocked()
                }
                ok
            },
        )
    }

    if (showToggleServicePin) {
        val actionWord = if (running) "stop" else "start"
        PinGateDialog(
            title = if (running) "Stop MuseDive (Owner PIN)" else "Start MuseDive (Owner PIN)",
            subtitle = "Enter the Owner PIN to $actionWord MuseDive.",
            onDismiss = { showToggleServicePin = false },
            onVerify = { pin ->
                val ok = PinAuth.verifyPin(app, pin, failAlertCode = "tamper_attempt:stop_attempt")
                if (ok) {
                    showToggleServicePin = false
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
            // Header with subtle Parent Unlock trigger (child can never unlock without an existing Owner PIN)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "MuseDive",
                    style = MuseType.brand,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                ChildChip(
                    text = "Parent Unlock",
                    selected = false,
                    onClick = {
                        if (PinAuth.hasPin(app)) {
                            showUnlockPin = true
                        } else if (!timeSummary.lockAll.isLocked) {
                            showCreatePinFirst = true
                        }
                    },
                )
            }

            // Read-only Lock-All notice when parent locked the phone
            if (timeSummary.lockAll.isLocked) {
                Module {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Lamp(color = Signal.stop, lit = true, size = 10.dp)
                        Spacer(Modifier.width(Space.s))
                        Text("Phone Locked by Parent", style = MuseType.phase)
                    }
                    Text(
                        if (timeSummary.lockAll.mode == gg.neighbor.musedive.core.command.LockAllMode.EXCEPT_CAMERA_GALLERY) {
                            "Only Camera, Gallery, and emergency calls are available until your parent unlocks the phone."
                        } else {
                            "All apps are locked until your parent unlocks the phone. Emergency calls remain available."
                        },
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                }
            }

            // Remaining Time card
            Module {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Lamp(
                        color = if (timeSummary.enabled) Signal.done else Signal.socket,
                        lit = timeSummary.enabled,
                        size = 10.dp,
                    )
                    Spacer(Modifier.width(Space.s))
                    Text("Remaining Time Today", style = MuseType.phase)
                }
                if (!timeSummary.enabled) {
                    Text("App limits are currently paused by parent.", style = MuseType.small, color = palette.ink2)
                }
                timeSummary.pools.forEach { item ->
                    RemainingTimeRow(item = item)
                }
                if (timeSummary.limitedApps.isNotEmpty()) {
                    Text("Individual App Limits", style = MuseType.small, color = palette.ink2)
                    timeSummary.limitedApps.forEach { item ->
                        RemainingTimeRow(item = item)
                    }
                }
            }

            // Request More Time card
            Module {
                Text("Request More Time", style = MuseType.phase)
                Text(
                    "Pick an app or group and ask your parent for extra time.",
                    style = MuseType.small,
                    color = palette.ink2,
                )
                if (targets.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        targets.forEach { t ->
                            ChildChip(
                                text = t.label,
                                selected = selectedTargetKey == t.key,
                                onClick = { selectedTargetKey = t.key },
                            )
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    listOf(15, 30, 60).forEach { mins ->
                        ChildChip(
                            text = "+${mins}m",
                            selected = selectedMinutes == mins,
                            onClick = { selectedMinutes = mins },
                        )
                    }
                }
                OutlinedTextField(
                    value = noteInput,
                    onValueChange = { noteInput = it.take(80) },
                    label = { Text("Note for parent (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Key(
                    text = if (sendingRequest) "Sending Request…" else "Request +${selectedMinutes}m",
                    enabled = !sendingRequest && targets.isNotEmpty(),
                    fill = Signal.hero,
                    onClick = {
                        val target = targets.firstOrNull { it.key == selectedTargetKey } ?: return@Key
                        sendingRequest = true
                        requestFeedback = null
                        scope.launch {
                            val err = app.appLock.sendTimeRequest(
                                targetKey = target.key,
                                targetLabel = target.label,
                                minutes = selectedMinutes,
                                note = noteInput,
                            )
                            sendingRequest = false
                            if (err == null) {
                                noteInput = ""
                                requestFeedback = true to "Request sent to parent for ${target.label} (+${selectedMinutes}m)."
                            } else {
                                requestFeedback = false to err
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                )
                requestFeedback?.let { (ok, msg) ->
                    Text(
                        msg,
                        style = MuseType.small,
                        color = if (ok) Signal.done else Signal.stop,
                    )
                }
            }

            // Read-only protection status + PIN-gated Start/Stop
            Module {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val lampColor = when {
                        !running -> Signal.socket
                        link == AppStatus.Link.Ready -> Signal.done
                        else -> Signal.hero
                    }
                    Lamp(color = lampColor, lit = running, size = 10.dp)
                    Spacer(Modifier.width(Space.s))
                    Text(
                        if (running) "Protection Running" else "Protection Stopped",
                        style = MuseType.note,
                        modifier = Modifier.weight(1f),
                    )
                    ChildChip(
                        text = if (running) "Stop (PIN)" else "Start (PIN)",
                        selected = false,
                        onClick = {
                            if (!running && !setup.essentials) {
                                if (PinAuth.hasPin(app)) showUnlockPin = true else showCreatePinFirst = true
                            } else if (PinAuth.hasPin(app)) {
                                showToggleServicePin = true
                            } else {
                                showCreatePinFirst = true
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun RemainingTimeRow(item: ChildTimeItem) {
    val palette = LocalPalette.current
    val remSec = item.remainingSec
    val rightText = when {
        item.blocked -> "Blocked"
        item.limitMin == null -> "Unlimited"
        remSec == null || remSec <= 0 -> "Time's up"
        else -> "${formatRemaining(remSec)} left"
    }
    val rightColor = when {
        item.blocked || (remSec != null && remSec <= 0) -> Signal.stop
        remSec != null && remSec <= 5 * 60 -> Signal.hero
        else -> Signal.done
    }
    val subText = when (item.limitMin) {
        null -> "No daily limit"
        0 -> "Blocked by parent"
        else -> "Used ${item.usedSec / 60}m of ${item.limitMin}m"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(palette.paper, ContinuousShape(8.dp))
            .padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(item.label, style = MuseType.note, color = palette.ink)
            Text(subText, style = MuseType.small, color = palette.ink2)
        }
        Spacer(Modifier.width(Space.s))
        Text(rightText, style = MuseType.mono, color = rightColor)
    }
}

@Composable
internal fun PinGateDialog(
    title: String,
    subtitle: String,
    onDismiss: () -> Unit,
    onVerify: (String) -> Boolean,
) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(subtitle, style = MuseType.small)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(8); error = null },
                    label = { Text("Owner PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, style = MuseType.small, color = Signal.stop) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (pin.length !in 4..8) {
                    error = "Enter a 4–8 digit PIN."
                } else if (!onVerify(pin)) {
                    error = "Incorrect Owner PIN."
                    pin = ""
                }
            }) {
                Text("Unlock")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun PinSetupDialog(
    title: String,
    description: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(description, style = MuseType.small)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(8); error = null },
                    label = { Text("New PIN (4–8 digits)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it.filter(Char::isDigit).take(8); error = null },
                    label = { Text("Confirm PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, style = MuseType.small, color = Signal.stop) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when {
                    pin.length !in 4..8 -> error = "PIN must be 4 to 8 digits."
                    pin != confirm -> error = "PINs do not match."
                    else -> onSave(pin)
                }
            }) {
                Text("Save PIN")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun ChildChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier
            .background(if (selected) Signal.hero else palette.key, ContinuousShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            style = MuseType.small,
            color = if (selected) Color.White else palette.ink,
        )
    }
}

private fun formatRemaining(seconds: Int): String {
    if (seconds <= 0) return "0m"
    val mins = (seconds + 59) / 60
    val hrs = mins / 60
    val remMins = mins % 60
    return if (hrs > 0) "${hrs}h ${remMins}m" else "${mins}m"
}
