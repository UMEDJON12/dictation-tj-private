package com.umedjon.dictationtj.service

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.umedjon.dictationtj.MainActivity
import com.umedjon.dictationtj.NotificationChannels
import com.umedjon.dictationtj.R
import com.umedjon.dictationtj.data.PrefsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DictationAccessibilityService : AccessibilityService() {
    private var draftActive = false
    private var draftBaseText = ""
    private var lastDraftNode: AccessibilityNodeInfo? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally lightweight: we query focused input node on demand.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        _connected.value = false
        super.onDestroy()
    }

    fun startForegroundMic(text: String) {
        NotificationChannels.ensure(this)
        val open = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, NotificationChannels.DICTATION)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
        runCatching {
            ServiceCompat.startForeground(this, FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        }
    }

    fun stopForegroundMic() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    fun findEditableNode(): AccessibilityNodeInfo? {
        val focused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (focused != null && focused.isEditable) return focused

        val windows = runCatching { windows }.getOrNull().orEmpty()
        for (w in windows) {
            val root = runCatching { w.root }.getOrNull() ?: continue
            val f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null && f.isEditable) return f
        }
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null) {
            findFirstEditable(activeRoot)?.let { return it }
        }
        for (w in windows) {
            val root = runCatching { w.root }.getOrNull() ?: continue
            findFirstEditable(root)?.let { return it }
        }
        return null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val ch = node.getChild(i) ?: continue
            findFirstEditable(ch)?.let { return it }
        }
        return null
    }

    private fun isShowingHint(node: AccessibilityNodeInfo): Boolean {
        val s = PrefsStore.settings.value
        if (!s.detectHints) return false
        val txt = node.text?.toString()?.trim().orEmpty()
        return s.hints.any { it.trim() == txt }
    }

    fun getCurrentFieldText(): String? {
        val node = findEditableNode() ?: return null
        return if (isShowingHint(node)) "" else node.text?.toString().orEmpty()
    }

    fun beginDraft() {
        val node = findEditableNode()
        lastDraftNode = node
        draftBaseText = if (node == null || isShowingHint(node)) "" else node.text?.toString().orEmpty()
        draftActive = node != null
    }

    fun updateDraft(preview: String): Boolean {
        val node = lastDraftNode?.takeIf { runCatching { it.refresh() }.getOrDefault(false) } ?: findEditableNode() ?: return false
        lastDraftNode = node
        val full = compose(draftBaseText, preview)
        return setNodeText(node, full, keepFocus = true)
    }

    fun commitFinal(finalText: String, replaceAll: Boolean = false): Boolean {
        val node = lastDraftNode?.takeIf { runCatching { it.refresh() }.getOrDefault(false) } ?: findEditableNode()
        if (node == null) {
            resetDraft()
            return false
        }
        val targetText = when {
            replaceAll -> finalText
            draftActive -> compose(draftBaseText, finalText)
            isShowingHint(node) -> finalText
            else -> compose(node.text?.toString().orEmpty(), finalText)
        }
        resetDraft()
        val ok = setNodeText(node, targetText, keepFocus = true)
        if (ok && PrefsStore.settings.value.forceCursorEnd) {
            moveCursorToEnd(node, targetText.length)
        }
        return ok
    }

    fun resetDraft() {
        draftActive = false
        draftBaseText = ""
        lastDraftNode = null
    }

    fun clearField(): Boolean {
        val node = findEditableNode() ?: return false
        resetDraft()
        return setNodeText(node, "", keepFocus = true)
    }

    fun deleteLastSentence(): Pair<Boolean, String> {
        val node = findEditableNode() ?: return false to ""
        val txt = node.text?.toString().orEmpty().replace(Regex("\\s+"), " ").trim()
        if (txt.isEmpty()) return true to ""
        val lastPunct = txt.indexOfLast { it == '.' || it == '!' || it == '?' }
        if (lastPunct < 0) {
            setNodeText(node, "", keepFocus = true)
            return true to ""
        }
        val prevPunct = txt.substring(0, lastPunct).indexOfLast { it == '.' || it == '!' || it == '?' }
        val remaining = if (prevPunct < 0) "" else txt.substring(0, prevPunct + 1).trim()
        val result = if (remaining.isEmpty()) "" else remaining + PrefsStore.settings.value.aiEndSymbols
        setNodeText(node, result, keepFocus = true)
        return true to result
    }

    fun clickSendButton(): Boolean {
        val labels = listOf("OK", "Отправить", "Отправка", "Готово")
        val roots = buildList {
            runCatching { rootInActiveWindow }.getOrNull()?.let { add(it) }
            runCatching { windows }.getOrNull().orEmpty().forEach { w ->
                runCatching { w.root }.getOrNull()?.let { add(it) }
            }
        }
        for (root in roots) {
            for (lbl in labels) {
                val found = root.findAccessibilityNodeInfosByText(lbl)
                for (n in found) {
                    if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
            }
            val byId = root.findAccessibilityNodeInfosByViewId("oneme_message_input_right_outer_icon")
            for (n in byId) {
                if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            findByContentDesc(root, labels)?.let {
                if (it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        return false
    }

    private fun findByContentDesc(node: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString().orEmpty()
        if (desc.isNotEmpty() && node.isClickable && labels.any { desc.contains(it, ignoreCase = true) }) {
            return node
        }
        for (i in 0 until node.childCount) {
            val ch = node.getChild(i) ?: continue
            findByContentDesc(ch, labels)?.let { return it }
        }
        return null
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String, keepFocus: Boolean): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        if (ok && keepFocus && !node.isFocused) {
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        }
        return ok
    }

    private fun moveCursorToEnd(node: AccessibilityNodeInfo, len: Int) {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, len)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
        }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args) }
    }

    private fun compose(base: String, add: String): String {
        if (base.isEmpty()) return add
        if (add.isEmpty()) return base
        return if (base.last().isWhitespace()) base + add else "$base $add"
    }

    companion object {
        const val FG_NOTIF_ID = 44

        @Volatile
        var instance: DictationAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}
