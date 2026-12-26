// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.ui.theme.LocalPalette
import gg.neighbor.musedive.ui.theme.MuseDiveTheme
import gg.neighbor.musedive.vdisplay.VirtualDisplayController

/** The app's one activity: minimal background controller home and pairing. */
class MainActivity : ComponentActivity() {
    /** Bumped on every resume, so the screen re-reads live Accessibility state after a trip to Settings. */
    private val resumes = mutableIntStateOf(0)

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            MuseDiveTheme {
                Box(Modifier.fillMaxSize().background(LocalPalette.current.paper).safeDrawingPadding()) {
                    Root(resumes.intValue)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
        museDive.status.appInFront.value = true
        runCatching {
            val am = getSystemService(android.app.ActivityManager::class.java)
            am?.appTasks?.firstOrNull()?.setExcludeFromRecents(museDive.appLock.shouldHideFromRecents())
        }
        val shizuku = museDive.virtualDisplay.refreshShizukuStatus()
        if (shizuku == VirtualDisplayController.ShizukuState.READY &&
            museDive.prefs.backgroundDisplay.value &&
            MuseLinkService.running.value &&
            !museDive.virtualDisplay.isActive
        ) {
            museDive.virtualDisplay.start()
        }
    }

    override fun onPause() {
        museDive.status.appInFront.value = false
        super.onPause()
    }
}

enum class Screen {
    HOME,
    PAIRING,
    CONNECTION,
    DISPLAY,
    APP_LOCK,
    PARENT_SETTINGS,
    PARENT,
    SERVER,
    OTHER,
}

@Composable
private fun Root(resumes: Int) {
    val context = LocalContext.current
    val paired by context.museDive.pairing.paired.collectAsState()
    val agreed by context.museDive.prefs.agreed.collectAsState()
    val setup = remember(resumes, paired, agreed) { SetupState.read(context) }.copy(paired = paired, agreed = agreed)
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var pairReturn by rememberSaveable { mutableStateOf(Screen.HOME) }
    BackHandler(enabled = screen != Screen.HOME) {
        screen = when (screen) {
            Screen.PARENT -> Screen.PARENT_SETTINGS
            Screen.PAIRING -> pairReturn
            else -> Screen.HOME
        }
    }
    when (screen) {
        Screen.HOME -> HomeScreen(
            setup = setup,
            onPair = {
                pairReturn = Screen.HOME
                screen = Screen.PAIRING
            },
            onOpenPage = { screen = it },
        )
        Screen.PAIRING -> PairingScreen(onBack = { screen = pairReturn })
        Screen.CONNECTION -> ConnectionPage(
            setup = setup,
            onPair = {
                pairReturn = Screen.CONNECTION
                screen = Screen.PAIRING
            },
            onBack = { screen = Screen.HOME },
        )
        Screen.DISPLAY -> DisplayPage(
            onOpenServer = { screen = Screen.SERVER },
            onBack = { screen = Screen.HOME },
        )
        Screen.APP_LOCK -> AppLockPage(
            onOpenParentDashboard = { screen = Screen.PARENT },
            onOpenServer = { screen = Screen.SERVER },
            onBack = { screen = Screen.HOME },
        )
        Screen.PARENT_SETTINGS -> ParentSettingsPage(
            onOpenParentDashboard = { screen = Screen.PARENT },
            onBack = { screen = Screen.HOME },
        )
        Screen.PARENT -> ParentScreen(onBack = { screen = Screen.PARENT_SETTINGS })
        Screen.SERVER -> ServerPage(onBack = { screen = Screen.HOME })
        Screen.OTHER -> OtherSettingsPage(setup = setup, onBack = { screen = Screen.HOME })
    }
}
