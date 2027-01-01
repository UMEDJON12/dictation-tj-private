package com.umedjon.dictationtj.service

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.view.ViewCompat
import com.umedjon.dictationtj.DictateActivity
import com.umedjon.dictationtj.MainActivity
import com.umedjon.dictationtj.NotificationChannels
import com.umedjon.dictationtj.R
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.EngineKind
import com.umedjon.dictationtj.data.HistoryItem
import com.umedjon.dictationtj.data.LiveLangMode
import com.umedjon.dictationtj.data.LiveThinkingLevel
import com.umedjon.dictationtj.data.MicGainMode
import com.umedjon.dictationtj.data.OverlayMode
import com.umedjon.dictationtj.data.OverlayPosition
import com.umedjon.dictationtj.data.PostDictationFocus
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.util.AudioUtils
import com.umedjon.dictationtj.util.TtsHelper
import java.io.File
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
    private var draftWritten = false
    private var draftBaseText = ""
    private var lastDraftNode: AccessibilityNodeInfo? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    private var windowManager: WindowManager? = null
    private var overlayButton: Button? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayVisible = false
    private var modalOverlayView: View? = null
    private var modalBackCallback: Any? = null
    private var modalPlayer: MediaPlayer? = null
    private var modalPlayingIndex: Int = -1
    private var lastImeVisible = false
    private val delayedOverlayRefresh = Runnable { refreshOverlayVisibility() }
    private val autoFocusOverlayRunnable = Runnable { focusOverlayButtonNow() }
    private var recentEditableNode: AccessibilityNodeInfo? = null
    private var recentEditableAtMs: Long = 0L
    private var pendingHintLearnRunnable: Runnable? = null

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
        observeUiState()
        refreshOverlayVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            type == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
        ) {
            val editable = runCatching { event.source?.let { resolveEditableNear(it) } }.getOrNull()
            if (editable != null) {
                recentEditableNode = editable
                recentEditableAtMs = SystemClock.elapsedRealtime()
                scheduleHintLearn(editable)
            }
        }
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
        pendingHintLearnRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHintLearnRunnable = null
        recentEditableNode = null
        stateJob?.cancel()
        serviceScope.cancel()
        dismissModalOverlay(restoreInputFocus = false)
        removeOverlay()
        if (instance === this) instance = null
        _connected.value = false
        super.onDestroy()
    }

    private fun scheduleHintLearn(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < 33) return
        if (!PrefsStore.settings.value.detectHints) return
        pendingHintLearnRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            if (Build.VERSION.SDK_INT < 33) return@Runnable
            if (!PrefsStore.settings.value.detectHints) return@Runnable
            runCatching {
                if (!node.refresh()) return@runCatching
                if (node.isPassword) return@runCatching
                val txt = node.text?.toString().orEmpty()
                if (txt.isBlank() || txt.length > 80) return@runCatching
                val ic = inputMethod?.currentInputConnection ?: return@runCatching
                val surrounding = ic.getSurroundingText(1, 1, 0)
                if (surrounding != null && surrounding.text.isNullOrEmpty()) {
                    val pkg = node.packageName?.toString().orEmpty()
                    val viewId = node.viewIdResourceName.orEmpty()
                    PrefsStore.learnHint(pkg, viewId, txt)
                }
            }
        }
        pendingHintLearnRunnable = runnable
        mainHandler.postDelayed(runnable, 250L)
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
                else -> imeNowVisible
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

        // Anchor strictly ABOVE the active input row + Send button when IME is open, never covering them!
        val y = if (imeRect != null) {
            val aboveIme = if (!s.overlayCustomPos) {
                val inputRect = Rect()
                val hasInput = runCatching {
                    val n = findEditableNode() ?: return@runCatching false
                    n.getBoundsInScreen(inputRect)
                    true
                }.getOrDefault(false)
                val validInput = hasInput &&
                    inputRect.width() > 0 &&
                    inputRect.height() > 0 &&
                    inputRect.top > topSafe &&
                    inputRect.bottom <= imeRect.top + dp(24)
                if (validInput) {
                    minOf(imeRect.top, inputRect.top) - btnHeight - dp(12)
                } else {
                    imeRect.top - btnHeight - dp(64)
                }
            } else {
                imeRect.top - btnHeight - dp(8)
            }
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
        val imeOpen = findKeyboardBounds() != null
        runCatching {
            if (imeOpen && !node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!node.isAccessibilityFocused) {
                node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            }
        }
    }

    private fun stopModalPlayer() {
        runCatching {
            modalPlayer?.stop()
        }
        runCatching {
            modalPlayer?.release()
        }
        modalPlayer = null
        modalPlayingIndex = -1
    }

    private fun registerModalBackCallback(view: View, onBack: () -> Unit) {
        if (Build.VERSION.SDK_INT < 33 || modalBackCallback != null) return
        runCatching {
            val dispatcher = view.findOnBackInvokedDispatcher() ?: return@runCatching
            val cb = OnBackInvokedCallback {
                onBack()
            }
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                cb,
            )
            modalBackCallback = cb
        }
    }

    private fun unregisterModalBackCallback(view: View) {
        if (Build.VERSION.SDK_INT < 33) return
        val cb = modalBackCallback as? OnBackInvokedCallback ?: return
        runCatching {
            view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
        }
        modalBackCallback = null
    }

    fun dismissModalOverlay(restoreInputFocus: Boolean = false) {
        mainHandler.post {
            stopModalPlayer()
            val v = modalOverlayView
            if (v != null) {
                unregisterModalBackCallback(v)
                runCatching { windowManager?.removeView(v) }
                modalOverlayView = null
            }
            if (restoreInputFocus) {
                mainHandler.postDelayed({ focusInputNodeNow() }, 120L)
            }
        }
    }

    private fun removeModalOverlayImmediate() {
        stopModalPlayer()
        val v = modalOverlayView ?: return
        unregisterModalBackCallback(v)
        runCatching { windowManager?.removeView(v) }
        modalOverlayView = null
    }

    private fun makeRoundedBg(colorHex: String, radiusDp: Int = 14, strokeHex: String? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun makeModalButton(
        text: String,
        bgColorHex: String,
        desc: String? = null,
        minW: Int = dp(48),
        minH: Int = dp(48),
    ): Button = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        background = makeRoundedBg(bgColorHex, radiusDp = 12, strokeHex = "#40FFFFFF")
        minimumWidth = minW
        minimumHeight = minH
        minWidth = minW
        minHeight = minH
        setPadding(dp(10), dp(6), dp(10), dp(6))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        if (!desc.isNullOrBlank()) contentDescription = desc
    }

    private fun showModalOverlayCard(card: LinearLayout, focusTarget: View, onDismiss: (() -> Unit)? = null) {
        val wm = windowManager ?: return
        removeModalOverlayImmediate()

        val handleDismiss: () -> Unit = {
            if (onDismiss != null) onDismiss() else dismissModalOverlay(restoreInputFocus = true)
        }

        val root = object : FrameLayout(this@DictationAccessibilityService) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    handleDismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { handleDismiss() }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    registerModalBackCallback(v, handleDismiss)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    unregisterModalBackCallback(v)
                }
            })
        }
        card.isClickable = true
        val cardLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ).apply {
            leftMargin = dp(16)
            rightMargin = dp(16)
            topMargin = dp(40)
            bottomMargin = dp(40)
        }
        root.addView(card, cardLp)

        val wmLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            dimAmount = 0.45f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        runCatching {
            wm.addView(root, wmLp)
            modalOverlayView = root
            root.requestFocus()
            mainHandler.postDelayed({
                if (modalOverlayView === root && focusTarget.isAttachedToWindow) {
                    runCatching {
                        focusTarget.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
                        focusTarget.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
                    }
                }
            }, 150L)
        }
    }

    fun showQuickSettingsOverlay() {
        showFullSettingsOverlay()
    }

    private fun makeSectionHeader(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#90CAF9"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(10), 0, dp(4))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun makeSettingLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#CCCCCC"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(0, dp(6), 0, dp(2))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun makeSettingCheckBox(
        label: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): CheckBox = CheckBox(this).apply {
        text = label
        isChecked = checked
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        buttonTintList = ColorStateList.valueOf(Color.parseColor("#64B5F6"))
        minimumHeight = dp(48)
        minHeight = dp(48)
        setPadding(dp(4), dp(6), dp(4), dp(6))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnCheckedChangeListener { _, isCheckedNow ->
            onToggle(isCheckedNow)
        }
    }

    private fun makeSettingEditText(
        label: String,
        initial: String,
        onSave: (String) -> Unit,
        savers: MutableList<() -> Unit>,
    ): EditText = EditText(this).apply {
        setText(initial)
        hint = label
        setHintTextColor(Color.parseColor("#9E9E9E"))
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        background = makeRoundedBg("#2A2A2A", radiusDp = 10, strokeHex = "#55FFFFFF")
        minimumHeight = dp(48)
        minHeight = dp(48)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        contentDescription = label
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        var lastSaved = initial
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val cur = s?.toString().orEmpty()
                if (cur != lastSaved) {
                    lastSaved = cur
                    onSave(cur)
                }
            }
        }
        addTextChangedListener(watcher)
        savers.add {
            val cur = text?.toString().orEmpty()
            if (cur != lastSaved) {
                lastSaved = cur
                onSave(cur)
            }
        }
    }

    private fun <T> showChoiceOverlay(
        title: String,
        options: List<Pair<String, T>>,
        selectedValue: T,
        onPick: (T) -> Unit,
        onBack: () -> Unit,
    ) {
        mainHandler.post {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = makeRoundedBg("#1E1E1E", radiusDp = 18, strokeHex = "#66FFFFFF")
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            val titleView = TextView(this).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, 0, dp(10))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            card.addView(titleView)

            val listContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val gap = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }

            var selectedBtn: View? = null
            for ((label, value) in options) {
                val isSelected = value == selectedValue
                val btnText = if (isSelected) "$label (${getString(R.string.overlay_choice_selected)})" else label
                val btn = makeModalButton(
                    text = btnText,
                    bgColorHex = if (isSelected) "#1B6EF3" else "#2A3238",
                    desc = btnText,
                )
                btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                btn.setPadding(dp(14), dp(8), dp(14), dp(8))
                btn.setOnClickListener {
                    onPick(value)
                    TtsHelper.speak(label)
                    onBack()
                }
                listContainer.addView(btn, LinearLayout.LayoutParams(gap))
                if (isSelected) selectedBtn = btn
            }

            val maxScrollH = (resources.displayMetrics.heightPixels * 0.58f).toInt().coerceAtLeast(dp(180))
            val scroll = ScrollView(this).apply {
                addView(listContainer)
            }
            card.addView(
                scroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (options.size > 7) maxScrollH else ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) },
            )

            val closeBtn = makeModalButton(
                text = getString(R.string.overlay_close),
                bgColorHex = "#424242",
            )
            closeBtn.setOnClickListener { onBack() }
            card.addView(
                closeBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)),
            )

            showModalOverlayCard(card, selectedBtn ?: titleView, onDismiss = onBack)
            selectedBtn?.let { target ->
                scroll.post {
                    runCatching { scroll.smoothScrollTo(0, (target.top - dp(48)).coerceAtLeast(0)) }
                }
            }
        }
    }

    fun showDiagnosticsOverlay(report: String, returnToSettings: Boolean = false, returnScrollY: Int = 0) {
        mainHandler.post {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = makeRoundedBg("#1E1E1E", radiusDp = 18, strokeHex = "#66FFFFFF")
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            val titleView = TextView(this).apply {
                text = getString(R.string.overlay_live_diagnostics)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, 0, dp(10))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            card.addView(titleView)

            val effectiveReport = report.ifBlank {
                "Данных диагностики пока нет. Сделайте хотя бы одну диктовку."
            }
            val bodyView = TextView(this).apply {
                text = effectiveReport
                setTextColor(Color.parseColor("#E0E0E0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(0f, 1.15f)
                setTextIsSelectable(true)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            val maxScrollH = (resources.displayMetrics.heightPixels * 0.55f).toInt().coerceAtLeast(dp(160))
            val scroll = ScrollView(this).apply { addView(bodyView) }
            card.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxScrollH).apply {
                    bottomMargin = dp(12)
                },
            )

            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val copyBtn = makeModalButton(
                text = getString(R.string.overlay_copy),
                bgColorHex = "#1B6EF3",
            )
            copyBtn.setOnClickListener {
                DictationController.copyToClipboard(this@DictationAccessibilityService, effectiveReport)
                TtsHelper.speak(getString(R.string.overlay_copied))
            }
            btnRow.addView(
                copyBtn,
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) },
            )
            val closeBtn = makeModalButton(
                text = getString(R.string.overlay_close),
                bgColorHex = "#424242",
            )
            closeBtn.setOnClickListener {
                if (returnToSettings) showFullSettingsOverlay(initialScrollY = returnScrollY)
                else dismissModalOverlay(restoreInputFocus = true)
            }
            btnRow.addView(
                closeBtn,
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(4) },
            )
            card.addView(
                btnRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )

            showModalOverlayCard(
                card,
                titleView,
                onDismiss = if (returnToSettings) {
                    { showFullSettingsOverlay(initialScrollY = returnScrollY) }
                } else null,
            )
        }
    }

    fun showFullSettingsOverlay(initialScrollY: Int = 0) {
        mainHandler.post {
            val textSavers = mutableListOf<() -> Unit>()
            fun flushTextInputs() {
                for (save in textSavers) save()
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = makeRoundedBg("#1E1E1E", radiusDp = 18, strokeHex = "#66FFFFFF")
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }

            val titleView = TextView(this).apply {
                text = getString(R.string.overlay_settings_title)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, 0, dp(8))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            card.addView(titleView)

            val scroll = ScrollView(this)
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            scroll.addView(content)

            val maxScrollH = (resources.displayMetrics.heightPixels * 0.65f).toInt().coerceAtLeast(dp(220))
            card.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxScrollH).apply {
                    bottomMargin = dp(10)
                },
            )

            val gap = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }

            fun addRow(view: View) {
                content.addView(view, LinearLayout.LayoutParams(gap))
            }

            fun <T> addChoice(
                label: String,
                currentLabel: String,
                options: List<Pair<String, T>>,
                selectedValue: T,
                onPick: (T) -> Unit,
            ) {
                addRow(makeSettingLabel(label))
                val btnText = "$label: $currentLabel"
                val btn = makeModalButton(
                    text = currentLabel,
                    bgColorHex = "#263238",
                    desc = btnText,
                )
                btn.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                btn.setPadding(dp(12), dp(8), dp(12), dp(8))
                btn.setOnClickListener {
                    flushTextInputs()
                    val curY = scroll.scrollY
                    showChoiceOverlay(
                        title = label,
                        options = options,
                        selectedValue = selectedValue,
                        onPick = onPick,
                        onBack = { showFullSettingsOverlay(initialScrollY = curY) },
                    )
                }
                addRow(btn)
            }

            fun addEdit(label: String, value: String, onSave: (String) -> Unit) {
                addRow(makeSettingLabel(label))
                addRow(makeSettingEditText(label, value, onSave, textSavers))
            }

            fun addCheck(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
                addRow(makeSettingCheckBox(label, checked, onToggle))
            }

            val s = PrefsStore.settings.value
            val engine = Defaults.engineOf(s.transcribeModel)
            val isEleven = engine == EngineKind.ELEVENLABS_LIVE || engine == EngineKind.ELEVENLABS_BATCH
            val isLive = Defaults.isStreaming(s.transcribeModel)
            val isTranscribeLive = engine == EngineKind.GEMINI_LIVE && s.transcribeModel.lowercase().contains("transcribe")
            val supportsThinking = engine == EngineKind.GEMINI_LIVE && !isTranscribeLive && s.transcribeModel.lowercase() != "gemini-3.8-live"

            // --- Gemini API key & core toggles ---
            addEdit("API-ключ Gemini", s.apiKey) { v -> PrefsStore.update { it.copy(apiKey = v.trim()) } }
            val rotateBtn = makeModalButton(
                text = "Сменить ключ Gemini (${s.apiKeysList.size})",
                bgColorHex = "#37474F",
            )
            rotateBtn.setOnClickListener {
                flushTextInputs()
                val r = PrefsStore.rotateGeminiKey()
                val msg = if (r == null) "Список ключей пуст" else "Применён ключ ${r.first}"
                TtsHelper.speak(msg)
                showFullSettingsOverlay(initialScrollY = scroll.scrollY)
            }
            addRow(rotateBtn)

            addCheck("Использовать обработку ИИ", s.useAi) { v -> PrefsStore.update { it.copy(useAi = v) } }
            addCheck("Режим транскрипции (запись голоса)", s.recordTranscribe) { v -> PrefsStore.update { it.copy(recordTranscribe = v) } }
            addCheck("Дополнительная обработка после транскрипции", s.dopApi) { v -> PrefsStore.update { it.copy(dopApi = v) } }
            addCheck("Автоостановка при тишине", s.autoStopOnSilence) { v -> PrefsStore.update { it.copy(autoStopOnSilence = v) } }
            addCheck("Автовыбор текстовой модели при ошибке", s.autoModelSwitch) { v -> PrefsStore.update { it.copy(autoModelSwitch = v) } }

            addChoice(
                label = "Период тишины",
                currentLabel = "${s.silenceMs / 1000.0} сек",
                options = Defaults.SILENCE_MS_OPTIONS.map { "${it / 1000.0} сек" to it },
                selectedValue = s.silenceMs,
            ) { v -> PrefsStore.update { it.copy(silenceMs = v) } }

            addChoice(
                label = "Порог уровня шума",
                currentLabel = "${s.silenceThreshold}",
                options = Defaults.NOISE_THRESHOLD_OPTIONS.map { "$it" to it },
                selectedValue = s.silenceThreshold,
            ) { v -> PrefsStore.update { it.copy(silenceThreshold = v) } }

            addChoice(
                label = "Модель для обработки текста",
                currentLabel = s.geminiModel,
                options = s.textModels.ifEmpty { Defaults.TEXT_MODELS }.map { it to it },
                selectedValue = s.geminiModel,
            ) { v -> PrefsStore.update { it.copy(geminiModel = v) } }

            addChoice(
                label = "Модель для транскрипции",
                currentLabel = s.transcribeModel,
                options = s.transcribeModels.ifEmpty { Defaults.TRANSCRIBE_MODELS }.map { it to it },
                selectedValue = s.transcribeModel,
            ) { v -> PrefsStore.update { it.copy(transcribeModel = v) } }

            // --- Contextual model blocks ---
            if (supportsThinking) {
                addRow(makeSectionHeader("Мышление Live"))
                val curLvl = LiveThinkingLevel.entries.find { it.value == s.liveThinkingLevel }?.label ?: s.liveThinkingLevel
                addChoice(
                    label = "Уровень мышления Live",
                    currentLabel = curLvl,
                    options = LiveThinkingLevel.entries.map { it.label to it.value },
                    selectedValue = s.liveThinkingLevel,
                ) { v -> PrefsStore.update { it.copy(liveThinkingLevel = v) } }
            }

            if (isTranscribeLive) {
                addRow(makeSectionHeader("Gemini Transcribe Live"))
                addCheck("Умная транскрипция SMART", s.transcribeSmartMode) { v -> PrefsStore.update { it.copy(transcribeSmartMode = v) } }
                addEdit("Словарь терминов (через запятую)", s.transcribeCustomVocab) { v ->
                    PrefsStore.update { it.copy(transcribeCustomVocab = v) }
                }
            }

            if (isEleven) {
                addRow(makeSectionHeader("ElevenLabs"))
                addEdit("API-ключ ElevenLabs", s.elevenLabsKey) { v -> PrefsStore.update { it.copy(elevenLabsKey = v.trim()) } }
                addCheck("Умная чистка transcript_edit", s.elevenSmartEdit) { v -> PrefsStore.update { it.copy(elevenSmartEdit = v) } }
                val balBtn = makeModalButton(
                    text = "Проверить баланс ElevenLabs",
                    bgColorHex = "#37474F",
                )
                balBtn.setOnClickListener {
                    flushTextInputs()
                    DictationController.checkElevenLabsBalance()
                }
                addRow(balBtn)
            }

            if (isLive) {
                addRow(makeSectionHeader("Стриминг Live"))
                val curLang = LiveLangMode.entries.find { it.value == s.liveLangMode }?.label ?: s.liveLangMode
                addChoice(
                    label = "Язык распознавания Live",
                    currentLabel = curLang,
                    options = LiveLangMode.entries.map { it.label to it.value },
                    selectedValue = s.liveLangMode,
                ) { v -> PrefsStore.update { it.copy(liveLangMode = v) } }
                addCheck("Микрофон VOICE_RECOGNITION", s.voiceRecSource) { v -> PrefsStore.update { it.copy(voiceRecSource = v) } }
                addCheck("Эхоподавление (AcousticEchoCanceler)", s.liveAecEnabled) { v -> PrefsStore.update { it.copy(liveAecEnabled = v) } }
                addCheck("Потоковый черновик в редакторе", s.liveRealtimeInsert) { v -> PrefsStore.update { it.copy(liveRealtimeInsert = v) } }
                val curGain = MicGainMode.entries.find { it.value == s.liveMicGainMode }?.label ?: s.liveMicGainMode
                addChoice(
                    label = "Усиление микрофона",
                    currentLabel = curGain,
                    options = MicGainMode.entries.map { it.label to it.value },
                    selectedValue = s.liveMicGainMode,
                ) { v -> PrefsStore.update { it.copy(liveMicGainMode = v) } }
                val diagBtn = makeModalButton(
                    text = getString(R.string.overlay_live_diagnostics),
                    bgColorHex = "#00695C",
                )
                diagBtn.setOnClickListener {
                    flushTextInputs()
                    showDiagnosticsOverlay(
                        PrefsStore.diagReport.value,
                        returnToSettings = true,
                        returnScrollY = scroll.scrollY,
                    )
                }
                addRow(diagBtn)
            }

            // --- Translation & emojis ---
            addRow(makeSectionHeader("Перевод и смайлики"))
            addChoice(
                label = "Язык перевода",
                currentLabel = s.selectedLanguage,
                options = s.languagesOrder.ifEmpty { Defaults.LANGUAGES }.map { it to it },
                selectedValue = s.selectedLanguage,
            ) { v -> PrefsStore.promoteLanguage(v) }
            addCheck("Включить перевод", s.enableTranslation) { v -> PrefsStore.update { it.copy(enableTranslation = v) } }
            addCheck(getString(R.string.pref_live_fast_translate), s.liveFastTranslate) { v ->
                PrefsStore.update { it.copy(liveFastTranslate = v) }
            }
            addCheck("Добавлять смайлики", s.addEmojis) { v -> PrefsStore.update { it.copy(addEmojis = v) } }
            addChoice(
                label = "Тип смайликов",
                currentLabel = s.emojiMode,
                options = Defaults.EMOJI_MODES.map { it to it },
                selectedValue = s.emojiMode,
            ) { v -> PrefsStore.update { it.copy(emojiMode = v) } }

            // --- Field & behavior ---
            addRow(makeSectionHeader("Текстовое поле и поведение"))
            addCheck("Определять подсказку в поле", s.detectHints) { v -> PrefsStore.update { it.copy(detectHints = v) } }
            addCheck("Перемещать курсор в конец", s.forceCursorEnd) { v -> PrefsStore.update { it.copy(forceCursorEnd = v) } }
            addEdit("Символы в конце (без ИИ)", s.endSymbols) { v -> PrefsStore.update { it.copy(endSymbols = v) } }
            addEdit("Символы в конце (с ИИ)", s.aiEndSymbols) { v -> PrefsStore.update { it.copy(aiEndSymbols = v) } }
            addCheck("Режим чата (ответ от нейросети)", s.chatMode) { v -> PrefsStore.update { it.copy(chatMode = v) } }
            addCheck("Подробные ответы от нейросети", s.detailedAnswers) { v -> PrefsStore.update { it.copy(detailedAnswers = v) } }
            addCheck("Только строчные буквы (без ИИ)", s.lowerCaseSend) { v -> PrefsStore.update { it.copy(lowerCaseSend = v) } }
            addCheck("Режим фокуса", s.focusMode) { v -> PrefsStore.update { it.copy(focusMode = v) } }
            addCheck("Звуковые щелчки", s.soundEnabled) { v -> PrefsStore.update { it.copy(soundEnabled = v) } }
            addCheck("Вибрация", s.vibrationEnabled) { v -> PrefsStore.update { it.copy(vibrationEnabled = v) } }
            addChoice(
                label = "Громкость щелчков",
                currentLabel = if (s.soundVolume == 0) "без звука" else "${s.soundVolume}%",
                options = Defaults.VOLUME_OPTIONS.map { (if (it == 0) "без звука" else "$it%") to it },
                selectedValue = s.soundVolume,
            ) { v -> PrefsStore.update { it.copy(soundVolume = v) } }
            addCheck("Автоматическая отправка сообщений", s.autoSend) { v -> PrefsStore.update { it.copy(autoSend = v) } }
            addCheck("Показывать ошибки сервера", s.showServerErrors) { v -> PrefsStore.update { it.copy(showServerErrors = v) } }
            addChoice(
                label = "Таймаут запроса",
                currentLabel = "${s.timeoutMs / 1000} с",
                options = Defaults.TIMEOUT_OPTIONS.map { "${it / 1000} с" to it },
                selectedValue = s.timeoutMs,
            ) { v -> PrefsStore.update { it.copy(timeoutMs = v) } }

            // --- Accessibility UI ---
            addRow(makeSectionHeader("Интерфейс доступности"))
            addChoice(
                label = "Плавающая кнопка «Диктовка»",
                currentLabel = OverlayMode.entries.find { it.value == s.overlayMode }?.label ?: s.overlayMode,
                options = OverlayMode.entries.map { it.label to it.value },
                selectedValue = s.overlayMode,
            ) { v -> PrefsStore.update { it.copy(overlayMode = v) } }
            addChoice(
                label = "Место кнопки над клавиатурой",
                currentLabel = OverlayPosition.entries.find { it.value == s.overlayPosition }?.label ?: s.overlayPosition,
                options = OverlayPosition.entries.map { it.label to it.value },
                selectedValue = s.overlayPosition,
            ) { v -> PrefsStore.update { it.copy(overlayPosition = v, overlayCustomPos = false) } }
            addCheck(getString(R.string.pref_overlay_auto_focus), s.overlayAutoFocusOnKeyboard) { v ->
                PrefsStore.update { it.copy(overlayAutoFocusOnKeyboard = v) }
            }
            val postFocusOptions = listOf(
                getString(R.string.pref_post_focus_input) to PostDictationFocus.INPUT.value,
                getString(R.string.pref_post_focus_button) to PostDictationFocus.BUTTON.value,
            )
            addChoice(
                label = getString(R.string.pref_post_dictation_focus),
                currentLabel = postFocusOptions.find { it.second == s.postDictationFocus }?.first ?: postFocusOptions.first().first,
                options = postFocusOptions,
                selectedValue = s.postDictationFocus,
            ) { v -> PrefsStore.update { it.copy(postDictationFocus = v) } }
            addCheck("Запуск диктовки кнопкой «Громкость−»", s.volumeKeyShortcut) { v ->
                PrefsStore.update { it.copy(volumeKeyShortcut = v) }
            }

            // --- Bottom action buttons ---
            val bottomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val openAppBtn = makeModalButton(
                text = getString(R.string.overlay_open_app),
                bgColorHex = "#1B6EF3",
            )
            openAppBtn.setOnClickListener {
                flushTextInputs()
                dismissModalOverlay(restoreInputFocus = false)
                runCatching {
                    startActivity(Intent(this@DictationAccessibilityService, MainActivity::class.java).apply {
                        putExtra("open_settings", true)
                        putExtra("tab", 1)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    })
                }
            }
            bottomRow.addView(
                openAppBtn,
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) },
            )
            val closeBtn = makeModalButton(
                text = getString(R.string.overlay_close),
                bgColorHex = "#424242",
            )
            closeBtn.setOnClickListener {
                flushTextInputs()
                dismissModalOverlay(restoreInputFocus = true)
            }
            bottomRow.addView(
                closeBtn,
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(4) },
            )
            card.addView(
                bottomRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )

            showModalOverlayCard(card, titleView)
            if (initialScrollY > 0) {
                scroll.post { scroll.scrollTo(0, initialScrollY) }
            }
        }
    }

    fun showHistoryOverlay(items: List<HistoryItem>) {
        mainHandler.post {
            val recent = items.take(3)
            if (recent.isEmpty()) {
                TtsHelper.speak(getString(R.string.history_empty))
                return@post
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = makeRoundedBg("#1E1E1E", radiusDp = 18, strokeHex = "#66FFFFFF")
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            val titleView = TextView(this).apply {
                text = getString(R.string.overlay_history_title)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, 0, dp(10))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            card.addView(titleView)

            val playButtons = mutableListOf<Button>()
            fun resetPlayButtons() {
                playButtons.forEachIndexed { i, b ->
                    b.text = "▶"
                    b.contentDescription = getString(R.string.overlay_history_play_desc, i + 1)
                }
            }

            recent.forEachIndexed { idx, item ->
                val num = idx + 1
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                }
                val itemView = TextView(this).apply {
                    text = "$num. ${item.time} (${item.durationSec} с)\n${item.preview}"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    background = makeRoundedBg("#2D2D2D", radiusDp = 12, strokeHex = "#33FFFFFF")
                    minimumHeight = dp(48)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    isClickable = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    contentDescription = getString(
                        R.string.overlay_history_replay_desc,
                        num,
                        item.time,
                        item.durationSec,
                        item.preview,
                    )
                    setOnClickListener {
                        dismissModalOverlay(restoreInputFocus = false)
                        DictationController.replayHistoryItem(this@DictationAccessibilityService, item)
                    }
                }
                row.addView(
                    itemView,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )

                val playBtn = makeModalButton(
                    text = "▶",
                    bgColorHex = "#37474F",
                    desc = getString(R.string.overlay_history_play_desc, num),
                    minW = dp(48),
                    minH = dp(48),
                )
                playButtons.add(playBtn)
                playBtn.setOnClickListener {
                    if (modalPlayingIndex == idx && modalPlayer != null) {
                        stopModalPlayer()
                        resetPlayButtons()
                        return@setOnClickListener
                    }
                    stopModalPlayer()
                    resetPlayButtons()
                    val file = File(item.filePath)
                    if (!file.exists()) {
                        TtsHelper.speak("Файл записи не найден")
                        return@setOnClickListener
                    }
                    runCatching {
                        val mp = MediaPlayer().apply {
                            setDataSource(file.absolutePath)
                            setOnCompletionListener {
                                stopModalPlayer()
                                resetPlayButtons()
                            }
                            setOnErrorListener { _, _, _ ->
                                stopModalPlayer()
                                resetPlayButtons()
                                TtsHelper.speak("Не удалось воспроизвести")
                                true
                            }
                            prepare()
                            start()
                        }
                        modalPlayer = mp
                        modalPlayingIndex = idx
                        playBtn.text = "■"
                        playBtn.contentDescription = getString(R.string.overlay_history_stop_desc, num)
                    }.onFailure {
                        stopModalPlayer()
                        resetPlayButtons()
                        TtsHelper.speak("Не удалось воспроизвести")
                    }
                }
                row.addView(
                    playBtn,
                    LinearLayout.LayoutParams(dp(48), dp(48)).apply { leftMargin = dp(6) },
                )

                val shareBtn = makeModalButton(
                    text = "↗",
                    bgColorHex = "#455A64",
                    desc = getString(R.string.overlay_history_share_desc, num),
                    minW = dp(48),
                    minH = dp(48),
                )
                shareBtn.setOnClickListener {
                    dismissModalOverlay(restoreInputFocus = false)
                    AudioUtils.shareAudioFile(this@DictationAccessibilityService, File(item.filePath))
                }
                row.addView(
                    shareBtn,
                    LinearLayout.LayoutParams(dp(48), dp(48)).apply { leftMargin = dp(6) },
                )

                card.addView(
                    row,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) },
                )
            }

            val closeBtn = makeModalButton(
                text = getString(R.string.overlay_close),
                bgColorHex = "#424242",
            )
            closeBtn.setOnClickListener { dismissModalOverlay(restoreInputFocus = true) }
            card.addView(
                closeBtn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(48),
                ).apply { topMargin = dp(4) },
            )

            showModalOverlayCard(card, titleView)
        }
    }

    fun showRetryOverlay(
        title: String,
        body: String,
        wavFile: File,
        failedModel: String,
        altModel: String? = null,
    ) {
        mainHandler.post {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = makeRoundedBg("#1E1E1E", radiusDp = 18, strokeHex = "#66FFFFFF")
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            val titleView = TextView(this).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, 0, dp(8))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            card.addView(titleView)

            val scrollHeight = (resources.displayMetrics.heightPixels * 0.28f).toInt().coerceAtLeast(dp(96))
            val bodyView = TextView(this).apply {
                text = body
                setTextColor(Color.parseColor("#E0E0E0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            val scroll = ScrollView(this).apply {
                addView(bodyView)
            }
            val scrollLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (body.length > 220) scrollHeight else ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            card.addView(scroll, scrollLp)

            // Horizontal row: STRICT ORDER — LEFT: Close, RIGHT: Retry
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val closeBtn = makeModalButton(
                text = getString(R.string.overlay_close),
                bgColorHex = "#424242",
            )
            closeBtn.setOnClickListener { dismissModalOverlay(restoreInputFocus = true) }
            btnRow.addView(
                closeBtn,
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) },
            )
            val retryBtn = makeModalButton(
                text = getString(R.string.overlay_retry),
                bgColorHex = "#1B6EF3",
            )
            retryBtn.setOnClickListener {
                dismissModalOverlay(restoreInputFocus = false)
                DictationController.retryWavWithModel(
                    this@DictationAccessibilityService,
                    wavFile,
                    failedModel,
                    isFallback = false,
                )
            }
            btnRow.addView(
                retryBtn,
                LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(4) },
            )
            card.addView(
                btnRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )

            if (!altModel.isNullOrBlank()) {
                val altBtn = makeModalButton(
                    text = getString(R.string.overlay_send_via_model, altModel),
                    bgColorHex = "#00695C",
                )
                altBtn.setOnClickListener {
                    dismissModalOverlay(restoreInputFocus = false)
                    DictationController.retryWavWithModel(
                        this@DictationAccessibilityService,
                        wavFile,
                        altModel,
                        isFallback = true,
                    )
                }
                card.addView(
                    altBtn,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(48),
                    ).apply { topMargin = dp(8) },
                )
            }

            val shareBtn = makeModalButton(
                text = getString(R.string.overlay_share_audio),
                bgColorHex = "#455A64",
            )
            shareBtn.setOnClickListener {
                dismissModalOverlay(restoreInputFocus = false)
                AudioUtils.shareAudioFile(this@DictationAccessibilityService, wavFile)
            }
            card.addView(
                shareBtn,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(48),
                ).apply { topMargin = dp(8) },
            )

            showModalOverlayCard(card, titleView)
        }
    }

    fun showBalanceOverlay(report: String) {
        mainHandler.post {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = makeRoundedBg("#1E1E1E", radiusDp = 18, strokeHex = "#66FFFFFF")
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            val titleView = TextView(this).apply {
                text = getString(R.string.overlay_balance_title)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(0, 0, 0, dp(10))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            card.addView(titleView)

            val bodyView = TextView(this).apply {
                text = report
                setTextColor(Color.parseColor("#EEEEEE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setLineSpacing(0f, 1.2f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            val scroll = ScrollView(this).apply { addView(bodyView) }
            card.addView(
                scroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12) },
            )

            val closeBtn = makeModalButton(
                text = getString(R.string.overlay_close),
                bgColorHex = "#424242",
            )
            closeBtn.setOnClickListener { dismissModalOverlay(restoreInputFocus = true) }
            card.addView(
                closeBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)),
            )

            showModalOverlayCard(card, titleView)
        }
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

    private fun isAppWindow(w: AccessibilityWindowInfo): Boolean =
        w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
            w.type != AccessibilityWindowInfo.TYPE_SYSTEM

    private fun resolveEditableNear(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        // BFS for nearest editable descendant (common in Compose/Gemini wrappers).
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { queue.addLast(it) }
        }
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val cur = queue.removeFirst()
            visited++
            if (cur.isEditable) return cur
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.addLast(it) }
            }
        }
        val parent = runCatching { node.parent }.getOrNull()
        if (parent != null && parent.isEditable) return parent
        return null
    }

    fun findEditableNode(): AccessibilityNodeInfo? {
        val appRoots = buildList {
            runCatching { windows }.getOrNull().orEmpty()
                .filter { isAppWindow(it) }
                .forEach { w ->
                    runCatching { w.root }.getOrNull()?.let { add(it) }
                }
        }
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()

        // 1) Input focus (keyboard/cursor focus)
        val inputFocused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (inputFocused != null && inputFocused.isEditable) return inputFocused
        for (root in appRoots) {
            val f = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (f != null && f.isEditable) return f
        }

        // 2) Accessibility focus (screen reader green cursor without keyboard open)
        val a11yFocused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) }.getOrNull()
        if (a11yFocused != null) {
            resolveEditableNear(a11yFocused)?.let { return it }
        }
        for (root in appRoots) {
            val f = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) }.getOrNull()
            if (f != null) {
                resolveEditableNear(f)?.let { return it }
            }
        }

        // 2.5) Recently focused editable node handoff window
        val recent = recentEditableNode
        if (recent != null && SystemClock.elapsedRealtime() - recentEditableAtMs <= FOCUS_HANDOFF_MS) {
            val alive = runCatching { recent.refresh() && recent.isVisibleToUser }.getOrDefault(false)
            if (alive) return recent
        }

        // 3) Traverse active root, then remaining app windows (excluding IME / system UI)
        val searchRoots = buildList {
            if (activeRoot != null) add(activeRoot)
            appRoots.forEach { if (it != activeRoot) add(it) }
        }
        for (root in searchRoots) {
            findEditableByPredicate(root) { it.isEditable && it.isFocused }?.let { return it }
        }
        for (root in searchRoots) {
            findEditableByPredicate(root) { it.isEditable && it.isAccessibilityFocused }?.let { return it }
        }
        for (root in searchRoots) {
            findEditableByPredicate(root) { it.isEditable && it.isVisibleToUser }?.let { return it }
        }
        return null
    }

    private fun findEditableByPredicate(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val ch = node.getChild(i) ?: continue
            findEditableByPredicate(ch, predicate)?.let { return it }
        }
        return null
    }

    private fun isShowingHint(node: AccessibilityNodeInfo): Boolean {
        val s = PrefsStore.settings.value
        if (!s.detectHints) return false
        if (runCatching { node.isShowingHintText }.getOrDefault(false)) return true
        val txt = node.text?.toString().orEmpty()
        if (txt.isEmpty()) return false
        val hintAttr = runCatching { node.hintText?.toString().orEmpty() }.getOrDefault("")
        if (hintAttr.isNotEmpty()) {
            val normHint = Defaults.normalizeHint(hintAttr)
            if (normHint.isNotEmpty() && Defaults.normalizeHint(txt) == normHint) return true
        }
        if (Defaults.isHintText(txt, s.hints)) return true
        val pkg = runCatching { node.packageName?.toString().orEmpty() }.getOrDefault("")
        val viewId = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault("")
        return PrefsStore.isLearnedHint(pkg, viewId, txt)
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
        draftWritten = false
    }

    fun updateDraft(preview: String): Boolean {
        if (!draftActive) return false
        val node = lastDraftNode?.takeIf { runCatching { it.refresh() }.getOrDefault(false) } ?: findEditableNode() ?: return false
        lastDraftNode = node
        val full = compose(draftBaseText, preview)
        val ok = setNodeText(node, full, keepFocus = false, allowFallback = false)
        if (ok) draftWritten = true
        return ok
    }

    fun revertDraft() {
        if (draftActive && draftWritten) {
            val node = lastDraftNode?.takeIf { runCatching { it.refresh() }.getOrDefault(false) } ?: findEditableNode()
            if (node != null) {
                setNodeText(node, draftBaseText, keepFocus = false, allowFallback = false)
            }
        }
        resetDraft()
    }

    private fun tryCommitViaInputConnection(node: AccessibilityNodeInfo, finalText: String): Boolean {
        if (Build.VERSION.SDK_INT < 33 || !node.isEditable) return false
        return runCatching {
            val ic = inputMethod?.currentInputConnection ?: return@runCatching false
            val surrounding = ic.getSurroundingText(32, 0, 0)
            val before = if (surrounding != null) {
                val raw = surrounding.text?.toString().orEmpty()
                if (surrounding.selectionStart in 0..raw.length) {
                    raw.substring(0, surrounding.selectionStart)
                } else {
                    raw
                }
            } else {
                ""
            }
            val toInsert = if (Defaults.needsLeadingSpace(before, finalText)) " $finalText" else finalText
            ic.commitText(toInsert, 1, null)
            true
        }.getOrDefault(false)
    }

    fun commitFinal(finalText: String, replaceAll: Boolean = false): Boolean {
        val node = lastDraftNode?.takeIf { runCatching { it.refresh() }.getOrDefault(false) } ?: findEditableNode()
        if (node == null) {
            resetDraft()
            return false
        }
        val wasDraftActive = draftActive
        if (!wasDraftActive && !replaceAll && Build.VERSION.SDK_INT >= 33) {
            if (tryCommitViaInputConnection(node, finalText)) {
                resetDraft()
                return true
            }
        }
        val targetText = when {
            replaceAll -> finalText
            wasDraftActive -> compose(draftBaseText, finalText)
            isShowingHint(node) -> finalText
            else -> compose(node.text?.toString().orEmpty(), finalText)
        }
        resetDraft()
        val imeOpen = findKeyboardBounds() != null
        val hadInputFocus = node.isFocused
        val ok = setNodeText(node, targetText, keepFocus = (imeOpen || hadInputFocus))
        if (ok && PrefsStore.settings.value.forceCursorEnd) {
            moveCursorToEnd(node, targetText.length)
        }
        return ok
    }

    fun resetDraft() {
        draftActive = false
        draftWritten = false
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

    private fun setNodeText(
        node: AccessibilityNodeInfo,
        text: String,
        keepFocus: Boolean,
        allowFallback: Boolean = true,
    ): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        if (!ok && allowFallback) {
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            runCatching { node.refresh() }
            ok = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
            if (!ok) {
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                runCatching { Thread.sleep(60L) }
                runCatching { node.refresh() }
                ok = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
            }
            if (!ok && text.isNotEmpty()) {
                ok = runCatching {
                    val cm = getSystemService(ClipboardManager::class.java) ?: return@runCatching false
                    cm.setPrimaryClip(ClipData.newPlainText("DictationTJ", text))
                    node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }.getOrDefault(false)
            }
        }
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
        private const val FOCUS_HANDOFF_MS = 900L

        @Volatile
        var instance: DictationAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}
