// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.core.command.AppGroup
import gg.neighbor.musedive.core.command.AppOverrideMode
import gg.neighbor.musedive.core.command.ChildAppEntry
import gg.neighbor.musedive.core.command.ChildGroupUsage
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
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

private enum class AppFilter(val label: String) {
    ALL("All"),
    GAMES("Games"),
    SOCIAL("Social"),
    RESTRICTED("Locked/Limited"),
    OTHER("Other"),
}

/** Owner's Parent Mode dashboard: remote child status, alerts, live front screen, shared pools, and per-app rules. */
@Composable
fun ParentScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val controller = app.parentSync
    val palette = LocalPalette.current

    val link by app.status.link.collectAsState()
    val childLabelPref by app.prefs.parentChildLabel.collectAsState()
    val snapshot by controller.snapshot.collectAsState()
    val frame by controller.frame.collectAsState()
    val syncing by controller.syncing.collectAsState()
    val liveView by controller.liveView.collectAsState()
    val statusNote by controller.statusNote.collectAsState()
    val error by controller.error.collectAsState()

    var childLabelInput by remember(childLabelPref) { mutableStateOf(childLabelPref) }
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(AppFilter.ALL) }
    var editingApp by remember { mutableStateOf<ChildAppEntry?>(null) }
    var editingGroup by remember { mutableStateOf<AppGroup?>(null) }
    var showPinDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        controller.markAlertsRead()
        if (snapshot == null && link == AppStatus.Link.Ready) {
            controller.refreshSnapshot()
        }
    }
    DisposableEffect(Unit) {
        onDispose { controller.setLiveView(false) }
    }

    editingApp?.let { target ->
        AppRuleDialog(
            entry = target,
            onDismiss = { editingApp = null },
            onBlock = {
                editingApp = null
                controller.blockApp(target.packageName)
            },
            onUnlimited = {
                editingApp = null
                controller.setAppUnlimited(target.packageName)
            },
            onInherit = {
                editingApp = null
                controller.unblockApp(target.packageName)
            },
            onTempUnlock = { mins ->
                editingApp = null
                controller.unblockApp(target.packageName, durationMin = mins)
            },
            onSetLimit = { mins ->
                editingApp = null
                controller.setAppLimit(target.packageName, mins)
            },
            onMoveGroup = { grp ->
                editingApp = null
                controller.moveAppGroup(target.packageName, grp)
            },
        )
    }

    editingGroup?.let { grp ->
        GroupLimitDialog(
            group = grp,
            currentLimit = if (grp == AppGroup.GAMES) snapshot?.gamesGroup?.limitMinutes else snapshot?.socialGroup?.limitMinutes,
            onDismiss = { editingGroup = null },
            onSave = { mins ->
                editingGroup = null
                controller.setGroupLimit(grp, mins)
            },
        )
    }

    if (showPinDialog) {
        ChildPinDialog(
            onDismiss = { showPinDialog = false },
            onSave = { pin ->
                showPinDialog = false
                controller.setChildPin(pin)
            },
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(horizontal = Space.side, vertical = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            // Header
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SmallChip(text = "‹ Back", selected = false, onClick = onBack)
                Spacer(Modifier.width(Space.m))
                Text(
                    "Parent Mode",
                    style = MuseType.brand,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                Lamp(
                    color = if (link == AppStatus.Link.Ready) Signal.done else Signal.stop,
                    lit = link == AppStatus.Link.Ready,
                    size = 10.dp,
                )
            }

            // Target child + Sync bar
            Module {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = childLabelInput,
                        onValueChange = { childLabelInput = it },
                        label = { Text("Child device name (for Tofu)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(Space.s))
                    SmallChip(
                        text = "Save",
                        selected = childLabelInput.trim() != childLabelPref,
                        onClick = { app.prefs.setParentChildLabel(childLabelInput) },
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Key(
                        text = if (syncing) "Syncing…" else "Refresh Now",
                        onClick = { controller.refreshSnapshot() },
                        enabled = !syncing,
                        modifier = Modifier.weight(1f),
                        fill = Signal.hero,
                    )
                    Key(
                        text = "Front Screen",
                        onClick = { controller.captureFrontFrame() },
                        enabled = !syncing,
                        modifier = Modifier.weight(1f),
                    )
                }
                statusNote?.let { Text(it, style = MuseType.small, color = palette.ink2) }
                error?.let { Text(it, style = MuseType.small, color = Signal.stop) }
            }

            // Child Health & Protection Status
            val snap = snapshot
            Module {
                Text("Child Status", style = MuseType.phase)
                if (snap == null) {
                    Text(
                        "Not synced yet. Make sure both phones are connected to Muse, then tap Refresh Now.",
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                } else {
                    val enforcementLabel = when (snap.enforcement) {
                        "shizuku_suspend" -> "Shizuku Suspend"
                        "overlay_fallback" -> "Overlay Fallback"
                        "degraded_no_a11y" -> "Degraded (No A11y)"
                        "off" -> "Paused / Off"
                        else -> snap.enforcement
                    }
                    StatusRow(
                        name = "Enforcement",
                        ok = snap.enabled && snap.enforcement == "shizuku_suspend",
                        value = enforcementLabel,
                        onOff = enforcementLabel,
                    )
                    val serverOk = snap.embeddedServerState == "embedded_running" || snap.embeddedServerState == "shizuku_running"
                    val serverLabel = when (snap.embeddedServerState) {
                        "embedded_running" -> "Embedded Running"
                        "shizuku_running" -> "Shizuku Running"
                        "dead_needs_adb" -> "Stopped (Needs ADB)"
                        else -> snap.embeddedServerState
                    }
                    StatusRow(
                        name = "Embedded server",
                        ok = serverOk,
                        value = serverLabel,
                        onOff = serverLabel,
                        raw = snap.adbStartCommand.takeIf { !serverOk && !it.isNullOrBlank() },
                    )
                    StatusRow(
                        name = "Uninstall lock (Admin)",
                        ok = snap.deviceAdminActive,
                        value = if (snap.deviceAdminActive) "On" else "Off",
                        onOff = if (snap.deviceAdminActive) "On" else "Off",
                    )
                    val currentDisplay = when {
                        !snap.currentAppLabel.isNullOrBlank() && !snap.currentApp.isNullOrBlank() ->
                            "${snap.currentAppLabel} (${snap.currentApp})"
                        !snap.currentApp.isNullOrBlank() -> snap.currentApp
                        else -> "Idle / Home"
                    }
                    Text("Current app: $currentDisplay", style = MuseType.note)
                    if (snap.syncedAtMs > 0L) {
                        Text(
                            "Last synced: ${formatClock(snap.syncedAtMs)}  •  Suspended: ${snap.suspendedPackages.size}",
                            style = MuseType.small,
                            color = palette.ink2,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Child App Lock Enabled", style = MuseType.note, modifier = Modifier.weight(1f))
                        Switch(
                            checked = snap.enabled,
                            onCheckedChange = { controller.setChildLockEnabled(it) },
                        )
                    }
                    ActionRow(
                        title = if (snap.ownerPinSet) "Change Child Owner PIN" else "Set Child Owner PIN",
                        onClick = { showPinDialog = true },
                        outward = false,
                    )
                    ActionRow(
                        title = "Reset Today's Usage Counters",
                        onClick = { controller.resetTodayUsage(null) },
                        outward = false,
                    )
                }
            }

            // Tamper, Health & Time Request Alerts
            if (snap != null && snap.alerts.isNotEmpty()) {
                Module {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Lamp(color = Signal.stop, lit = true, size = 10.dp)
                        Spacer(Modifier.width(Space.s))
                        Text("Alerts & Time Requests (${snap.alerts.size})", style = MuseType.phase, modifier = Modifier.weight(1f))
                        SmallChip(text = "Clear", selected = false, onClick = { controller.clearChildAlerts() })
                    }
                    snap.alerts.asReversed().take(8).forEach { alert ->
                        val parsedReq = if (alert.code == gg.neighbor.musedive.core.command.ChildRelayPrompt.TIME_REQUEST_CODE) {
                            gg.neighbor.musedive.core.command.ChildRelayPrompt.parseTimeRequestMessage(alert.message)
                        } else {
                            null
                        }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .background(palette.paper, ContinuousShape(8.dp))
                                .padding(Space.s),
                            verticalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            Text(
                                "${formatClock(alert.epochMs)}  ${if (parsedReq != null) "TIME REQUEST" else alert.code}",
                                style = MuseType.mono,
                                color = if (parsedReq != null) Signal.hero else Signal.stop,
                            )
                            Text(
                                parsedReq?.displayText ?: alert.message,
                                style = MuseType.small,
                                color = palette.ink,
                            )
                            if (parsedReq != null) {
                                Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                                    SmallChip("Approve +${parsedReq.minutes}m", selected = true) {
                                        when (parsedReq.targetKey) {
                                            "group:games" -> {
                                                val base = snap.gamesGroup.limitMinutes ?: 0
                                                controller.setGroupLimit(AppGroup.GAMES, base + parsedReq.minutes)
                                            }
                                            "group:social" -> {
                                                val base = snap.socialGroup.limitMinutes ?: 0
                                                controller.setGroupLimit(AppGroup.SOCIAL, base + parsedReq.minutes)
                                            }
                                            else -> {
                                                controller.unblockApp(parsedReq.targetKey, durationMin = parsedReq.minutes)
                                            }
                                        }
                                    }
                                    SmallChip("Dismiss", selected = false) {
                                        controller.clearChildAlerts()
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Front Screen Screenshot & Live View
            Module {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Front Screen View", style = MuseType.phase)
                        Text(
                            if (liveView) "Auto-refreshing every 5s" else "On-demand screenshot of child's front screen",
                            style = MuseType.small,
                            color = palette.ink2,
                        )
                    }
                    Text("Live", style = MuseType.small, color = palette.ink2)
                    Spacer(Modifier.width(Space.xs))
                    Switch(checked = liveView, onCheckedChange = { controller.setLiveView(it) })
                }
                val decodedBitmap = remember(frame?.jpegBase64) {
                    frame?.jpegBase64?.let { b64 ->
                        runCatching {
                            val bytes = Base64.getDecoder().decode(b64)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }.getOrNull()
                    }
                }
                if (decodedBitmap != null) {
                    val ratio = (decodedBitmap.width.toFloat() / decodedBitmap.height.coerceAtLeast(1).toFloat())
                        .coerceIn(0.4f, 1.8f)
                    Image(
                        bitmap = decodedBitmap.asImageBitmap(),
                        contentDescription = "Child front screen",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(ratio)
                            .clip(ContinuousShape(10.dp))
                            .background(Color.Black),
                    )
                    frame?.let { f ->
                        Text(
                            "Captured ${formatClock(f.capturedAtMs)}" + (f.currentApp?.let { "  •  $it" } ?: ""),
                            style = MuseType.small,
                            color = palette.ink2,
                        )
                    }
                } else {
                    Text(
                        "Tap Front Screen or turn on Live to view the child's front display.",
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                }
            }

            // Shared Daily Pools (Games & Social)
            if (snap != null) {
                Module {
                    Text("Shared Group Limits", style = MuseType.phase)
                    Text(
                        "New installs auto-join Games or Social. Everything else is unlimited by default (YouTube 20m/day).",
                        style = MuseType.small,
                        color = palette.ink2,
                    )
                    GroupPoolRow(
                        title = "Games Pool",
                        usage = snap.gamesGroup,
                        onEdit = { editingGroup = AppGroup.GAMES },
                        onQuickSet = { mins -> controller.setGroupLimit(AppGroup.GAMES, mins) },
                    )
                    GroupPoolRow(
                        title = "Social Pool",
                        usage = snap.socialGroup,
                        onEdit = { editingGroup = AppGroup.SOCIAL },
                        onQuickSet = { mins -> controller.setGroupLimit(AppGroup.SOCIAL, mins) },
                    )
                }

                // Installed Apps List
                Module {
                    Text("Installed Apps (${snap.apps.size})", style = MuseType.phase)
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        label = { Text("Filter apps by name or package") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        AppFilter.entries.forEach { f ->
                            SmallChip(
                                text = f.label,
                                selected = filter == f,
                                onClick = { filter = f },
                            )
                        }
                    }

                    val filtered = remember(snap.apps, search, filter) {
                        val q = search.trim().lowercase()
                        snap.apps.filter { entry ->
                            val matchesText = q.isEmpty() ||
                                entry.label.lowercase().contains(q) ||
                                entry.packageName.lowercase().contains(q)
                            val matchesCat = when (filter) {
                                AppFilter.ALL -> true
                                AppFilter.GAMES -> entry.group == AppGroup.GAMES
                                AppFilter.SOCIAL -> entry.group == AppGroup.SOCIAL
                                AppFilter.RESTRICTED -> entry.locked || entry.suspended || entry.mode == AppOverrideMode.BLOCK || entry.mode == AppOverrideMode.LIMIT
                                AppFilter.OTHER -> entry.group == AppGroup.UNGROUPED
                            }
                            matchesText && matchesCat
                        }.sortedWith(
                            compareByDescending<ChildAppEntry> { it.locked || it.suspended }
                                .thenByDescending { it.usedSeconds }
                                .thenBy { it.label.lowercase() },
                        )
                    }

                    if (filtered.isEmpty()) {
                        Text("No apps match this filter.", style = MuseType.small, color = palette.ink2)
                    } else {
                        filtered.forEach { entry ->
                            AppEntryRow(entry = entry, onClick = { editingApp = entry })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupPoolRow(
    title: String,
    usage: ChildGroupUsage,
    onEdit: () -> Unit,
    onQuickSet: (Int?) -> Unit,
) {
    val palette = LocalPalette.current
    val limitText = when (val m = usage.limitMinutes) {
        null -> "Unlimited"
        0 -> "Blocked (0m)"
        else -> "${m}m/day"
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
            Text("${formatDuration(usage.usedSeconds)} / $limitText", style = MuseType.mono, color = palette.ink2)
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            SmallChip("Block", usage.limitMinutes == 0) { onQuickSet(0) }
            SmallChip("30m", usage.limitMinutes == 30) { onQuickSet(30) }
            SmallChip("60m", usage.limitMinutes == 60) { onQuickSet(60) }
            SmallChip("90m", usage.limitMinutes == 90) { onQuickSet(90) }
            SmallChip("Unlimited", usage.limitMinutes == null) { onQuickSet(null) }
            SmallChip("Custom…", false, onEdit)
        }
    }
}

@Composable
private fun AppEntryRow(entry: ChildAppEntry, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val statusText = when {
        entry.suspended -> "Suspended"
        entry.mode == AppOverrideMode.BLOCK -> "Blocked"
        entry.locked -> "Locked"
        entry.mode == AppOverrideMode.LIMIT -> "${entry.limitMinutes ?: 0}m/day"
        entry.mode == AppOverrideMode.UNLIMITED -> "Unlimited"
        entry.group == AppGroup.GAMES -> "Games pool"
        entry.group == AppGroup.SOCIAL -> "Social pool"
        else -> "Unlimited"
    }
    val statusColor = when {
        entry.suspended || entry.locked || entry.mode == AppOverrideMode.BLOCK -> Signal.stop
        entry.mode == AppOverrideMode.LIMIT || entry.group != AppGroup.UNGROUPED -> Signal.hero
        else -> palette.ink2
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(palette.paper, ContinuousShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(entry.label, style = MuseType.note)
            Text(
                "${entry.group.wire}  •  ${formatDuration(entry.usedSeconds)} today",
                style = MuseType.small,
                color = palette.ink2,
            )
        }
        Spacer(Modifier.width(Space.s))
        Text(statusText, style = MuseType.mono, color = statusColor)
    }
}

@Composable
private fun AppRuleDialog(
    entry: ChildAppEntry,
    onDismiss: () -> Unit,
    onBlock: () -> Unit,
    onUnlimited: () -> Unit,
    onInherit: () -> Unit,
    onTempUnlock: (Int) -> Unit,
    onSetLimit: (Int) -> Unit,
    onMoveGroup: (AppGroup) -> Unit,
) {
    var customMinutes by remember(entry.packageName) {
        mutableStateOf(entry.limitMinutes?.toString() ?: "20")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(
                    "${entry.packageName}\nUsed today: ${formatDuration(entry.usedSeconds)}  •  Group: ${entry.group.wire}",
                    style = MuseType.small,
                )
                Text("Rule", style = MuseType.note)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    SmallChip("Block", entry.mode == AppOverrideMode.BLOCK, onBlock)
                    SmallChip("Unlimited", entry.mode == AppOverrideMode.UNLIMITED, onUnlimited)
                    SmallChip("Follow Group", entry.mode == AppOverrideMode.INHERIT, onInherit)
                    SmallChip("+15m Unlock", false) { onTempUnlock(15) }
                }
                Text("Per-app Daily Limit (minutes)", style = MuseType.note)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    listOf(15, 20, 30, 45, 60).forEach { m ->
                        SmallChip("${m}m", entry.mode == AppOverrideMode.LIMIT && entry.limitMinutes == m) {
                            onSetLimit(m)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = customMinutes,
                        onValueChange = { customMinutes = it.filter(Char::isDigit).take(4) },
                        label = { Text("Minutes") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(Space.s))
                    SmallChip("Apply", false) {
                        customMinutes.toIntOrNull()?.let(onSetLimit)
                    }
                }
                Text("Move Group", style = MuseType.note)
                Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    SmallChip("Games", entry.group == AppGroup.GAMES) { onMoveGroup(AppGroup.GAMES) }
                    SmallChip("Social", entry.group == AppGroup.SOCIAL) { onMoveGroup(AppGroup.SOCIAL) }
                    SmallChip("Ungrouped", entry.group == AppGroup.UNGROUPED) { onMoveGroup(AppGroup.UNGROUPED) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun GroupLimitDialog(
    group: AppGroup,
    currentLimit: Int?,
    onDismiss: () -> Unit,
    onSave: (Int?) -> Unit,
) {
    var minutesInput by remember(group) { mutableStateOf(currentLimit?.toString() ?: "60") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${group.wire.replaceFirstChar(Char::uppercase)} Shared Daily Limit") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text("Enter daily minutes (0 to block all apps in this group).", style = MuseType.small)
                OutlinedTextField(
                    value = minutesInput,
                    onValueChange = { minutesInput = it.filter(Char::isDigit).take(4) },
                    label = { Text("Minutes per day") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { minutesInput.toIntOrNull()?.let(onSave) }) { Text("Save") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onSave(null) }) { Text("Unlimited") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun ChildPinDialog(onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set Child Owner PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text("4–8 digits required to remove Device Admin or uninstall MuseDive on the child's phone.", style = MuseType.small)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(8); err = null },
                    label = { Text("New Owner PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                err?.let { Text(it, style = MuseType.small, color = Signal.stop) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (pin.length !in 4..8) err = "PIN must be 4 to 8 digits."
                else onSave(pin)
            }) { Text("Save PIN") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun SmallChip(text: String, selected: Boolean, onClick: () -> Unit) {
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

private fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return "0m"
    val mins = seconds / 60
    val hrs = mins / 60
    val remMins = mins % 60
    return when {
        hrs > 0 -> "${hrs}h ${remMins}m"
        mins > 0 -> "${mins}m"
        else -> "${seconds}s"
    }
}

private fun formatClock(epochMs: Long): String =
    runCatching { SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(epochMs)) }.getOrDefault("")
