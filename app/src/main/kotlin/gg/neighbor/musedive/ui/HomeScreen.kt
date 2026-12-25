package gg.neighbor.musedive.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.Finish
import gg.neighbor.musedive.R
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.talk.TalkTrigger
import gg.neighbor.musedive.tofu.CustomAvatarPack
import gg.neighbor.musedive.tofu.TofuAvatar
import gg.neighbor.musedive.tofu.TofuAvatarStore
import gg.neighbor.musedive.tofu.tofuAccent
import gg.neighbor.musedive.ui.home.*
import gg.neighbor.musedive.ui.theme.*
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(setup: SetupState, onDetails: () -> Unit, onSetup: () -> Unit, onPair: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val link by app.status.link.collectAsState()
    val phase by app.status.talk.collectAsState()
    val banner by app.status.banner.collectAsState()
    val working by app.status.working.collectAsState()
    val policy by app.prefs.policy.collectAsState()
    val running by MuseLinkService.running.collectAsState()
    val continuousEnabled by app.prefs.continuousMode.collectAsState()
    val continuousMuted by app.prefs.continuousMuted.collectAsState()
    val continuousState by app.status.continuousState.collectAsState()
    val avatarRev by app.prefs.avatarRevision.collectAsState()
    val avatarLabel by app.prefs.avatarLabel.collectAsState()
    val customPack = remember(avatarRev) { TofuAvatarStore.activePack(context) }
    val remaining = listOf(setup.microphone, setup.notifications, setup.battery).count { !it }
    val home = HomeModel.of(HomeInputs(setup.essentials, remaining, link, phase, policy.paused, running, working, setup.microphone))
    LaunchedEffect(banner) {
        val shown = banner ?: return@LaunchedEffect
        delay(3000)
        app.status.banner.compareAndSet(shown, null)
    }
    val resident by app.prefs.showAvatar.collectAsState()
    val heard by app.status.heard.collectAsState()
    val reply by app.status.reply.collectAsState()
    HomePanel(
        home = home,
        banner = banner,
        dismiss = { app.status.banner.value = null },
        details = onDetails,
        resident = resident,
        quit = { MuseLinkService.quit(context) },
        toggle = { app.prefs.setAvatar(!resident) },
        transcript = listOf(heard, reply).filter { it.isNotBlank() }.joinToString("\n"),
        continuousEnabled = continuousEnabled,
        continuousMuted = continuousMuted,
        continuousState = continuousState,
        toggleContinuous = {
            val next = !continuousEnabled
            app.prefs.setContinuousMode(next)
            if (next && setup.essentials && setup.microphone) {
                MuseLinkService.start(context, withMicrophone = true)
            }
        },
        toggleMute = {
            val nextMuted = !continuousMuted
            app.prefs.setContinuousMuted(nextMuted)
            if (nextMuted) MuseLinkService.instance?.talk?.stopSpeakingAndTurn()
        },
        customPack = customPack,
        avatarLegend = avatarLabel.lowercase().take(12).ifBlank { "tofu" },
        press = {
            when (home.primary) {
                Primary.TALK -> if (phase == gg.neighbor.musedive.core.cue.TalkPhase.ANSWERING) {
                    TalkTrigger.interrupt(context)
                } else {
                    TalkTrigger.press(context)
                }
                Primary.SEND -> TalkTrigger.press(context)
                Primary.STOP -> context.startService(Intent(context, MuseLinkService::class.java).setAction(MuseLinkService.ACTION_STOP_WORK))
                Primary.RESUME -> app.prefs.setPaused(false)
                Primary.START -> MuseLinkService.start(context, withMicrophone = setup.microphone)
                Primary.PAIR -> onPair()
                Primary.SETUP -> onSetup()
            }
        },
    )
}

@Composable
internal fun HomePanel(
    home: HomeModel,
    banner: Finish?,
    dismiss: () -> Unit,
    details: () -> Unit,
    press: () -> Unit,
    resident: Boolean = true,
    toggle: () -> Unit = {},
    transcript: String = "",
    quit: () -> Unit = {},
    continuousEnabled: Boolean = false,
    continuousMuted: Boolean = false,
    continuousState: AppStatus.ContinuousState = AppStatus.ContinuousState.OFF,
    toggleContinuous: () -> Unit = {},
    toggleMute: () -> Unit = {},
    customPack: CustomAvatarPack? = null,
    avatarLegend: String = "tofu",
) {
    val waiting = home.primary == Primary.TALK && !home.talking
    val interrupting = home.look.mode == gg.neighbor.musedive.avatar.MuseMode.SPEAKING && home.primary == Primary.TALK
    val palette = LocalPalette.current
    val ink = palette.ink
    val label = stringResource(if (interrupting) R.string.action_interrupt else home.primary.label)
    val continuousListening = continuousState == AppStatus.ContinuousState.LISTENING
    val wakeStandby = continuousState == AppStatus.ContinuousState.WAKE_STANDBY
    val accent = if (home.problem) Signal.stop else tofuAccent(home.look, continuousListening, continuousMuted, wakeStandby)
    val phaseText = when {
        !home.talking && wakeStandby -> stringResource(R.string.continuous_wake_standby)
        !home.talking && continuousState == AppStatus.ContinuousState.LISTENING -> stringResource(R.string.continuous_listening)
        !home.talking && continuousState == AppStatus.ContinuousState.MUTED -> stringResource(R.string.continuous_muted)
        !home.talking && continuousState == AppStatus.ContinuousState.BLOCKED_APP -> stringResource(R.string.continuous_blocked_app)
        else -> stringResource(home.phase)
    }
    Box(Modifier.fillMaxSize().background(palette.paper), Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxSize().padding(horizontal = Space.side, vertical = Space.l),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("musedive · tofu", Modifier.weight(1f), style = MuseType.mono, color = ink)
                Key(stringResource(R.string.home_details), details)
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val side = minOf(340.dp, maxWidth - 32.dp, (maxHeight - 190.dp).coerceAtLeast(112.dp))
                Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.height(Space.l))
                    DisplayPanel(Modifier.fillMaxWidth(), press.takeIf { home.primary == Primary.TALK || home.primary == Primary.SEND }, label) {
                        TofuAvatar(
                            look = home.look,
                            modifier = Modifier.padding(top = Space.l).size(side),
                            continuousListening = continuousListening,
                            continuousMuted = continuousMuted,
                            wakeStandby = wakeStandby,
                            customPack = customPack,
                            showPanelBackdrop = true,
                        )
                        DisplayStrip(home.look, accent, avatarLegend, Modifier.padding(Space.l))
                    }
                    Text(
                        phaseText,
                        Modifier.fillMaxWidth().padding(vertical = Space.l)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        color = ink,
                        style = MuseType.phase,
                        textAlign = TextAlign.Start,
                    )
                    if (transcript.isNotEmpty()) Text(
                        transcript,
                        Modifier.fillMaxWidth().padding(bottom = Space.l),
                        style = MuseType.mono,
                        color = ink,
                    )
                    androidx.compose.material3.HorizontalDivider(color = ink.copy(alpha = .18f))
                    Row(
                        Modifier.fillMaxWidth().padding(top = Space.m),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.m),
                    ) {
                        Key(onClick = toggle, modifier = Modifier.weight(1f)) {
                            Lamp(Signal.done, resident)
                            Spacer(Modifier.width(Space.s))
                            Text(
                                stringResource(if (resident) R.string.avatar_hide else R.string.avatar_show),
                                color = ink,
                                style = MuseType.keySmall,
                            )
                        }
                        if (waiting) Key(label, press)
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = Space.m),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.m),
                    ) {
                        Key(onClick = toggleContinuous, modifier = Modifier.weight(1f)) {
                            Lamp(if (continuousListening) Signal.done else accent, continuousEnabled)
                            Spacer(Modifier.width(Space.s))
                            Text(
                                stringResource(if (continuousEnabled) R.string.continuous_short_on else R.string.continuous_short_off),
                                color = ink,
                                style = MuseType.keySmall,
                            )
                        }
                        if (continuousEnabled) {
                            Key(
                                stringResource(if (continuousMuted) R.string.action_unmute else R.string.action_mute),
                                toggleMute,
                            )
                        }
                    }
                }
            }
            Key(
                if (waiting) stringResource(R.string.action_stop) else label,
                if (waiting) quit else press,
                Modifier.fillMaxWidth().heightIn(min = 72.dp),
                fill = if (waiting || interrupting || home.primary == Primary.STOP) Signal.stop else Signal.hero,
                style = MuseType.phase,
            )
        }
        if (banner != null) {
            Row(
                Modifier.widthIn(max = 480.dp).fillMaxWidth().background(palette.surface)
                    .clickable(onClickLabel = stringResource(R.string.home_banner_close), onClick = dismiss)
                    .semantics { liveRegion = LiveRegionMode.Polite }.padding(Space.l),
                horizontalArrangement = Arrangement.spacedBy(Space.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Lamp(if (banner.ok) Signal.done else Signal.stop, true)
                Column(Modifier.weight(1f)) {
                    Text(banner.title, style = MuseType.phase)
                    Text(banner.body, style = MuseType.mono, maxLines = 3)
                }
                Text(stringResource(R.string.home_banner_close), style = MuseType.keySmall)
            }
        }
    }
}
