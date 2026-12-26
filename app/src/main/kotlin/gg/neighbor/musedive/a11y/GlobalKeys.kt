// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import gg.neighbor.musedive.core.command.EditOp
import gg.neighbor.musedive.core.command.GlobalAction
import gg.neighbor.musedive.core.command.ImeKey
import gg.neighbor.musedive.core.command.KeyAction
import gg.neighbor.musedive.core.command.TextField
import gg.neighbor.musedive.core.command.TextInsert
import gg.neighbor.musedive.vdisplay.VirtualDisplayController

/** `phone.key` on Android (DESIGN.md 6.4): global actions, input-method keys, and node actions as fallbacks. */
object GlobalKeys {
    fun id(action: GlobalAction): Int? = when (action) {
        GlobalAction.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
        GlobalAction.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
        GlobalAction.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
        GlobalAction.NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
        GlobalAction.QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
        GlobalAction.POWER_DIALOG -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
        GlobalAction.LOCK_SCREEN -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else null
        GlobalAction.TAKE_SCREENSHOT ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else null
    }

    fun virtualKeyCode(action: GlobalAction): Int? = when (action) {
        GlobalAction.BACK -> KeyEvent.KEYCODE_BACK
        GlobalAction.HOME -> KeyEvent.KEYCODE_HOME
        GlobalAction.RECENTS -> KeyEvent.KEYCODE_APP_SWITCH
        else -> null
    }

    /** Returns how the key went out, or null when it cannot be pressed here. */
    fun press(
        service: AccessibilityService,
        entry: TextEntry,
        action: KeyAction,
        field: TextField?,
        virtualDisplay: VirtualDisplayController? = null,
    ): String? {
        val node = field?.ref as? AccessibilityNodeInfo
        return when (action) {
            is KeyAction.Global -> if (virtualDisplay?.isActive == true) {
                val trusted = virtualDisplay.displayState.value == VirtualDisplayController.DisplayState.ACTIVE
                if (!trusted && (action.action == GlobalAction.HOME || action.action == GlobalAction.RECENTS)) {
                    null
                } else {
                    virtualKeyCode(action.action)?.takeIf(virtualDisplay::keyEvent)?.let { "virtual_key" }
                }
            } else {
                id(action.action)?.takeIf(service::performGlobalAction)?.let { "global_action" }
            }
            KeyAction.Enter -> field?.let(entry::enter)
            KeyAction.Backspace -> when {
                entry.sendKey(KeyEvent.KEYCODE_DEL) -> "ime_key"
                field != null && TextInsert.canRewrite(field) ->
                    TextInsert.backspace(field)?.takeIf { entry.setText(field, it.value, it.caret) }?.let { "set_text" }
                else -> null
            }
            is KeyAction.Ime -> if (entry.sendKey(keyCode(action.key))) "ime_key" else fallback(entry, action.key, field, node)
            is KeyAction.Edit -> node?.let { edit(entry, it, action.op, field) }
        }
    }

    private fun keyCode(key: ImeKey) = when (key) {
        ImeKey.TAB -> KeyEvent.KEYCODE_TAB
        ImeKey.SPACE -> KeyEvent.KEYCODE_SPACE
        ImeKey.UP -> KeyEvent.KEYCODE_DPAD_UP
        ImeKey.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
        ImeKey.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
        ImeKey.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
    }

    /** Below Android 13 there is no input method to send keys through. */
    private fun fallback(entry: TextEntry, key: ImeKey, field: TextField?, node: AccessibilityNodeInfo?): String? = when (key) {
        ImeKey.SPACE -> field?.takeIf(TextInsert::canRewrite)?.let { f ->
            TextInsert.apply(f, " ", clear = false).takeIf { entry.setText(f, it.value, it.caret) }?.let { "set_text" }
        }
        ImeKey.TAB -> node?.focusSearch(View.FOCUS_FORWARD)?.takeIf { it.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }?.let { "focus_next" }
        ImeKey.LEFT, ImeKey.RIGHT -> node?.let {
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT, AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER)
                putBoolean(AccessibilityNodeInfo.ACTION_ARGUMENT_EXTEND_SELECTION_BOOLEAN, false)
            }
            val action = if (key == ImeKey.LEFT) {
                AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY
            } else {
                AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
            }
            if (it.performAction(action, args)) "caret_move" else null
        }
        ImeKey.UP, ImeKey.DOWN -> null
    }

    private fun edit(entry: TextEntry, node: AccessibilityNodeInfo, op: EditOp, field: TextField?): String? {
        val done = when (op) {
            EditOp.SELECT_ALL -> entry.select(node, 0, field?.text?.length ?: 0)
            EditOp.COPY -> node.performAction(AccessibilityNodeInfo.ACTION_COPY)
            EditOp.CUT -> node.performAction(AccessibilityNodeInfo.ACTION_CUT)
            EditOp.PASTE -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        return if (done) "node_action" else null
    }
}
