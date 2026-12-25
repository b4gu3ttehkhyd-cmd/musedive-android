// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import gg.neighbor.musedive.core.command.TextField
import gg.neighbor.musedive.vdisplay.VirtualDisplayController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Text entry into the focused field: set_text, paste and the accessibility input method (DESIGN.md 6.3). */
class TextEntry(
    private val service: AccessibilityService,
    private val displayId: Int = Display.DEFAULT_DISPLAY,
    private val virtualDisplay: VirtualDisplayController? = null,
) {
    fun focused(): TextField? {
        if (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windows = runCatching { service.windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
                .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .sortedByDescending { it.layer }
            for (window in windows) {
                val root = window.root ?: continue
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.isEditable) return field(focused)
            }
            for (window in windows) {
                val root = window.root ?: continue
                findEditable(root, focusedOnly = true, intArrayOf(1_000))?.let { return field(it) }
            }
            return null
        }
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        return if (node.isEditable) field(node) else null
    }

    fun reread(field: TextField): TextField? {
        val node = field.ref as? AccessibilityNodeInfo ?: return null
        if (!node.refresh()) return null
        return field(node)
    }

    fun setText(field: TextField, value: String, caret: Int): Boolean {
        val node = field.ref as? AccessibilityNodeInfo ?: return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        select(node, caret, caret)
        return true
    }

    /**
     * The clip is marked sensitive (Android 13+) so the system does not preview it. A password is taken off the
     * clipboard as soon as it is pasted: the paste reads the clip while the action runs, and below Android 13 the
     * keyboard's clipboard history would otherwise keep it in plain text.
     */
    suspend fun paste(field: TextField, text: String, replaceAll: Boolean): Boolean {
        val node = field.ref as? AccessibilityNodeInfo ?: return false
        val clip = ClipData.newPlainText("MuseDive", text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        val clipboard = service.getSystemService(ClipboardManager::class.java)
        val set = withContext(Dispatchers.Main) { runCatching { clipboard.setPrimaryClip(clip) }.isSuccess }
        if (!set) return false
        if (replaceAll) select(node, 0, field.text.length)
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (field.password || node.isPassword) withContext(Dispatchers.Main) { runCatching { clear(clipboard) } }
        return pasted
    }

    private fun clear(clipboard: ClipboardManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
    }

    fun imeCommit(field: TextField, text: String, replaceAll: Boolean): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY) {
            val vd = virtualDisplay?.takeIf { it.isActive } ?: return false
            val node = field.ref as? AccessibilityNodeInfo
            if (replaceAll && node != null) {
                select(node, 0, field.text.length)
                vd.keyEvent(KeyEvent.KEYCODE_DEL)
            }
            return vd.inputText(text)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val connection = service.inputMethod?.currentInputConnection ?: return false
        if (replaceAll) connection.setSelection(0, field.text.length)
        connection.commitText(text, 1, null)
        return true
    }

    /** The field's own Enter action (Send, Search, Next…), else an Enter key from the input method. */
    fun enter(field: TextField): String? {
        val node = field.ref as? AccessibilityNodeInfo
        if (node != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.refresh()
            val imeEnter = AccessibilityAction.ACTION_IME_ENTER
            if (node.actionList.any { it.id == imeEnter.id } && node.performAction(imeEnter.id)) return "ime_enter_action"
        }
        return if (sendKey(KeyEvent.KEYCODE_ENTER)) "ime_key" else null
    }

    fun sendKey(keyCode: Int): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY) {
            val vd = virtualDisplay?.takeIf { it.isActive } ?: return false
            return vd.keyEvent(keyCode)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val connection = service.inputMethod?.currentInputConnection ?: return false
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return true
    }

    fun select(node: AccessibilityNodeInfo, start: Int, end: Int): Boolean {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    private fun findEditable(node: AccessibilityNodeInfo, focusedOnly: Boolean, budget: IntArray): AccessibilityNodeInfo? {
        if (budget[0]-- <= 0) return null
        if (node.isEditable && node.isVisibleToUser && (!focusedOnly || node.isFocused)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findEditable(child, focusedOnly, budget)?.let { return it }
        }
        return null
    }

    private fun field(node: AccessibilityNodeInfo): TextField {
        val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        return TextField(text, node.textSelectionStart, node.textSelectionEnd, node.isPassword, node)
    }
}
