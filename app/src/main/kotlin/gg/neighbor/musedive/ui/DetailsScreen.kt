// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.BuildConfig
import gg.neighbor.musedive.R
import gg.neighbor.musedive.a11y.AppLauncher
import gg.neighbor.musedive.avatar.MuseLook
import gg.neighbor.musedive.avatar.MuseMode
import gg.neighbor.musedive.cue.Notifications
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.talk.ReplySpeaker
import gg.neighbor.musedive.tofu.AvatarImportResult
import gg.neighbor.musedive.tofu.SupertonicDownloader
import gg.neighbor.musedive.tofu.SupertonicEngine
import gg.neighbor.musedive.tofu.TofuAvatar
import gg.neighbor.musedive.tofu.TofuAvatarStore
import gg.neighbor.musedive.tofu.VoiceImportResult
import gg.neighbor.musedive.tofu.VoicePackStore
import gg.neighbor.musedive.ui.theme.ActionRow
import gg.neighbor.musedive.ui.theme.Key
import gg.neighbor.musedive.ui.theme.Module
import gg.neighbor.musedive.ui.theme.MuseType
import gg.neighbor.musedive.ui.theme.PageTop
import gg.neighbor.musedive.ui.theme.SectionHeading
import gg.neighbor.musedive.ui.theme.Signal
import gg.neighbor.musedive.ui.theme.Space
import gg.neighbor.musedive.ui.theme.StatusRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DetailsScreen(setup: SetupState, onBack: () -> Unit, onPair: () -> Unit, onSetup: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val scope = rememberCoroutineScope()
    val link by app.status.link.collectAsState()
    val trace by app.status.trace.entries.collectAsState()
    val heard by app.status.heard.collectAsState()
    val reply by app.status.reply.collectAsState()
    val hasTurn = heard.isNotBlank() || reply.isNotBlank()
    val policy by app.prefs.policy.collectAsState()
    val running by MuseLinkService.running.collectAsState()
    val continuousEnabled by app.prefs.continuousMode.collectAsState()
    val continuousMuted by app.prefs.continuousMuted.collectAsState()
    val wakeEnabled by app.prefs.wakePhraseEnabled.collectAsState()
    val wakeSensitivity by app.prefs.wakeSensitivity.collectAsState()

    val avatarMode by app.prefs.avatarMode.collectAsState()
    val avatarLabel by app.prefs.avatarLabel.collectAsState()
    val avatarRev by app.prefs.avatarRevision.collectAsState()
    val customPack = remember(avatarRev) { TofuAvatarStore.activePack(context) }
    var previewTalking by remember { mutableStateOf(false) }
    var avatarFeedback by remember { mutableStateOf("") }

    val voiceMode by app.prefs.voiceMode.collectAsState()
    val voicePreset by app.prefs.voicePreset.collectAsState()
    val customVoiceLabel by app.prefs.customVoiceLabel.collectAsState()
    val voiceSpeed by app.prefs.voiceSpeed.collectAsState()
    val voicePitch by app.prefs.voicePitch.collectAsState()
    val activeVoiceEngine by app.status.activeVoiceEngine.collectAsState()
    val downloadState by SupertonicDownloader.state.collectAsState()
    var voiceFeedback by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        SupertonicDownloader.refreshState(context)
    }

    var previewSpeaker by remember { mutableStateOf<ReplySpeaker?>(null) }
    DisposableEffect(Unit) {
        onDispose { previewSpeaker?.shutdown() }
    }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) { TofuAvatarStore.importFromUri(context, uri) }
            avatarFeedback = when (res) {
                is AvatarImportResult.Ok -> "Imported ${res.name} (${res.frameCount} frame${if (res.frameCount == 1) "" else "s"})"
                is AvatarImportResult.Error -> res.message
            }
        }
    }

    val voicePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) { VoicePackStore.importFromUri(context, uri) }
            voiceFeedback = when (res) {
                is VoiceImportResult.Ok -> "Imported ${res.meta.name} (${res.meta.kind.name.lowercase().replace('_', ' ')})"
                is VoiceImportResult.Error -> res.message
            }
        }
    }

    val apps = remember {
        AppLauncher(context).apps().filter { it.packageName != context.packageName }.sortedBy { it.label.lowercase() }
    }
    var confirm by remember { mutableStateOf(false) }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.details_confirm_forget)) },
            confirmButton = {
                Key(stringResource(R.string.details_forget), {
                    confirm = false
                    app.pairing.clear()
                    MuseLinkService.instance?.restartLink()
                }, fill = Signal.stop)
            },
            dismissButton = { Key(stringResource(R.string.details_keep), { confirm = false }) },
        )
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 560.dp).fillMaxSize().padding(horizontal = Space.side)) {
            item {
                PageTop(stringResource(R.string.details_title), onBack)
                LanguagePicker()
                SectionHeading("02", stringResource(R.string.details_link))
                Module {
                    Text(
                        stringResource(if (policy.paused) R.string.link_paused else Notifications.linkText(link)),
                        style = MuseType.headline,
                    )
                    (link as? AppStatus.Link.Retrying)?.let {
                        Text(stringResource(R.string.link_retrying_reason, it.reason), style = MuseType.note)
                    }
                    Toggle(stringResource(R.string.home_running), running) { on ->
                        when {
                            !on -> MuseLinkService.quit(context)
                            !setup.essentials -> onSetup()
                            else -> MuseLinkService.start(context, withMicrophone = setup.microphone)
                        }
                    }
                    Toggle(stringResource(R.string.home_pause), policy.paused, app.prefs::setPaused)
                    Toggle(stringResource(R.string.continuous_toggle), continuousEnabled) { on ->
                        app.prefs.setContinuousMode(on)
                        if (on && setup.essentials && setup.microphone) {
                            MuseLinkService.start(context, withMicrophone = true)
                        }
                    }
                    if (continuousEnabled) {
                        Toggle(stringResource(R.string.continuous_mute_mic), continuousMuted) { muted ->
                            app.prefs.setContinuousMuted(muted)
                            if (muted) MuseLinkService.instance?.talk?.stopSpeakingAndTurn()
                        }
                        Toggle(stringResource(R.string.wake_phrase_toggle), wakeEnabled, app.prefs::setWakePhraseEnabled)
                        if (wakeEnabled) {
                            Text(stringResource(R.string.wake_sensitivity_label), style = MuseType.small)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                                val levels = listOf(
                                    AppPrefs.WAKE_LOW to R.string.wake_sensitivity_low,
                                    AppPrefs.WAKE_MEDIUM to R.string.wake_sensitivity_medium,
                                    AppPrefs.WAKE_HIGH to R.string.wake_sensitivity_high,
                                )
                                for ((id, labelRes) in levels) {
                                    Key(
                                        stringResource(labelRes),
                                        { app.prefs.setWakeSensitivity(id) },
                                        Modifier.weight(1f),
                                        fill = if (wakeSensitivity == id) Signal.done else null,
                                    )
                                }
                            }
                        }
                    }
                }
                SectionHeading("03", stringResource(R.string.details_setup))
                Module {
                    SetupLamp(R.string.setup_accessibility, setup.accessibility)
                    SetupLamp(R.string.setup_mic, setup.microphone)
                    SetupLamp(R.string.setup_notifications, setup.notifications)
                    SetupLamp(R.string.setup_battery, setup.battery)
                    SetupLamp(R.string.setup_pairing, setup.paired)
                    ActionRow(stringResource(R.string.home_setup), onSetup, outward = false)
                    ActionRow(stringResource(R.string.pair_title), if (setup.agreed) onPair else onSetup, outward = false)
                    if (setup.paired) Key(stringResource(R.string.details_forget), { confirm = true })
                }

                // --- Tofu Avatar selection & custom import ---
                SectionHeading("04", stringResource(R.string.details_avatar))
                Module {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Space.l),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TofuAvatar(
                            look = MuseLook(if (previewTalking) MuseMode.SPEAKING else MuseMode.IDLE),
                            modifier = Modifier.size(92.dp),
                            still = !previewTalking,
                            customPack = customPack,
                            showPanelBackdrop = false,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                            Text(
                                if (avatarMode == AppPrefs.AVATAR_CUSTOM) avatarLabel else stringResource(R.string.avatar_builtin_tofu),
                                style = MuseType.headline,
                            )
                            Key(
                                stringResource(if (previewTalking) R.string.avatar_preview_idle else R.string.avatar_preview_talk),
                                { previewTalking = !previewTalking },
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Key(
                            stringResource(R.string.avatar_import),
                            { avatarPicker.launch(arrayOf("image/*", "application/zip", "application/octet-stream")) },
                            Modifier.weight(1f),
                        )
                        if (avatarMode == AppPrefs.AVATAR_CUSTOM || TofuAvatarStore.hasCustom(context)) {
                            Key(
                                stringResource(R.string.avatar_reset),
                                {
                                    TofuAvatarStore.resetToBuiltIn(context)
                                    avatarFeedback = "Switched back to built-in Tofu"
                                },
                            )
                        }
                    }
                    if (avatarMode == AppPrefs.AVATAR_TOFU && TofuAvatarStore.hasCustom(context)) {
                        Key(
                            "Use imported ($avatarLabel)",
                            { app.prefs.setAvatarSelection(AppPrefs.AVATAR_CUSTOM, avatarLabel) },
                        )
                    }
                    if (avatarFeedback.isNotEmpty()) Text(avatarFeedback, style = MuseType.note)
                }

                // --- Tofu Voice selection, download, import, test, speed & pitch ---
                SectionHeading("05", stringResource(R.string.details_voice))
                Module {
                    Text(stringResource(R.string.voice_disclaimer), style = MuseType.note)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Key(
                            stringResource(R.string.voice_mode_neural),
                            { app.prefs.setVoiceMode(AppPrefs.VOICE_NEURAL) },
                            Modifier.weight(1f),
                            fill = if (voiceMode == AppPrefs.VOICE_NEURAL) Signal.hero else null,
                        )
                        if (customVoiceLabel.isNotBlank()) {
                            Key(
                                stringResource(R.string.voice_mode_custom),
                                { app.prefs.setVoiceMode(AppPrefs.VOICE_CUSTOM) },
                                Modifier.weight(1f),
                                fill = if (voiceMode == AppPrefs.VOICE_CUSTOM) Signal.hero else null,
                            )
                        }
                        Key(
                            stringResource(R.string.voice_mode_system),
                            { app.prefs.setVoiceMode(AppPrefs.VOICE_SYSTEM) },
                            Modifier.weight(1f),
                            fill = if (voiceMode == AppPrefs.VOICE_SYSTEM) Signal.hero else null,
                        )
                    }

                    if (voiceMode == AppPrefs.VOICE_NEURAL) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            for ((id, title) in SupertonicEngine.PRESETS) {
                                Key(
                                    title.substringBefore(" ("),
                                    { app.prefs.setVoicePreset(id) },
                                    Modifier.weight(1f),
                                    fill = if (voicePreset == id) Signal.done else null,
                                )
                            }
                        }
                    }

                    when (val dl = downloadState) {
                        SupertonicDownloader.State.Ready -> Text(stringResource(R.string.voice_neural_ready), style = MuseType.note)
                        is SupertonicDownloader.State.Downloading -> {
                            Text("Downloading ${dl.label} (${(dl.fraction * 100).toInt()}%)", style = MuseType.note)
                            LinearProgressIndicator(progress = { dl.fraction }, modifier = Modifier.fillMaxWidth())
                        }
                        is SupertonicDownloader.State.Error -> {
                            Text("Download failed: ${dl.message}", style = MuseType.note, color = MaterialTheme.colorScheme.error)
                            Key(stringResource(R.string.voice_download_neural), {
                                scope.launch { SupertonicDownloader.download(context) }
                            })
                        }
                        SupertonicDownloader.State.NotDownloaded -> {
                            Key(stringResource(R.string.voice_download_neural), {
                                scope.launch { SupertonicDownloader.download(context) }
                            })
                        }
                    }

                    if (customVoiceLabel.isNotBlank()) {
                        Text("Imported voice: $customVoiceLabel", style = MuseType.note)
                    }
                    if (activeVoiceEngine.isNotBlank()) {
                        Text("Last played with: $activeVoiceEngine", style = MuseType.small)
                    }

                    Text(stringResource(R.string.voice_speed, voiceSpeed), style = MuseType.note)
                    Slider(
                        value = voiceSpeed,
                        onValueChange = app.prefs::setVoiceSpeed,
                        valueRange = AppPrefs.MIN_SPEED..AppPrefs.MAX_SPEED,
                    )
                    Text(stringResource(R.string.voice_pitch, voicePitch), style = MuseType.note)
                    Slider(
                        value = voicePitch,
                        onValueChange = app.prefs::setVoicePitch,
                        valueRange = AppPrefs.MIN_PITCH..AppPrefs.MAX_PITCH,
                    )

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Key(
                            stringResource(R.string.voice_import),
                            { voicePicker.launch(arrayOf("*/*")) },
                            Modifier.weight(1f),
                        )
                        Key(
                            stringResource(R.string.voice_test),
                            {
                                scope.launch {
                                    val speaker = MuseLinkService.instance?.talk?.speaker
                                        ?: (previewSpeaker ?: ReplySpeaker(context).also { previewSpeaker = it })
                                    speaker.testPlay()
                                }
                            },
                        )
                    }
                    Key(stringResource(R.string.voice_reset), {
                        app.prefs.resetVoiceToBuiltIn()
                        voiceFeedback = "Reset to built-in natural voice"
                    })
                    if (voiceFeedback.isNotEmpty()) Text(voiceFeedback, style = MuseType.note)
                }

                if (hasTurn) {
                    SectionHeading("06", stringResource(R.string.details_last_turn))
                    Module {
                        if (heard.isNotBlank()) Text(stringResource(R.string.home_you, heard))
                        if (reply.isNotBlank()) Text(stringResource(R.string.home_muse, reply))
                    }
                }
                SectionHeading(if (hasTurn) "07" else "06", stringResource(R.string.details_commands))
                if (trace.isEmpty()) Text(stringResource(R.string.details_no_commands), style = MuseType.note)
            }
            items(trace) { entry ->
                Text(
                    stringResource(R.string.details_command_line, entry.command, entry.code, entry.durationMs),
                    style = MuseType.mono,
                    color = if (entry.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                )
            }
            item {
                SectionHeading(if (hasTurn) "08" else "07", stringResource(R.string.details_blocked))
                Text(stringResource(R.string.details_blocked_body), style = MuseType.note)
            }
            items(apps, key = { it.packageName + "/" + it.label }) { launcher ->
                val blocked = launcher.packageName in policy.blockedPackages
                Row(
                    Modifier.fillMaxWidth().toggleable(blocked, role = Role.Checkbox) { on ->
                        val packages = policy.blockedPackages
                        app.prefs.setBlocked(if (on) packages + launcher.packageName else packages - launcher.packageName)
                    }.padding(vertical = Space.m),
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = blocked, onCheckedChange = null)
                    Text(launcher.label)
                }
            }
            item {
                Text(
                    stringResource(R.string.details_version, BuildConfig.VERSION_NAME),
                    Modifier.padding(vertical = Space.xl),
                    style = MuseType.small,
                )
            }
        }
    }
}

@Composable
private fun SetupLamp(label: Int, ok: Boolean) {
    val value = stringResource(if (ok) R.string.done_mark else R.string.state_off)
    StatusRow(stringResource(label), ok, value, value)
}

@Composable
private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = change).padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MuseType.note)
        Switch(checked, onCheckedChange = null)
    }
}
