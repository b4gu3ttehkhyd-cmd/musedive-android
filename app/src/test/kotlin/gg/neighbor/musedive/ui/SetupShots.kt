// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import gg.neighbor.musedive.AppStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = Shots.PHONE, sdk = [35])
class SetupShots {
    @get:Rule val compose = createComposeRule()

    @Test fun controllerStoppedReadyToStart() {
        var toggled = 0
        compose.shoot("controller_stopped") {
            ControllerHome(
                setup = SetupState(agreed = true, accessibility = true, paired = true),
                running = false,
                link = AppStatus.Link.Off,
                working = false,
                onToggle = { toggled++ },
                onPair = {},
                onOpenAccessibility = {},
                onOpenAppInfo = {},
                onAgree = {},
            )
        }
        compose.onNodeWithText("Stopped").assertIsDisplayed()
        compose.onNodeWithText("Start").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, toggled)
    }

    @Test fun controllerRunningConnected() {
        var toggled = 0
        compose.shoot("controller_running") {
            ControllerHome(
                setup = SetupState(agreed = true, accessibility = true, paired = true),
                running = true,
                link = AppStatus.Link.Ready,
                working = false,
                onToggle = { toggled++ },
                onPair = {},
                onOpenAccessibility = {},
                onOpenAppInfo = {},
                onAgree = {},
            )
        }
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText("Connected to Muse").assertIsDisplayed()
        compose.onNodeWithText("Stop").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, toggled)
    }

    @Test fun controllerBackgroundDisplayActive() {
        compose.shoot("controller_vdisplay") {
            ControllerHome(
                setup = SetupState(agreed = true, accessibility = true, paired = true),
                running = true,
                link = AppStatus.Link.Ready,
                working = false,
                backgroundDisplay = true,
                shizukuState = gg.neighbor.musedive.vdisplay.VirtualDisplayController.ShizukuState.READY,
                displayState = gg.neighbor.musedive.vdisplay.VirtualDisplayController.DisplayState.ACTIVE,
                onToggle = {},
                onPair = {},
                onOpenAccessibility = {},
                onOpenAppInfo = {},
                onAgree = {},
            )
        }
        compose.onNodeWithText("Hidden virtual display active").assertIsDisplayed()
        compose.onNodeWithText("Shizuku").assertIsDisplayed()
    }

    @Test fun controllerNeedsSetupDisablesStart() {
        var openedA11y = false
        var openedPair = false
        compose.shoot("controller_setup_needed") {
            ControllerHome(
                setup = SetupState(agreed = true, accessibility = false, paired = false),
                running = false,
                link = AppStatus.Link.Off,
                working = false,
                onToggle = {},
                onPair = { openedPair = true },
                onOpenAccessibility = { openedA11y = true },
                onOpenAppInfo = {},
                onAgree = {},
            )
        }
        compose.onNodeWithText("Start").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Pair with Muse").assertIsDisplayed().performClick()
        compose.onNodeWithText("Open Accessibility settings").assertIsDisplayed().performClick()
        assertTrue(openedPair)
        assertTrue(openedA11y)
    }

    @Test fun windowsPairingWalkthrough() {
        compose.shoot("pair_options") { PairingScreen {} }
        compose.onNodeWithText("Windows").performClick()
        compose.onNodeWithText("muse-pair-windows", substring = true).assertExists()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Get an SDK token", substring = true).assertExists()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Scan QR code").assertIsDisplayed()
    }

    @Config(qualifiers = "+ja")
    @Test fun macPairingWalkthrough() {
        compose.shoot("pair_options_ja") { PairingScreen {} }
        compose.onNodeWithText("Mac").performClick()
        compose.onNodeWithText("museearth.ai/download/muse-pair", substring = true).assertExists()
        compose.onNodeWithText("次へ").performClick()
        compose.onNodeWithText("次へ").performClick()
        compose.onNodeWithText("QR コードを読み取る").assertIsDisplayed()
    }

    @Test fun pairing() = compose.shoot("pairing") { PairingScreen {} }

    @Test fun noMacHelp() = checkHelp("No Mac? Advanced setup", "Revoke")

    @Config(qualifiers = "+ja")
    @Test fun noMacHelpJa() = checkHelp("Mac がない場合（上級者向け）", "解除")

    private fun checkHelp(label: String, cleanup: String) {
        compose.shoot("pairing_" + cleanup) { PairingScreen {} }
        val help = compose.onNodeWithText(label)
        val details = compose.onNodeWithText("SSH", substring = true)
        details.assertDoesNotExist()
        help.assertIsDisplayed().performClick()
        details.assertIsDisplayed()
        compose.onNodeWithText("ADB", substring = true).assertExists()
        compose.onNodeWithText(cleanup, substring = true).assertExists()
        help.performClick()
        details.assertDoesNotExist()
    }
}
