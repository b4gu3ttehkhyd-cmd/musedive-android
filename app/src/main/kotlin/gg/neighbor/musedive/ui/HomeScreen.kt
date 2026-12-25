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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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

/** Minimal background controller screen: one Start/Stop button, clear Running/Stopped status, and essential setup. */
@Composable
fun HomeScreen(setup: SetupState, onPair: () -> Unit) {
    val context = LocalContext.current
    val app = context.museDive
    val link by app.status.link.collectAsState()
    val working by app.status.working.collectAsState()
    val running by MuseLinkService.running.collectAsState()

    ControllerHome(
        setup = setup,
        running = running,
        link = link,
        working = working,
        onToggle = {
            if (running) {
                MuseLinkService.quit(context)
            } else {
                MuseLinkService.start(context)
            }
        },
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
    onToggle: () -> Unit,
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
    val statusDetail = when {
        !running && !setup.essentials -> stringResource(R.string.controller_setup_hint)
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
                    enabled = running || setup.essentials,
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
                if (!setup.accessibility) {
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
