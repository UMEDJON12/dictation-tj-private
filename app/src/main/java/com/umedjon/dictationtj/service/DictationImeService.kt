package com.umedjon.dictationtj.service

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.umedjon.dictationtj.MainActivity
import com.umedjon.dictationtj.R
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.util.TtsHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Native Voice Input Method ("Голосовой ввод Диктовка TJ").
 * Lets TalkBack and Jieshuo users tap the standard keyboard/mic switcher icon
 * in Gboard / Samsung Keyboard / SwiftKey to dictate directly into any field
 * using InputConnection (no AccessibilityService required).
 */
class DictationImeService : InputMethodService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var uiJob: Job? = null
    private var statusView: TextView? = null
    private var recordBtn: Button? = null
    private var hasComposing = false

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        uiJob?.cancel()
        scope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val pad = dp(12)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141923"))
            setPadding(pad, dp(10), pad, dp(14))
        }

        val status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            text = getString(R.string.ime_ready)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        statusView = status
        root.addView(status)

        val mainBtn = makeButton(
            label = getString(R.string.ime_start),
            bgColor = Color.parseColor("#1B6EF3"),
            heightDp = 64,
        ).apply {
            contentDescription = getString(R.string.ime_start)
            setOnClickListener { onMicButtonClicked() }
        }
        recordBtn = mainBtn
        root.addView(mainBtn)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }

        val kbBtn = makeSmallButton(getString(R.string.ime_keyboard), getString(R.string.ime_keyboard_desc)) {
            switchBackToKeyboard()
        }
        val delBtn = makeSmallButton(getString(R.string.ime_delete), getString(R.string.ime_delete_desc)) {
            deleteLastWord()
        }
        val sendBtn = makeSmallButton(getString(R.string.ime_send), getString(R.string.ime_send_desc)) {
            sendAction()
        }
        val cfgBtn = makeSmallButton(getString(R.string.ime_settings), getString(R.string.ime_settings_desc)) {
            openSettings()
        }

        listOf(kbBtn, delBtn, sendBtn, cfgBtn).forEachIndexed { idx, btn ->
            val lp = LinearLayout.LayoutParams(0, dp(52), 1f)
            if (idx > 0) lp.marginStart = dp(6)
            row.addView(btn, lp)
        }
        root.addView(row)

        observeState()
        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        instance = this
        hasComposing = false
        updateUi(DictationController.state.value, DictationController.statusMessage.value)

        if (!restarting && PrefsStore.settings.value.imeAutoStart &&
            DictationController.state.value == DictationUiState.IDLE
        ) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                val preflight = DictationController.launchPreflightError()
                if (preflight == null) {
                    DictationController.toggleDictation(this, source = "ime")
                } else {
                    statusView?.text = preflight.first
                    TtsHelper.speak(preflight.first)
                }
            } else {
                val msg = "Дайте разрешение на микрофон в приложении Диктовка TJ"
                statusView?.text = msg
                TtsHelper.speak(msg)
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        if (hasComposing) {
            runCatching { currentInputConnection?.finishComposingText() }
            hasComposing = false
        }
    }

    private fun observeState() {
        uiJob?.cancel()
        uiJob = scope.launch {
            launch {
                DictationController.state.collect { st ->
                    updateUi(st, DictationController.statusMessage.value)
                }
            }
            launch {
                DictationController.statusMessage.collect { msg ->
                    updateUi(DictationController.state.value, msg)
                }
            }
        }
    }

    private fun updateUi(st: DictationUiState, status: String) {
        statusView?.text = status.ifBlank { getString(R.string.ime_ready) }
        val btn = recordBtn ?: return
        when (st) {
            DictationUiState.RECORDING -> {
                btn.text = getString(R.string.ime_stop)
                btn.contentDescription = getString(R.string.ime_stop)
                btn.background = rounded(Color.parseColor("#D93025"), 14)
            }
            DictationUiState.PROCESSING -> {
                btn.text = getString(R.string.ime_processing)
                btn.contentDescription = getString(R.string.ime_processing)
                btn.background = rounded(Color.parseColor("#B06000"), 14)
            }
            DictationUiState.IDLE -> {
                btn.text = getString(R.string.ime_start)
                btn.contentDescription = getString(R.string.ime_start)
                btn.background = rounded(Color.parseColor("#1B6EF3"), 14)
            }
        }
    }

    private fun onMicButtonClicked() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            TtsHelper.speak("Нужно разрешение на микрофон. Открываю Диктовка TJ.")
            openSettings()
            return
        }
        val preflight = DictationController.launchPreflightError()
        if (preflight != null && DictationController.state.value == DictationUiState.IDLE) {
            TtsHelper.speak(preflight.first)
            TtsHelper.toast(preflight.first)
            openSettings(tab = preflight.second)
            return
        }
        DictationController.toggleDictation(this, source = "ime")
    }

    fun hasActiveInput(): Boolean = currentInputConnection != null && isInputViewShown

    fun updateDraft(preview: String): Boolean {
        val ic: InputConnection = currentInputConnection ?: return false
        return runCatching {
            val ok = ic.setComposingText(preview, 1)
            if (ok) hasComposing = true
            ok
        }.getOrDefault(false)
    }

    fun commitFinal(text: String, replaceAll: Boolean = false): Boolean {
        val ic: InputConnection = currentInputConnection ?: return false
        return runCatching {
            if (replaceAll) {
                ic.beginBatchEdit()
                val before = ic.getTextBeforeCursor(2000, 0)?.length ?: 0
                val after = ic.getTextAfterCursor(2000, 0)?.length ?: 0
                ic.deleteSurroundingText(before, after)
                ic.commitText(text, 1)
                ic.endBatchEdit()
            } else {
                val needSpace = if (hasComposing) {
                    false
                } else {
                    val prev = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
                    prev.isNotEmpty() && !prev.last().isWhitespace()
                }
                val out = if (needSpace) " $text" else text
                ic.commitText(out, 1)
            }
            hasComposing = false
            if (PrefsStore.settings.value.imeAutoReturn) {
                switchBackToKeyboard()
            }
            true
        }.getOrDefault(false)
    }

    fun resetDraft() {
        if (!hasComposing) return
        runCatching {
            currentInputConnection?.setComposingText("", 1)
            currentInputConnection?.finishComposingText()
        }
        hasComposing = false
    }

    private fun deleteLastWord() {
        val ic = currentInputConnection ?: return
        runCatching {
            val before = ic.getTextBeforeCursor(80, 0)?.toString().orEmpty()
            if (before.isEmpty()) {
                ic.deleteSurroundingText(1, 0)
                return
            }
            val trimmedEnd = before.trimEnd()
            val spaceIdx = trimmedEnd.lastIndexOfAny(charArrayOf(' ', '\n', '\t'))
            val deleteCount = if (spaceIdx >= 0) before.length - (spaceIdx + 1) else before.length
            ic.deleteSurroundingText(deleteCount.coerceAtLeast(1), 0)
        }
    }

    private fun sendAction() {
        val ic = currentInputConnection ?: return
        val action = currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val ok = if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)) &&
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
        if (!ok) {
            ic.commitText("\n", 1)
        }
    }

    fun switchBackToKeyboard() {
        val switched = if (Build.VERSION.SDK_INT >= 28) {
            runCatching { switchToPreviousInputMethod() }.getOrDefault(false)
        } else {
            false
        }
        if (!switched) {
            runCatching { getSystemService(InputMethodManager::class.java)?.showInputMethodPicker() }
        }
    }

    private fun openSettings(tab: Int = 0) {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).apply {
                putExtra("open_settings", true)
                putExtra("tab", tab)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }
    }

    private fun makeButton(label: String, bgColor: Int, heightDp: Int): Button = Button(this).apply {
        text = label
        setTextColor(Color.WHITE)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        background = rounded(bgColor, 14)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun makeSmallButton(label: String, desc: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        contentDescription = desc
        setTextColor(Color.WHITE)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        background = rounded(Color.parseColor("#2A3342"), 12)
        setPadding(dp(4), dp(2), dp(4), dp(2))
        setOnClickListener { onClick() }
    }

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics,
    ).toInt()

    companion object {
        @Volatile
        var instance: DictationImeService? = null
            private set
    }
}
