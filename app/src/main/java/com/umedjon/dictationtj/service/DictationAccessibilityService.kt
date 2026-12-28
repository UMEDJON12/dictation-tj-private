package com.umedjon.dictationtj.service

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.view.ViewCompat
import com.umedjon.dictationtj.DictateActivity
import com.umedjon.dictationtj.MainActivity
import com.umedjon.dictationtj.NotificationChannels
import com.umedjon.dictationtj.R
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.PrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

class DictationAccessibilityService : AccessibilityService() {
    private var draftActive = false
    private var draftBaseText = ""
    private var lastDraftNode: AccessibilityNodeInfo? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    private var windowManager: WindowManager? = null
    private var overlayButton: Button? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayVisible = false
    private var lastImeVisible = false
    private val delayedOverlayRefresh = Runnable { refreshOverlayVisibility() }
    private val autoFocusOverlayRunnable = Runnable { focusOverlayButtonNow() }
    private var a11yBtnCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null

    private var volDownHandled = false
    private val volLongPressRunnable = Runnable {
        if (PrefsStore.settings.value.volumeKeyShortcut) {
            volDownHandled = true
            DictationController.toggleDictation(this, source = "volume_key")
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        windowManager = getSystemService(WindowManager::class.java)
        registerAccessibilityButton()
        observeUiState()
        refreshOverlayVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_FOCUSED
        ) {
            refreshOverlayVisibility()
            // Re-check once after Gboard/IME finishes animating into its final height.
            mainHandler.removeCallbacks(delayedOverlayRefresh)
            mainHandler.postDelayed(delayedOverlayRefresh, 200L)
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!PrefsStore.settings.value.volumeKeyShortcut) return false
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        volDownHandled = false
                        mainHandler.removeCallbacks(volLongPressRunnable)
                        mainHandler.postDelayed(volLongPressRunnable, 600L)
                    }
                    return false
                }
                KeyEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(volLongPressRunnable)
                    if (volDownHandled) {
                        volDownHandled = false
                        return true
                    }
                }
            }
        }
        return false
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        mainHandler.removeCallbacks(volLongPressRunnable)
        mainHandler.removeCallbacks(delayedOverlayRefresh)
        mainHandler.removeCallbacks(autoFocusOverlayRunnable)
        a11yBtnCallback?.let {
            runCatching { accessibilityButtonController.unregisterAccessibilityButtonCallback(it) }
        }
        a11yBtnCallback = null
        stateJob?.cancel()
        serviceScope.cancel()
        removeOverlay()
        if (instance === this) instance = null
        _connected.value = false
        super.onDestroy()
    }

    private fun registerAccessibilityButton() {
        runCatching {
            val cb = object : AccessibilityButtonController.AccessibilityButtonCallback() {
                override fun onClicked(controller: AccessibilityButtonController) {
                    triggerFromAccessibility("a11y_button")
                }
            }
            a11yBtnCallback = cb
            accessibilityButtonController.registerAccessibilityButtonCallback(cb)
        }
    }

    private fun triggerFromAccessibility(source: String) {
        val hasMic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasMic || (DictationController.state.value == DictationUiState.IDLE && DictationController.launchPreflightError() != null)) {
            startActivity(Intent(this, DictateActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            return
        }
        DictationController.toggleDictation(this, source = source)
    }

    private fun observeUiState() {
        stateJob?.cancel()
        stateJob = serviceScope.launch {
            launch {
                DictationController.state.collect {
                    updateOverlayAppearance(it)
                    refreshOverlayVisibility()
                }
            }
            launch {
                PrefsStore.settings.collect {
                    refreshOverlayVisibility()
                }
            }
        }
    }

    fun refreshOverlayVisibility() {
        mainHandler.post {
            val s = PrefsStore.settings.value
            val uiState = DictationController.state.value
            val imeRect = findKeyboardBounds()
            val imeNowVisible = imeRect != null
            val imeJustOpened = imeNowVisible && !lastImeVisible
            lastImeVisible = imeNowVisible

            if (uiState != DictationUiState.IDLE) {
                mainHandler.removeCallbacks(autoFocusOverlayRunnable)
            }

            val shouldShow = when (s.overlayMode) {
                "off" -> false
                "always" -> true
                else -> imeNowVisible || uiState != DictationUiState.IDLE
            }
            if (shouldShow) {
                if (!overlayVisible) {
                    showOverlay(imeRect)
                } else {
                    positionOverlay(imeRect)
                }
                if (imeJustOpened &&
                    overlayVisible &&
                    s.overlayAutoFocusOnKeyboard &&
                    uiState == DictationUiState.IDLE
                ) {
                    mainHandler.removeCallbacks(autoFocusOverlayRunnable)
                    mainHandler.postDelayed(autoFocusOverlayRunnable, 180L)
                }
            } else {
                mainHandler.removeCallbacks(autoFocusOverlayRunnable)
                if (overlayVisible) {
                    removeOverlay()
                }
            }
        }
    }

    /** Returns the on-screen bounds of the active IME (Gboard, Samsung, SwiftKey, etc.), or null if closed. */
    private fun findKeyboardBounds(): Rect? {
        return runCatching {
            val imeWin = windows.orEmpty().firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                ?: return@runCatching null
            val r = Rect()
            imeWin.getBoundsInScreen(r)
            if (r.height() > dp(60)) r else null
        }.getOrNull()
    }

    private fun computeOverlayXY(imeRect: Rect?, btnWidth: Int, btnHeight: Int): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val margin = dp(10)
        val topSafe = dp(48)
        val bottomSafe = dp(84)
        val s = PrefsStore.settings.value

        val defaultX = when (s.overlayPosition) {
            "top_left" -> margin
            "top_center" -> ((screenW - btnWidth) / 2).coerceAtLeast(margin)
            else -> (screenW - btnWidth - margin).coerceAtLeast(margin)
        }
        val x = if (s.overlayCustomPos) s.overlayX.coerceIn(4, (screenW - btnWidth - 4).coerceAtLeast(4)) else defaultX

        // Always anchor right ABOVE the real top edge of Gboard when open, never covering keys!
        val y = if (imeRect != null) {
            val aboveIme = imeRect.top - btnHeight - dp(8)
            val chosen = if (s.overlayCustomPos) s.overlayY.coerceAtMost(aboveIme) else aboveIme
            chosen.coerceIn(topSafe, (screenH - btnHeight - margin).coerceAtLeast(topSafe))
        } else if (s.overlayCustomPos) {
            s.overlayY.coerceIn(topSafe, (screenH - btnHeight - bottomSafe).coerceAtLeast(topSafe))
        } else {
            (screenH - btnHeight - bottomSafe).coerceAtLeast(topSafe)
        }
        return x to y
    }

    private fun positionOverlay(imeRect: Rect?) {
        val btn = overlayButton ?: return
        val lp = overlayParams ?: return
        val wm = windowManager ?: return
        val bw = if (btn.width > 0) btn.width else lp.width.coerceAtLeast(dp(124))
        val bh = if (btn.height > 0) btn.height else lp.height.coerceAtLeast(dp(48))
        val (nx, ny) = computeOverlayXY(imeRect, bw, bh)
        if (lp.x != nx || lp.y != ny) {
            lp.x = nx
            lp.y = ny
            runCatching { wm.updateViewLayout(btn, lp) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay(imeRect: Rect?) {
        val wm = windowManager ?: return
        if (overlayButton != null) return

        val minSize = dp(48)
        val width = dp(132).coerceAtLeast(minSize)
        val height = dp(48).coerceAtLeast(minSize)
        val (ix, iy) = computeOverlayXY(imeRect, width, height)
        val lp = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ix
            y = iy
        }

        val btn = Button(this).apply {
            isAllCaps = false
            minimumWidth = minSize
            minimumHeight = minSize
            minWidth = minSize
            minHeight = minSize
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            elevation = dp(8).toFloat()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener {
                mainHandler.removeCallbacks(autoFocusOverlayRunnable)
                triggerFromAccessibility("overlay_button")
            }
            setOnLongClickListener {
                runCatching {
                    startActivity(Intent(this@DictationAccessibilityService, MainActivity::class.java).apply {
                        putExtra("open_settings", true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    })
                }
                true
            }
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        btn.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (dragging || abs(dx) > dp(10) || abs(dy) > dp(10)) {
                        dragging = true
                        val dm = resources.displayMetrics
                        lp.x = (startX + dx).coerceIn(4, (dm.widthPixels - width - 4).coerceAtLeast(4))
                        lp.y = (startY + dy).coerceIn(dp(48), (dm.heightPixels - height - dp(16)).coerceAtLeast(dp(48)))
                        runCatching { wm.updateViewLayout(btn, lp) }
                        true
                    } else false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        PrefsStore.update { it.copy(overlayCustomPos = true, overlayX = lp.x, overlayY = lp.y) }
                        dragging = false
                        true
                    } else false
                }
                else -> false
            }
        }

        overlayButton = btn
        overlayParams = lp
        updateOverlayAppearance(DictationController.state.value)
        runCatching {
            wm.addView(btn, lp)
            overlayVisible = true
        }.onFailure {
            overlayButton = null
            overlayParams = null
            overlayVisible = false
        }
    }

    private fun updateOverlayAppearance(state: DictationUiState) {
        val btn = overlayButton ?: return
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setColor(
                when (state) {
                    DictationUiState.RECORDING -> Color.parseColor("#D93025")
                    DictationUiState.PROCESSING -> Color.parseColor("#B06000")
                    DictationUiState.IDLE -> Color.parseColor("#1B6EF3")
                }
            )
            setStroke(dp(2), Color.WHITE)
        }
        btn.background = bg
        btn.text = when (state) {
            DictationUiState.RECORDING -> getString(R.string.overlay_btn_recording)
            DictationUiState.PROCESSING -> getString(R.string.overlay_btn_processing)
            DictationUiState.IDLE -> getString(R.string.overlay_btn_idle)
        }
        btn.contentDescription = when (state) {
            DictationUiState.RECORDING -> getString(R.string.overlay_stop_desc)
            DictationUiState.PROCESSING -> getString(R.string.overlay_processing_desc)
            DictationUiState.IDLE -> getString(R.string.overlay_start_desc)
        }
        ViewCompat.setStateDescription(
            btn,
            when (state) {
                DictationUiState.RECORDING -> getString(R.string.overlay_state_recording)
                DictationUiState.PROCESSING -> getString(R.string.overlay_state_processing)
                DictationUiState.IDLE -> getString(R.string.overlay_state_idle)
            }
        )
    }

    private fun removeOverlay() {
        mainHandler.removeCallbacks(autoFocusOverlayRunnable)
        val btn = overlayButton ?: return
        runCatching { windowManager?.removeView(btn) }
        overlayButton = null
        overlayParams = null
        overlayVisible = false
    }

    fun applyPostDictationFocus(mode: String, delayMs: Long = 120L) {
        mainHandler.removeCallbacks(autoFocusOverlayRunnable)
        mainHandler.postDelayed({
            if (mode == "button") {
                focusOverlayButtonNow()
            } else {
                focusInputNodeNow()
            }
        }, delayMs)
    }

    private fun focusOverlayButtonNow() {
        val btn = overlayButton ?: return
        if (!overlayVisible || !btn.isAttachedToWindow) return
        runCatching {
            btn.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
            btn.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }

    private fun focusInputNodeNow() {
        val node = findEditableNode() ?: return
        runCatching {
            if (!node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        }
    }

    fun announce(text: String): Boolean {
        val btn = overlayButton ?: return false
        if (text.isBlank()) return false
        mainHandler.post {
            runCatching { btn.announceForAccessibility(text) }
        }
        return true
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics,
    ).toInt()

    fun startForegroundMic(text: String) {
        NotificationChannels.ensure(this)
        val open = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java).putExtra("open_settings", true),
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
        val txt = node.text?.toString().orEmpty()
        return Defaults.isHintText(txt, s.hints)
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
