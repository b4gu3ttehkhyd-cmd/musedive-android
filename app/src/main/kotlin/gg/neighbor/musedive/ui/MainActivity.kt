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
    /** Bumped on every onStop so Child Mode and Parent Mode automatically relock when leaving the app. */
    private val stopCount = mutableIntStateOf(0)
    /** Mirrors Compose ownerUiUnlocked so onStop knows whether Parent Setup is currently active. */
    @Volatile private var ownerUiUnlockedFlag: Boolean = false

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(Language.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        syncRecentsExclusion()
        setContent {
            MuseDiveTheme {
                Box(Modifier.fillMaxSize().background(LocalPalette.current.paper).safeDrawingPadding()) {
                    Root(
                        resumes = resumes.intValue,
                        stopCount = stopCount.intValue,
                        onSyncRecents = ::syncRecentsExclusion,
                        onOwnerUnlockedChanged = { ownerUiUnlockedFlag = it },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
        museDive.status.appInFront.value = true
        syncRecentsExclusion()
        museDive.appLock.maybeRebindAccessibilityAsync()
        if (!museDive.appLock.isParentDevice() && museDive.appLock.currentLockSchedule().enabled) {
            museDive.appLock.checkScheduleCatchUpAsync()
        }
        val shizuku = museDive.virtualDisplay.refreshShizukuStatus()
        if (museDive.appLock.hasPendingCleanRemoval() || museDive.appLock.hasSuspendedPackages()) {
            museDive.virtualDisplay.ensureShellService()
            if (museDive.virtualDisplay.isServerConnected) {
                museDive.appLock.retryPendingCleanRemovalAsync()
            }
        }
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
        syncRecentsExclusion()
        super.onPause()
    }

    override fun onStop() {
        stopCount.intValue++
        syncRecentsExclusion()
        super.onStop()
    }

    private fun syncRecentsExclusion() {
        val hide = museDive.appLock.shouldHideFromRecents()
        runCatching {
            val am = getSystemService(android.app.ActivityManager::class.java)
            am?.appTasks?.forEach { it.setExcludeFromRecents(hide) }
        }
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
private fun Root(
    resumes: Int,
    stopCount: Int,
    onSyncRecents: () -> Unit,
    onOwnerUnlockedChanged: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val app = context.museDive
    val paired by app.pairing.paired.collectAsState()
    val agreed by app.prefs.agreed.collectAsState()
    val deviceRole by app.prefs.deviceRole.collectAsState()
    val setup = remember(resumes, paired, agreed) { SetupState.read(context) }.copy(paired = paired, agreed = agreed)

    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var pairReturn by rememberSaveable { mutableStateOf(Screen.HOME) }
    var ownerUiUnlocked by remember { mutableStateOf(false) }
    var parentPinUnlocked by remember { mutableStateOf(false) }
    var pendingParentTarget by remember { mutableStateOf<Screen?>(null) }
    var showParentPinSetup by remember { mutableStateOf<Screen?>(null) }

    androidx.compose.runtime.LaunchedEffect(deviceRole) {
        onSyncRecents()
    }
    androidx.compose.runtime.LaunchedEffect(ownerUiUnlocked) {
        onOwnerUnlockedChanged(ownerUiUnlocked)
    }

    // Relock Child Mode and Parent Mode every time the app leaves the foreground (unless inside a Settings trip).
    androidx.compose.runtime.LaunchedEffect(stopCount) {
        if (stopCount > 0) {
            // Keep Child setup unlocked only while Device Admin activation prompt is actively open.
            if (!app.appLock.isDeviceAdminActivationAllowed()) {
                ownerUiUnlocked = false
            }
            parentPinUnlocked = false
            pendingParentTarget = null
            if (screen == Screen.PARENT || screen == Screen.PARENT_SETTINGS) {
                screen = Screen.HOME
            }
        }
    }

    fun requestOpenScreen(target: Screen) {
        if (target == Screen.PARENT || target == Screen.PARENT_SETTINGS) {
            // Parent Mode ALWAYS requires PIN every time it is opened.
            parentPinUnlocked = false
            if (PinAuth.hasPin(app)) {
                pendingParentTarget = target
            } else {
                showParentPinSetup = target
            }
        } else {
            parentPinUnlocked = false
            screen = target
        }
    }

    fun lockChildModeNow() {
        app.appLock.lockOwnerSession()
        ownerUiUnlocked = false
        parentPinUnlocked = false
        screen = Screen.HOME
    }

    showParentPinSetup?.let { target ->
        PinSetupDialog(
            title = "Set Parent Mode PIN",
            description = "Create a 4–8 digit PIN. Parent Mode will require this PIN every time it is opened.",
            onDismiss = { showParentPinSetup = null },
            onSave = { pin ->
                if (PinAuth.savePin(app, pin)) {
                    showParentPinSetup = null
                    parentPinUnlocked = true
                    screen = target
                }
            },
        )
    }

    pendingParentTarget?.let { target ->
        PinGateDialog(
            title = "Parent Mode PIN",
            subtitle = "Enter the Owner PIN to open Parent Mode.",
            onDismiss = { pendingParentTarget = null },
            onVerify = { pin ->
                val ok = PinAuth.verifyPin(app, pin, failAlertCode = "tamper_attempt:parent_mode_pin")
                if (ok) {
                    pendingParentTarget = null
                    parentPinUnlocked = true
                    screen = target
                }
                ok
            },
        )
    }

    // 1. First-launch role picker when no role has been selected yet.
    if (deviceRole == gg.neighbor.musedive.AppPrefs.DeviceRole.UNSET) {
        RolePickerScreen(
            onPickedChild = {
                ownerUiUnlocked = true
                screen = Screen.HOME
            },
            onPickedParent = {
                ownerUiUnlocked = false
                parentPinUnlocked = false
                screen = Screen.HOME
            },
        )
        return
    }

    // 2. Locked Child Mode: hide all settings, limit controls, and unblock controls.
    if (deviceRole == gg.neighbor.musedive.AppPrefs.DeviceRole.CHILD && !ownerUiUnlocked) {
        ChildHomeScreen(
            setup = setup,
            onOwnerUnlocked = {
                ownerUiUnlocked = true
                screen = Screen.HOME
            },
        )
        return
    }

    // 3. Guard direct navigation into Parent screens if parentPinUnlocked was cleared.
    if ((screen == Screen.PARENT || screen == Screen.PARENT_SETTINGS) && !parentPinUnlocked) {
        screen = Screen.HOME
    }

    BackHandler(enabled = screen != Screen.HOME) {
        screen = when (screen) {
            Screen.PARENT -> {
                if (parentPinUnlocked) Screen.PARENT_SETTINGS else Screen.HOME
            }
            Screen.PARENT_SETTINGS -> {
                parentPinUnlocked = false
                Screen.HOME
            }
            Screen.PAIRING -> pairReturn
            else -> Screen.HOME
        }
    }

    val childLockCallback: (() -> Unit)? =
        if (deviceRole == gg.neighbor.musedive.AppPrefs.DeviceRole.CHILD) ::lockChildModeNow else null

    when (screen) {
        Screen.HOME -> HomeScreen(
            setup = setup,
            onPair = {
                pairReturn = Screen.HOME
                screen = Screen.PAIRING
            },
            onOpenPage = ::requestOpenScreen,
            onLockChildMode = childLockCallback,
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
            onOpenParentDashboard = { requestOpenScreen(Screen.PARENT) },
            onOpenServer = { screen = Screen.SERVER },
            onBack = { screen = Screen.HOME },
        )
        Screen.PARENT_SETTINGS -> ParentSettingsPage(
            onOpenParentDashboard = { screen = Screen.PARENT },
            onBack = {
                parentPinUnlocked = false
                screen = Screen.HOME
            },
        )
        Screen.PARENT -> ParentScreen(
            onBack = {
                parentPinUnlocked = false
                screen = Screen.HOME
            },
        )
        Screen.SERVER -> ServerPage(onBack = { screen = Screen.HOME })
        Screen.OTHER -> OtherSettingsPage(
            setup = setup,
            onOpenServer = { screen = Screen.SERVER },
            onBack = { screen = Screen.HOME },
        )
    }
}
