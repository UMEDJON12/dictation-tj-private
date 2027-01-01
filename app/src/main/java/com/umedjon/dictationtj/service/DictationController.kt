package com.umedjon.dictationtj.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.MimeTypeMap
import org.json.JSONObject
import com.umedjon.dictationtj.MainActivity
import com.umedjon.dictationtj.R
import com.umedjon.dictationtj.audio.MicStats
import com.umedjon.dictationtj.audio.RecorderEngine
import com.umedjon.dictationtj.commands.VoiceCommandProcessor
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.EngineKind
import com.umedjon.dictationtj.data.HistoryItem
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.network.ElevenLabsClient
import com.umedjon.dictationtj.network.ElevenLabsLiveClient
import com.umedjon.dictationtj.network.GeminiClient
import com.umedjon.dictationtj.network.GeminiLiveClient
import com.umedjon.dictationtj.tinyasr.TinyAsrEngine
import com.umedjon.dictationtj.tinyasr.TinyAsrModels
import com.umedjon.dictationtj.tinyasr.TinyAsrResult
import com.umedjon.dictationtj.util.AudioUtils
import com.umedjon.dictationtj.util.TtsHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class DictationUiState { IDLE, RECORDING, PROCESSING }

object DictationController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tinyExecutor = Executors.newSingleThreadExecutor()
    private val recorder = RecorderEngine()

    private val _state = MutableStateFlow(DictationUiState.IDLE)
    val state: StateFlow<DictationUiState> = _state.asStateFlow()

    private val _statusMessage = MutableStateFlow("Готово")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _lastTranscript = MutableStateFlow("")
    val lastTranscript: StateFlow<String> = _lastTranscript.asStateFlow()

    private val _balanceReport = MutableStateFlow("")
    val balanceReport: StateFlow<String> = _balanceReport.asStateFlow()

    private val _commandsDialogText = MutableStateFlow("")
    val commandsDialogText: StateFlow<String> = _commandsDialogText.asStateFlow()

    private var activeGeminiLive: GeminiLiveClient? = null
    private var activeElevenLive: ElevenLabsLiveClient? = null
    private var activeSpeechRecognizer: SpeechRecognizer? = null
    private var lastEndTimeMs = 0L
    private var lastWavFile: File? = null
    private var lastDurationMs = 0L
    private var lastDraftWritten = ""
    @Volatile
    private var tinyStartFailed = false
    @Volatile
    private var liveAutoRetryCount = 0
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun isTransientServerError(err: String): Boolean {
        val low = err.lowercase()
        return low.contains("1011") ||
            low.contains("high demand") ||
            low.contains("overloaded") ||
            low.contains("unavailable") ||
            low.contains("internal error")
    }

    fun pickFallbackLiveModel(failedModel: String): String? = when (failedModel.trim().lowercase()) {
        "gemini-transcribe-live-1" -> "gemini-3.5-transcribe-live"
        "gemini-3.5-transcribe-live" -> "gemini-4-live"
        else -> null
    }

    fun formatLiveError(err: String): String {
        val raw = err.trim()
        if (raw.isEmpty()) return "неизвестная ошибка"
        return when {
            raw.startsWith("server:") -> {
                val tail = raw.removePrefix("server:").trim()
                if (tail.startsWith("{")) {
                    val parsed = runCatching {
                        val root = JSONObject(tail)
                        val obj = root.optJSONObject("error") ?: root
                        val parts = mutableListOf<String>()
                        if (obj.has("code") && !obj.isNull("code")) {
                            val codeVal = obj.opt("code")?.toString().orEmpty().trim()
                            if (codeVal.isNotEmpty()) parts.add("код $codeVal")
                        }
                        val status = obj.optString("status").trim()
                        if (status.isNotEmpty()) parts.add(status)
                        val message = obj.optString("message").trim()
                        if (message.isNotEmpty()) parts.add(message)
                        parts.joinToString(", ")
                    }.getOrNull()
                    if (!parsed.isNullOrBlank()) parsed else tail
                } else {
                    val colon = tail.indexOf(':')
                    if (colon > 0) {
                        val type = tail.substring(0, colon).trim()
                        val msg = tail.substring(colon + 1).trim()
                        if (msg.isNotEmpty()) "$type: $msg" else type
                    } else {
                        tail
                    }
                }
            }
            raw.startsWith("closed:") -> "соединение закрыто сервером: ${raw.removePrefix("closed:").trim()}"
            raw.startsWith("wserror:") -> raw.removePrefix("wserror:").trim()
            raw.startsWith("token:") -> raw.removePrefix("token:").trim()
            else -> raw
        }
    }

    private fun wavDurationMs(file: File): Long =
        ((file.length() - 44L).coerceAtLeast(0L) * 1000L) / (AudioUtils.SAMPLE_RATE * 2)

    private fun showRetryOrToast(
        context: Context,
        title: String,
        body: String,
        wavFile: File?,
        failedModel: String,
        altModel: String? = null,
    ) {
        val svc = DictationAccessibilityService.instance
        if (svc != null && wavFile != null && wavFile.exists() && wavFile.length() > 44L) {
            svc.showRetryOverlay(
                title = title,
                body = body,
                wavFile = wavFile,
                failedModel = failedModel,
                altModel = altModel,
            )
        } else {
            TtsHelper.toast(body, long = true)
        }
    }

    fun launchPreflightError(): Pair<String, Int>? {
        val s = PrefsStore.settings.value
        if (!s.useAi || !s.recordTranscribe) return null
        if (s.enableTranslation && s.liveFastTranslate && s.apiKey.isNotBlank() &&
            GeminiClient.liveTranslateLangCode(s.selectedLanguage) != null
        ) {
            return null
        }
        return when (Defaults.engineOf(s.transcribeModel)) {
            EngineKind.TINYASR -> {
                val missing = TinyAsrModels.missingForModel(s.transcribeModel)
                if (missing.isNotEmpty() && !TinyAsrModels.canAutoExtractMissing(s.transcribeModel)) {
                    val names = missing.joinToString(", ") { it.label }
                    "Пакеты TinyASR не скачаны: $names. Откройте настройки и нажмите «Скачать пакеты TinyASR»." to 0
                } else null
            }
            EngineKind.GEMINI_LIVE, EngineKind.GEMINI_BATCH -> {
                if (s.apiKey.isBlank()) {
                    "Нет сохранённого API-ключа Gemini. Введите его в настройках." to 1
                } else null
            }
            EngineKind.ELEVENLABS_LIVE, EngineKind.ELEVENLABS_BATCH -> {
                if (s.elevenLabsKey.isBlank()) {
                    "Нет сохранённого API-ключа ElevenLabs. Введите его в настройках." to 1
                } else null
            }
        }
    }

    fun toggleDictation(context: Context, source: String = "app") {
        val app = context.applicationContext
        val s = PrefsStore.settings.value
        when (_state.value) {
            DictationUiState.RECORDING -> {
                PrefsStore.saveLaunchInfo(source, "остановка записи")
                stopRecording()
            }
            DictationUiState.PROCESSING -> {
                PrefsStore.saveLaunchInfo(source, "идёт обработка")
                TtsHelper.speak("Обработка ещё выполняется")
                TtsHelper.vibrate(150)
            }
            DictationUiState.IDLE -> {
                PrefsStore.saveLaunchInfo(source, "старт (${if (!s.useAi || !s.recordTranscribe) "Android" else s.transcribeModel})")
                if (!s.useAi || !s.recordTranscribe) {
                    startStandardSpeechRecognizer(app)
                } else {
                    startRecording(app)
                }
            }
        }
    }

    private fun startMicForeground(context: Context, text: String) {
        val fgsOk = DictationForegroundService.start(context, text)
        if (!fgsOk) {
            DictationAccessibilityService.instance?.startForegroundMic(text)
        }
    }

    private fun stopMicForeground(context: Context) {
        DictationForegroundService.stop(context)
        DictationAccessibilityService.instance?.stopForegroundMic()
    }

    private fun startRecording(context: Context) {
        val s = PrefsStore.settings.value
        val translateTarget = if (s.enableTranslation && s.liveFastTranslate && s.apiKey.isNotBlank()) {
            GeminiClient.liveTranslateLangCode(s.selectedLanguage)
        } else {
            null
        }
        val fastTranslate = translateTarget != null
        val engine = if (fastTranslate) EngineKind.GEMINI_LIVE else Defaults.engineOf(s.transcribeModel)
        val activeModelLabel = if (fastTranslate) GeminiClient.LIVE_TRANSLATE_MODEL else s.transcribeModel

        // Pre-flight checks
        val preflight = launchPreflightError()
        if (preflight != null) {
            val msg = preflight.first
            _statusMessage.value = msg
            TtsHelper.speak(msg)
            TtsHelper.toast(msg, long = true)
            TtsHelper.vibrate(250)
            TtsHelper.playError()
            return
        }

        _state.value = DictationUiState.RECORDING
        _statusMessage.value = "Запись ($activeModelLabel)..."
        lastDraftWritten = ""
        lastDurationMs = 0L
        tinyStartFailed = false
        liveAutoRetryCount = 0
        startMicForeground(context, "Запись речи ($activeModelLabel)")
        if (s.liveRealtimeInsert || engine == EngineKind.TINYASR) {
            if (DictationImeService.instance?.hasActiveInput() != true) {
                DictationAccessibilityService.instance?.beginDraft()
            }
        } else {
            DictationAccessibilityService.instance?.resetDraft()
        }
        TtsHelper.duckBriefly()
        TtsHelper.vibrate(80)
        TtsHelper.playStart()

        // Start streaming backend
        when (engine) {
            EngineKind.TINYASR -> {
                tinyExecutor.execute {
                    runCatching {
                        if (TinyAsrModels.missingForModel(s.transcribeModel).isNotEmpty()) {
                            TtsHelper.postMain {
                                _statusMessage.value = "Подготовка офлайн-моделей..."
                            }
                            kotlinx.coroutines.runBlocking {
                                TinyAsrModels.ensureBundledExtracted()
                            }
                            val stillMissing = TinyAsrModels.missingForModel(s.transcribeModel)
                            if (stillMissing.isNotEmpty()) {
                                val names = stillMissing.joinToString(", ") { it.label }
                                error("Пакеты TinyASR не готовы: $names")
                            }
                            TtsHelper.postMain {
                                if (_state.value == DictationUiState.RECORDING) {
                                    _statusMessage.value = "Запись (${s.transcribeModel})..."
                                }
                            }
                        }
                        TinyAsrEngine.startSession(s.transcribeModel, s.liveLangMode, s.tinyAsrLastLang)
                    }.onFailure { err ->
                        tinyStartFailed = true
                        val reason = err.message ?: err::class.java.simpleName
                        val msg = "Ошибка запуска TinyASR: $reason"
                        PrefsStore.saveDiagnostics(
                            buildString {
                                appendLine("Вердикт: ОШИБКА ЗАПУСКА TinyASR")
                                appendLine("Модель: ${s.transcribeModel}")
                                appendLine("Причина: $reason")
                            },
                            msg,
                        )
                        recorder.stop()
                        TtsHelper.postMain {
                            stopMicForeground(context)
                            _state.value = DictationUiState.IDLE
                            _statusMessage.value = msg
                            TtsHelper.speak(msg)
                            TtsHelper.toast(msg, long = true)
                            TtsHelper.playError()
                        }
                    }
                }
            }
            EngineKind.GEMINI_LIVE -> {
                activeGeminiLive = GeminiLiveClient(
                    settings = s,
                    onInterim = { fin, inter -> if (s.liveRealtimeInsert) handleLiveDraft(fin, inter, true) },
                    onDone = { text, diag, err, sourceText ->
                        TtsHelper.postMain {
                            finishCloudResult(
                                context = context,
                                text = text,
                                diag = diag,
                                err = err,
                                modelOverride = if (fastTranslate) GeminiClient.LIVE_TRANSLATE_MODEL else null,
                                sourceText = sourceText,
                                isFastTranslate = fastTranslate,
                            )
                        }
                    },
                    translateTargetCode = translateTarget,
                ).also { it.start() }
            }
            EngineKind.ELEVENLABS_LIVE -> {
                activeElevenLive = ElevenLabsLiveClient(
                    settings = s,
                    onInterim = { fin, inter -> if (s.liveRealtimeInsert) handleLiveDraft(fin, inter, true) },
                    onDone = { text, diag, err ->
                        TtsHelper.postMain { finishCloudResult(context, text, diag, err) }
                    }
                ).also { it.start() }
            }
            else -> Unit
        }

        recorder.start(
            settings = s,
            onChunk = { pcm16, floats ->
                when (engine) {
                    EngineKind.TINYASR -> tinyExecutor.execute {
                        val (comm, part) = runCatching { TinyAsrEngine.pushChunk(floats) }.getOrDefault("" to "")
                        if (comm.isNotEmpty() || part.isNotEmpty()) {
                            handleLiveDraft(comm, part, mute = true)
                        }
                    }
                    EngineKind.GEMINI_LIVE -> activeGeminiLive?.sendPcm16(pcm16)
                    EngineKind.ELEVENLABS_LIVE -> activeElevenLive?.sendPcm16(pcm16)
                    else -> Unit
                }
            },
            onAutoSilenceStop = {
                TtsHelper.postMain {
                    _state.value = DictationUiState.PROCESSING
                    _statusMessage.value = "Тишина — завершаю..."
                }
            },
            onFinished = { allPcm16, durationMs, micStats ->
                if (engine == EngineKind.TINYASR && tinyStartFailed) {
                    return@start
                }
                lastEndTimeMs = System.currentTimeMillis()
                lastDurationMs = durationMs
                val wav = File(PrefsStore.historyDir(), "rec_${System.currentTimeMillis()}.wav")
                runCatching { AudioUtils.writeWav(wav, allPcm16) }
                lastWavFile = wav

                TtsHelper.postMain {
                    _state.value = DictationUiState.PROCESSING
                    _statusMessage.value = "Обработка..."
                    TtsHelper.playStop()
                    TtsHelper.vibrate(80)
                    stopMicForeground(context)
                }

                when (engine) {
                    EngineKind.TINYASR -> tinyExecutor.execute {
                        val res = TinyAsrEngine.finishSession()
                        val elapsed = (System.currentTimeMillis() - lastEndTimeMs).coerceAtLeast(0L)
                        saveTinyDiagnostics(s.transcribeModel, res, micStats, elapsed)
                        TtsHelper.postMain {
                            if (res.error.isNotEmpty() && res.text.isEmpty()) {
                                val errMsg = "Ошибка TinyASR: ${res.error}"
                                _state.value = DictationUiState.IDLE
                                _statusMessage.value = errMsg
                                if (wav.exists() && wav.length() > 44L) {
                                    PrefsStore.addHistory(wav, durationMs, "[ошибка TinyASR]", s.transcribeModel)
                                }
                                TtsHelper.speak(errMsg)
                                TtsHelper.vibrate(250)
                                TtsHelper.playError()
                                showRetryOrToast(
                                    context = context,
                                    title = "Ошибка TinyASR",
                                    body = errMsg,
                                    wavFile = wav,
                                    failedModel = s.transcribeModel,
                                    altModel = null,
                                )
                            } else {
                                handleFinalText(
                                    context = context,
                                    rawText = res.text,
                                    skipCommands = false,
                                    wavFile = wav,
                                    durationMs = durationMs,
                                    modelUsed = s.transcribeModel,
                                    isHistoryReplay = false,
                                )
                            }
                        }
                    }
                    EngineKind.GEMINI_LIVE -> {
                        activeGeminiLive?.endStream()
                    }
                    EngineKind.ELEVENLABS_LIVE -> {
                        activeElevenLive?.endStream()
                    }
                    EngineKind.GEMINI_BATCH -> scope.launch {
                        val res = GeminiClient.transcribeAudioBatch(wav, s)
                        val elapsed = (System.currentTimeMillis() - lastEndTimeMs).coerceAtLeast(0L)
                        res.fold(
                            onSuccess = { text ->
                                saveSimpleDiagnostics("Gemini Batch", s.transcribeModel, micStats, elapsed, text.length, "")
                                TtsHelper.postMain {
                                    handleFinalText(
                                        context = context,
                                        rawText = text,
                                        skipCommands = false,
                                        wavFile = wav,
                                        durationMs = durationMs,
                                        modelUsed = s.transcribeModel,
                                        isHistoryReplay = false,
                                    )
                                }
                            },
                            onFailure = { e ->
                                val errMsg = "Ошибка Gemini: ${e.message}"
                                if (wav.exists() && wav.length() > 44L) {
                                    PrefsStore.addHistory(wav, durationMs, "[ошибка сервера]", s.transcribeModel)
                                }
                                saveSimpleDiagnostics("Gemini Batch", s.transcribeModel, micStats, elapsed, 0, e.message.orEmpty())
                                TtsHelper.postMain {
                                    _state.value = DictationUiState.IDLE
                                    _statusMessage.value = errMsg
                                    TtsHelper.speak(errMsg)
                                    TtsHelper.vibrate(250)
                                    TtsHelper.playError()
                                    showRetryOrToast(
                                        context = context,
                                        title = context.getString(R.string.overlay_error_title),
                                        body = errMsg,
                                        wavFile = wav,
                                        failedModel = s.transcribeModel,
                                        altModel = null,
                                    )
                                }
                            }
                        )
                    }
                    EngineKind.ELEVENLABS_BATCH -> scope.launch {
                        val res = ElevenLabsClient.transcribeBatch(wav, s)
                        val elapsed = (System.currentTimeMillis() - lastEndTimeMs).coerceAtLeast(0L)
                        res.fold(
                            onSuccess = { text ->
                                saveSimpleDiagnostics("ElevenLabs Batch", s.transcribeModel, micStats, elapsed, text.length, "")
                                TtsHelper.postMain {
                                    handleFinalText(
                                        context = context,
                                        rawText = text,
                                        skipCommands = false,
                                        wavFile = wav,
                                        durationMs = durationMs,
                                        modelUsed = s.transcribeModel,
                                        isHistoryReplay = false,
                                    )
                                }
                            },
                            onFailure = { e ->
                                val errMsg = "Ошибка ElevenLabs: ${e.message}"
                                if (wav.exists() && wav.length() > 44L) {
                                    PrefsStore.addHistory(wav, durationMs, "[ошибка сервера]", s.transcribeModel)
                                }
                                saveSimpleDiagnostics("ElevenLabs Batch", s.transcribeModel, micStats, elapsed, 0, e.message.orEmpty())
                                TtsHelper.postMain {
                                    _state.value = DictationUiState.IDLE
                                    _statusMessage.value = errMsg
                                    TtsHelper.speak(errMsg)
                                    TtsHelper.vibrate(250)
                                    TtsHelper.playError()
                                    showRetryOrToast(
                                        context = context,
                                        title = context.getString(R.string.overlay_error_title),
                                        body = errMsg,
                                        wavFile = wav,
                                        failedModel = s.transcribeModel,
                                        altModel = null,
                                    )
                                }
                            }
                        )
                    }
                }
            },
            onError = { msg ->
                TtsHelper.postMain {
                    _state.value = DictationUiState.IDLE
                    _statusMessage.value = msg
                    stopMicForeground(context)
                    TtsHelper.speak(msg)
                    TtsHelper.toast(msg, long = true)
                    TtsHelper.vibrate(250)
                    TtsHelper.playError()
                }
            }
        )
    }

    fun stopRecording() {
        if (recorder.isRecording()) {
            recorder.stop()
            _state.value = DictationUiState.PROCESSING
            _statusMessage.value = "Завершение..."
        } else if (activeSpeechRecognizer != null) {
            runCatching { activeSpeechRecognizer?.stopListening() }
        }
    }

    private fun handleLiveDraft(committed: String, interim: String, mute: Boolean) {
        val preview = when {
            committed.isEmpty() -> interim
            interim.isEmpty() -> committed
            committed.contains(interim) -> committed
            interim.contains(committed) -> interim
            else -> "$committed $interim"
        }.trim()
        if (preview.isEmpty() || preview == lastDraftWritten) return
        lastDraftWritten = preview
        TtsHelper.postMain {
            if (mute) TtsHelper.duckBriefly()
            val ime = DictationImeService.instance
            if (ime != null && ime.hasActiveInput()) {
                ime.updateDraft(preview)
            } else {
                DictationAccessibilityService.instance?.updateDraft(preview)
            }
        }
    }

    private fun finishCloudResult(
        context: Context,
        text: String,
        diag: String,
        err: String,
        modelOverride: String? = null,
        diagSuffix: String = "",
        wavFile: File? = lastWavFile,
        isHistoryReplay: Boolean = false,
        sourceText: String = "",
        isFastTranslate: Boolean = false,
    ) {
        activeGeminiLive = null
        activeElevenLive = null
        val s = PrefsStore.settings.value
        val modelUsed = modelOverride?.takeIf { it.isNotBlank() } ?: s.transcribeModel
        val prettyErr = if (err.isNotEmpty()) formatLiveError(err) else ""
        val fullDiag = (if (diagSuffix.isNotEmpty()) "Попытка:$diagSuffix\n" else "") + diag + "\n" + formatMicDiag(recorder.stats)
        PrefsStore.saveDiagnostics(
            fullDiag,
            if (err.isEmpty()) "Готово (${text.length} симв.)$diagSuffix" else "Ошибка$diagSuffix: $prettyErr",
        )

        if (err.isNotEmpty() && text.isEmpty()) {
            val validWav = wavFile?.takeIf { it.exists() && it.length() > 44L }
            val transient = isTransientServerError(err)
            if (transient && validWav != null && liveAutoRetryCount < 1) {
                liveAutoRetryCount++
                _state.value = DictationUiState.PROCESSING
                _statusMessage.value = "Повтор после перегрузки сервера..."
                mainHandler.postDelayed({
                    sendWavToCloudModel(
                        context = context,
                        wavFile = validWav,
                        targetModel = modelUsed,
                        diagSuffix = " [автоповтор 1011]",
                        isHistoryReplay = isHistoryReplay,
                    )
                }, 350L)
                return
            }

            liveAutoRetryCount = 0
            if (!isHistoryReplay && validWav != null) {
                val dur = if (lastDurationMs > 0L) lastDurationMs else wavDurationMs(validWav)
                PrefsStore.addHistory(validWav, dur, "[ошибка сервера]", modelUsed)
            }
            val msg = "Ошибка: $prettyErr"
            _state.value = DictationUiState.IDLE
            _statusMessage.value = msg
            TtsHelper.speak(msg)
            TtsHelper.vibrate(250)
            TtsHelper.playError()
            showRetryOrToast(
                context = context,
                title = context.getString(R.string.overlay_error_title),
                body = msg,
                wavFile = validWav,
                failedModel = modelUsed,
                altModel = if (transient) pickFallbackLiveModel(modelUsed) else null,
            )
            return
        }

        liveAutoRetryCount = 0
        handleFinalText(
            context = context,
            rawText = text,
            skipCommands = isHistoryReplay,
            wavFile = wavFile,
            durationMs = lastDurationMs,
            modelUsed = modelUsed,
            isHistoryReplay = isHistoryReplay,
            commandCheckText = if (isFastTranslate) sourceText else null,
            skipDopApi = isFastTranslate,
        )
    }

    private fun handleFinalText(
        context: Context,
        rawText: String,
        skipCommands: Boolean = false,
        wavFile: File? = lastWavFile,
        durationMs: Long = lastDurationMs,
        modelUsed: String = PrefsStore.settings.value.transcribeModel,
        isHistoryReplay: Boolean = false,
        commandCheckText: String? = null,
        skipDopApi: Boolean = false,
    ) {
        val text = rawText.trim()
        val cmdCandidate = commandCheckText?.trim().orEmpty()
        val validWav = wavFile?.takeIf { it.exists() && it.length() > 44L }

        if (!skipCommands && cmdCandidate.isNotEmpty()) {
            val action = VoiceCommandProcessor.match(cmdCandidate)
            if (action != null) {
                DictationImeService.instance?.resetDraft()
                DictationAccessibilityService.instance?.revertDraft()
                liveAutoRetryCount = 0
                if (!isHistoryReplay && wavFile != null) {
                    runCatching { wavFile.delete() }
                    if (lastWavFile === wavFile) lastWavFile = null
                }
                _state.value = DictationUiState.IDLE
                executeCommand(context, action)
                return
            }
        }

        if (text.isEmpty()) {
            DictationImeService.instance?.resetDraft()
            DictationAccessibilityService.instance?.revertDraft()
            liveAutoRetryCount = 0
            if (!isHistoryReplay && validWav != null) {
                val dur = if (durationMs > 0L) durationMs else wavDurationMs(validWav)
                PrefsStore.addHistory(validWav, dur, "[нет текста]", modelUsed)
            }
            val emptyTitle = context.getString(R.string.overlay_empty_title)
            _state.value = DictationUiState.IDLE
            _statusMessage.value = emptyTitle
            TtsHelper.speak(emptyTitle)
            TtsHelper.playError()
            showRetryOrToast(
                context = context,
                title = emptyTitle,
                body = emptyTitle,
                wavFile = validWav,
                failedModel = modelUsed,
                altModel = null,
            )
            return
        }

        if (!skipCommands && commandCheckText == null) {
            val action = VoiceCommandProcessor.match(text)
            if (action != null) {
                DictationImeService.instance?.resetDraft()
                DictationAccessibilityService.instance?.revertDraft()
                liveAutoRetryCount = 0
                if (!isHistoryReplay && wavFile != null) {
                    runCatching { wavFile.delete() }
                    if (lastWavFile === wavFile) lastWavFile = null
                }
                _state.value = DictationUiState.IDLE
                executeCommand(context, action)
                return
            }
        }

        // Normal dictation (not a voice command): save to history once.
        if (!isHistoryReplay && validWav != null) {
            val dur = if (durationMs > 0L) durationMs else wavDurationMs(validWav)
            PrefsStore.addHistory(validWav, dur, text, modelUsed)
        }

        val s = PrefsStore.settings.value
        if (!skipDopApi && s.dopApi && s.apiKey.isNotBlank()) {
            _statusMessage.value = "Обработка ИИ..."
            scope.launch {
                val res = GeminiClient.processText(text, "0", s)
                TtsHelper.postMain {
                    res.fold(
                        onSuccess = { out -> deliverText(context, out + s.aiEndSymbols, replaceAll = s.chatMode) },
                        onFailure = { e ->
                            _state.value = DictationUiState.IDLE
                            _statusMessage.value = "Ошибка ИИ: ${e.message}"
                            TtsHelper.speak("Ошибка ИИ: ${e.message}")
                            TtsHelper.playError()
                        }
                    )
                }
            }
        } else {
            deliverText(context, text + s.aiEndSymbols, replaceAll = false)
        }
    }

    private fun deliverText(context: Context, finalText: String, replaceAll: Boolean) {
        val s = PrefsStore.settings.value
        _lastTranscript.value = finalText
        _state.value = DictationUiState.IDLE
        _statusMessage.value = "Готово (${finalText.length} симв.)"

        val ime = DictationImeService.instance
        val svc = DictationAccessibilityService.instance
        var inserted = false
        if (ime != null && ime.hasActiveInput()) {
            inserted = ime.commitFinal(finalText, replaceAll = replaceAll)
        }
        if (!inserted && svc != null) {
            inserted = svc.commitFinal(finalText, replaceAll = replaceAll)
            if (!inserted) copyToClipboard(svc, finalText)
            if (s.autoSend && inserted) svc.clickSendButton()
            if (inserted) {
                svc.applyPostDictationFocus(s.postDictationFocus, delayMs = if (s.autoSend) 220L else 120L)
            }
        }
        if (!inserted && svc == null) {
            copyToClipboard(context, finalText)
            TtsHelper.toast("Скопировано в буфер обмена")
        }
        // Announce final inserted text strictly via the user's screen reader (Jieshuo / TalkBack).
        // TtsHelper no longer uses a bundled TextToSpeech engine, so only the screen reader speaks.
        TtsHelper.speak(finalText, delayMs = if (s.autoSend) 250L else 80L)
        TtsHelper.vibrate(80)
        TtsHelper.playDone()
    }

    fun executeCommand(context: Context, action: VoiceCommandProcessor.Action) {
        val s = PrefsStore.settings.value
        when (action) {
            VoiceCommandProcessor.Action.OpenSettings -> {
                val svc = DictationAccessibilityService.instance
                if (svc != null) {
                    svc.showFullSettingsOverlay()
                } else {
                    context.startActivity(Intent(context, MainActivity::class.java).apply {
                        putExtra("open_settings", true)
                        putExtra("tab", 1)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    })
                }
            }
            VoiceCommandProcessor.Action.OpenHistory -> {
                val svc = DictationAccessibilityService.instance
                if (svc != null) {
                    val recent = PrefsStore.history.value.take(3)
                    if (recent.isEmpty()) {
                        TtsHelper.speak(context.getString(R.string.history_empty))
                    } else {
                        svc.showHistoryOverlay(recent)
                    }
                } else {
                    context.startActivity(Intent(context, MainActivity::class.java).apply {
                        putExtra("open_settings", true)
                        putExtra("tab", 2)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    })
                }
            }
            VoiceCommandProcessor.Action.CheckBalance -> checkElevenLabsBalance()
            VoiceCommandProcessor.Action.ToggleRecord -> toggleDictation(context)
            VoiceCommandProcessor.Action.RetryLast -> retryLastRecording(context)
            VoiceCommandProcessor.Action.PickFile -> {
                context.startActivity(Intent(context, MainActivity::class.java).apply {
                    putExtra("open_settings", true)
                    putExtra("pick_audio", true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
            }
            VoiceCommandProcessor.Action.RotateKey -> {
                val res = PrefsStore.rotateGeminiKey()
                val msg = if (res == null) "Нет сохранённых ключей Gemini" else "Применён ключ ${res.first}"
                _statusMessage.value = msg
                TtsHelper.speak(msg)
            }
            VoiceCommandProcessor.Action.MeasureNoise -> measureNoise()
            VoiceCommandProcessor.Action.EditField -> processActiveField(context, "2")
            VoiceCommandProcessor.Action.ProcessField -> processActiveField(context, "1")
            VoiceCommandProcessor.Action.ReadField -> {
                val txt = DictationAccessibilityService.instance?.getCurrentFieldText().orEmpty()
                TtsHelper.speak(txt.ifEmpty { "Текст пуст" })
            }
            VoiceCommandProcessor.Action.DeleteLastSentence -> {
                val (ok, rem) = DictationAccessibilityService.instance?.deleteLastSentence() ?: (false to "")
                TtsHelper.speak(when {
                    !ok -> "Текстовое поле не найдено"
                    rem.isEmpty() -> "Текст очищен"
                    else -> rem
                })
            }
            VoiceCommandProcessor.Action.ClearField -> {
                val ok = DictationAccessibilityService.instance?.clearField() == true
                TtsHelper.speak(if (ok) "Текстовое поле очищено" else "Текстовое поле не найдено")
            }
            VoiceCommandProcessor.Action.ShowCommands -> {
                _commandsDialogText.value = VoiceCommandProcessor.COMMANDS_HELP
                context.startActivity(Intent(context, MainActivity::class.java).apply {
                    putExtra("open_settings", true)
                    putExtra("show_commands", true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
            }
            is VoiceCommandProcessor.Action.EmojiRequest -> {
                scope.launch {
                    val res = GeminiClient.processText(action.rawText, "0", s)
                    TtsHelper.postMain {
                        res.fold(
                            onSuccess = { deliverText(context, it, replaceAll = false) },
                            onFailure = { TtsHelper.speak("Ошибка эмодзи: ${it.message}") }
                        )
                    }
                }
            }
            is VoiceCommandProcessor.Action.SelectTextModel -> {
                val list = s.textModels
                if (action.index in list.indices) {
                    val chosen = list[action.index]
                    PrefsStore.update { it.copy(geminiModel = chosen) }
                    TtsHelper.speak("Выбрана модель ${action.index + 1}: $chosen")
                } else TtsHelper.speak("Нет модели номер ${action.index + 1}")
            }
            is VoiceCommandProcessor.Action.SelectTranscribeModel -> {
                val list = s.transcribeModels
                if (action.index in list.indices) {
                    val chosen = list[action.index]
                    PrefsStore.update { it.copy(transcribeModel = chosen) }
                    TtsHelper.speak("Выбрана модель записи ${action.index + 1}: $chosen")
                } else TtsHelper.speak("Нет модели записи номер ${action.index + 1}")
            }
            is VoiceCommandProcessor.Action.SpeakAndNotify -> {
                _statusMessage.value = action.message
                TtsHelper.speak(action.message)
                TtsHelper.playDone()
            }
        }
    }

    private fun processActiveField(context: Context, mode: String) {
        val s = PrefsStore.settings.value
        val txt = DictationAccessibilityService.instance?.getCurrentFieldText().orEmpty()
        if (txt.isBlank()) {
            TtsHelper.speak("Не удалось получить текст")
            return
        }
        if (s.apiKey.isBlank()) {
            TtsHelper.speak("Нет API-ключа Gemini")
            return
        }
        _state.value = DictationUiState.PROCESSING
        scope.launch {
            val res = GeminiClient.processText(txt, mode, s)
            TtsHelper.postMain {
                res.fold(
                    onSuccess = { deliverText(context, it, replaceAll = true) },
                    onFailure = { e ->
                        _state.value = DictationUiState.IDLE
                        TtsHelper.speak("Ошибка обработки: ${e.message}")
                    }
                )
            }
        }
    }

    fun retryLastRecording(context: Context) {
        val first = PrefsStore.history.value.firstOrNull()
        if (first == null) {
            TtsHelper.speak("Нет сохранённой записи для повтора")
            return
        }
        replayHistoryItem(context, first, PrefsStore.settings.value.transcribeModel)
    }

    fun retryWavWithModel(
        context: Context,
        wavFile: File,
        targetModel: String,
        isFallback: Boolean = false,
    ) {
        if (!wavFile.exists() || wavFile.length() <= 44L) {
            TtsHelper.speak("Файл записи не найден")
            return
        }
        liveAutoRetryCount = 0
        lastWavFile = wavFile
        lastDraftWritten = ""
        val suffix = if (isFallback) " [запасная модель]" else " [повтор]"
        sendWavToCloudModel(
            context = context,
            wavFile = wavFile,
            targetModel = targetModel,
            diagSuffix = suffix,
            isHistoryReplay = true,
        )
    }

    private fun sendWavToCloudModel(
        context: Context,
        wavFile: File,
        targetModel: String,
        diagSuffix: String,
        isHistoryReplay: Boolean,
    ) {
        val baseSettings = PrefsStore.settings.value
        val s = baseSettings.copy(transcribeModel = targetModel)
        val engine = Defaults.engineOf(targetModel)
        lastWavFile = wavFile
        lastEndTimeMs = System.currentTimeMillis()
        _state.value = DictationUiState.PROCESSING
        _statusMessage.value = "Обработка ($targetModel)$diagSuffix..."
        if (!diagSuffix.contains("автоповтор")) {
            TtsHelper.speak("Обрабатываю запись через $targetModel")
        }

        when (engine) {
            EngineKind.TINYASR -> tinyExecutor.execute {
                runCatching {
                    if (TinyAsrModels.missingForModel(s.transcribeModel).isNotEmpty()) {
                        kotlinx.coroutines.runBlocking { TinyAsrModels.ensureBundledExtracted() }
                    }
                    val pcm = AudioUtils.pcm16BytesToFloat(AudioUtils.readWavPcm16(wavFile))
                    val res = TinyAsrEngine.transcribeAudio(s.transcribeModel, s.liveLangMode, pcm)
                    saveTinyDiagnostics(s.transcribeModel, res, MicStats(), res.finishMs)
                    TtsHelper.postMain {
                        if (res.error.isNotEmpty() && res.text.isEmpty()) {
                            val errMsg = "Ошибка TinyASR: ${res.error}"
                            _state.value = DictationUiState.IDLE
                            _statusMessage.value = errMsg
                            TtsHelper.speak(errMsg)
                            TtsHelper.playError()
                            showRetryOrToast(context, "Ошибка TinyASR", errMsg, wavFile, targetModel, null)
                        } else {
                            handleFinalText(
                                context = context,
                                rawText = res.text,
                                skipCommands = true,
                                wavFile = wavFile,
                                modelUsed = targetModel,
                                isHistoryReplay = isHistoryReplay,
                            )
                        }
                    }
                }.onFailure { e ->
                    TtsHelper.postMain {
                        val errMsg = "Ошибка TinyASR: ${e.message}"
                        _state.value = DictationUiState.IDLE
                        _statusMessage.value = errMsg
                        TtsHelper.speak(errMsg)
                        TtsHelper.playError()
                        showRetryOrToast(context, "Ошибка TinyASR", errMsg, wavFile, targetModel, null)
                    }
                }
            }
            EngineKind.GEMINI_LIVE -> scope.launch {
                val pcm = runCatching { AudioUtils.readWavPcm16(wavFile) }.getOrDefault(ByteArray(0))
                if (pcm.isEmpty()) {
                    TtsHelper.postMain {
                        _state.value = DictationUiState.IDLE
                        TtsHelper.speak("Файл записи пуст")
                    }
                    return@launch
                }
                val durMs = wavDurationMs(wavFile)
                val client = GeminiLiveClient(
                    settings = s,
                    onInterim = { _, _ -> },
                    onDone = { text, diag, err, _ ->
                        TtsHelper.postMain {
                            finishCloudResult(
                                context = context,
                                text = text,
                                diag = diag,
                                err = err,
                                modelOverride = targetModel,
                                diagSuffix = diagSuffix,
                                wavFile = wavFile,
                                isHistoryReplay = isHistoryReplay,
                            )
                        }
                    },
                    audioDurationMs = durMs,
                    isReplay = true,
                )
                activeGeminiLive = client
                client.start()
                var offset = 0
                val step = 4096
                while (offset < pcm.size) {
                    val end = (offset + step).coerceAtMost(pcm.size)
                    client.sendPcm16(pcm.copyOfRange(offset, end))
                    offset = end
                }
                lastEndTimeMs = System.currentTimeMillis()
                client.endStream()
            }
            EngineKind.ELEVENLABS_LIVE -> scope.launch {
                val pcm = runCatching { AudioUtils.readWavPcm16(wavFile) }.getOrDefault(ByteArray(0))
                if (pcm.isEmpty()) {
                    TtsHelper.postMain {
                        _state.value = DictationUiState.IDLE
                        TtsHelper.speak("Файл записи пуст")
                    }
                    return@launch
                }
                val client = ElevenLabsLiveClient(
                    settings = s,
                    onInterim = { _, _ -> },
                    onDone = { text, diag, err ->
                        TtsHelper.postMain {
                            finishCloudResult(
                                context = context,
                                text = text,
                                diag = diag,
                                err = err,
                                modelOverride = targetModel,
                                diagSuffix = diagSuffix,
                                wavFile = wavFile,
                                isHistoryReplay = isHistoryReplay,
                            )
                        }
                    }
                )
                activeElevenLive = client
                client.start()
                var offset = 0
                val step = 16384
                while (offset < pcm.size) {
                    val end = (offset + step).coerceAtMost(pcm.size)
                    client.sendPcm16(pcm.copyOfRange(offset, end))
                    offset = end
                }
                lastEndTimeMs = System.currentTimeMillis()
                client.endStream()
            }
            EngineKind.ELEVENLABS_BATCH -> scope.launch {
                val res = ElevenLabsClient.transcribeBatch(wavFile, s)
                TtsHelper.postMain {
                    res.fold(
                        onSuccess = {
                            handleFinalText(
                                context = context,
                                rawText = it,
                                skipCommands = true,
                                wavFile = wavFile,
                                modelUsed = targetModel,
                                isHistoryReplay = isHistoryReplay,
                            )
                        },
                        onFailure = { e ->
                            val errMsg = "Ошибка ElevenLabs: ${e.message}"
                            _state.value = DictationUiState.IDLE
                            _statusMessage.value = errMsg
                            TtsHelper.speak(errMsg)
                            TtsHelper.playError()
                            showRetryOrToast(context, context.getString(R.string.overlay_error_title), errMsg, wavFile, targetModel, null)
                        }
                    )
                }
            }
            EngineKind.GEMINI_BATCH -> scope.launch {
                val res = GeminiClient.transcribeAudioBatch(wavFile, s)
                TtsHelper.postMain {
                    res.fold(
                        onSuccess = {
                            handleFinalText(
                                context = context,
                                rawText = it,
                                skipCommands = true,
                                wavFile = wavFile,
                                modelUsed = targetModel,
                                isHistoryReplay = isHistoryReplay,
                            )
                        },
                        onFailure = { e ->
                            val errMsg = "Ошибка Gemini: ${e.message}"
                            _state.value = DictationUiState.IDLE
                            _statusMessage.value = errMsg
                            TtsHelper.speak(errMsg)
                            TtsHelper.playError()
                            showRetryOrToast(context, context.getString(R.string.overlay_error_title), errMsg, wavFile, targetModel, null)
                        }
                    )
                }
            }
        }
    }

    fun replayHistoryItem(context: Context, item: HistoryItem, modelOverride: String? = null) {
        val file = File(item.filePath)
        if (!file.exists()) {
            TtsHelper.speak("Файл записи не найден")
            return
        }
        val targetModel = if (!modelOverride.isNullOrBlank()) modelOverride else PrefsStore.settings.value.transcribeModel
        liveAutoRetryCount = 0
        lastDraftWritten = ""
        sendWavToCloudModel(
            context = context,
            wavFile = file,
            targetModel = targetModel,
            diagSuffix = " [из истории]",
            isHistoryReplay = true,
        )
    }

    fun transcribePickedAudio(context: Context, uri: Uri) {
        val s = PrefsStore.settings.value
        val engine = Defaults.engineOf(s.transcribeModel)
        _state.value = DictationUiState.PROCESSING
        _statusMessage.value = "Декодирую аудиофайл..."
        TtsHelper.speak("Ожидайте окончания транскрипции файла")

        scope.launch {
            runCatching {
                when (engine) {
                    EngineKind.TINYASR -> {
                        if (TinyAsrModels.missingForModel(s.transcribeModel).isNotEmpty()) {
                            TtsHelper.postMain { _statusMessage.value = "Подготовка офлайн-моделей..." }
                            TinyAsrModels.ensureBundledExtracted()
                        }
                        val missing = TinyAsrModels.missingForModel(s.transcribeModel)
                        if (missing.isNotEmpty()) error("Пакеты TinyASR не скачаны")
                        val floats = AudioUtils.decodeUriToMono16kFloat(context, uri)
                        val res = TinyAsrEngine.transcribeAudio(s.transcribeModel, s.liveLangMode, floats)
                        saveTinyDiagnostics(s.transcribeModel, res, MicStats(), res.finishMs)
                        res.text
                    }
                    EngineKind.ELEVENLABS_LIVE, EngineKind.ELEVENLABS_BATCH -> {
                        val tmp = copyUriToTemp(context, uri)
                        try { ElevenLabsClient.transcribeBatch(tmp, s).getOrThrow() } finally { tmp.delete() }
                    }
                    else -> {
                        val tmp = copyUriToTemp(context, uri)
                        try { GeminiClient.transcribeAudioBatch(tmp, s).getOrThrow() } finally { tmp.delete() }
                    }
                }
            }.fold(
                onSuccess = { text ->
                    TtsHelper.postMain {
                        copyToClipboard(context, text)
                        _lastTranscript.value = text
                        _state.value = DictationUiState.IDLE
                        _statusMessage.value = "Файл расшифрован и скопирован (${text.length} симв.)"
                        TtsHelper.speak(text)
                    }
                },
                onFailure = { e ->
                    TtsHelper.postMain {
                        _state.value = DictationUiState.IDLE
                        _statusMessage.value = "Ошибка файла: ${e.message}"
                        TtsHelper.speak("Ошибка файла: ${e.message}")
                    }
                }
            )
        }
    }

    private fun copyUriToTemp(context: Context, uri: Uri): File {
        val dir = File(context.cacheDir, "audio_pick").apply { mkdirs() }
        val knownExts = setOf("wav", "mp3", "m4a", "ogg", "aac", "flac", "webm", "opus")
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()?.lowercase().orEmpty()
        val displayName = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull().orEmpty()
        val nameExt = displayName.substringAfterLast('.', "").lowercase().takeIf { it in knownExts }
        val mimeExt = when {
            mime.contains("wav") -> "wav"
            mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
            mime.contains("mp4") || mime.contains("m4a") -> "m4a"
            mime.contains("opus") -> "opus"
            mime.contains("ogg") -> "ogg"
            mime.contains("aac") -> "aac"
            mime.contains("flac") -> "flac"
            mime.contains("webm") -> "webm"
            mime.isNotEmpty() -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase()?.takeIf { it in knownExts }
            else -> null
        }
        val ext = nameExt ?: mimeExt ?: "ogg"
        val tmp = File(dir, "pick_${System.currentTimeMillis()}.$ext")
        context.contentResolver.openInputStream(uri)?.use { inp ->
            tmp.outputStream().use { out -> inp.copyTo(out) }
        } ?: error("Не удалось открыть файл")
        return tmp
    }

    fun checkElevenLabsBalance() {
        val key = PrefsStore.settings.value.elevenLabsKey
        if (key.isBlank()) {
            TtsHelper.speak("Нет сохранённого ключа ElevenLabs")
            return
        }
        TtsHelper.speak("Проверяю баланс ElevenLabs")
        scope.launch {
            val res = ElevenLabsClient.checkBalance(key)
            TtsHelper.postMain {
                res.fold(
                    onSuccess = { (spoken, report) ->
                        _balanceReport.value = report
                        TtsHelper.speak(spoken)
                        DictationAccessibilityService.instance?.showBalanceOverlay(report)
                    },
                    onFailure = { e ->
                        _balanceReport.value = "Ошибка: ${e.message}"
                        TtsHelper.speak("Ошибка проверки баланса: ${e.message}")
                    }
                )
            }
        }
    }

    fun measureNoise() {
        if (recorder.isRecording()) {
            TtsHelper.speak("Сейчас идёт запись")
            return
        }
        TtsHelper.speak("Слушаю фон")
        recorder.measureNoiseLevel(
            onResult = { avg, peak ->
                val thr = PrefsStore.settings.value.silenceThreshold
                val msg = "Средний уровень шума: $avg. Пиковый: $peak. Порог тишины: $thr."
                TtsHelper.postMain {
                    _statusMessage.value = msg
                    TtsHelper.speak(msg)
                    TtsHelper.vibrate(80)
                }
            },
            onError = { TtsHelper.postMain { TtsHelper.speak(it) } }
        )
    }

    fun clearCommandsDialog() {
        _commandsDialogText.value = ""
    }

    fun clearBalanceReport() {
        _balanceReport.value = ""
    }

    private fun startStandardSpeechRecognizer(context: Context) {
        TtsHelper.vibrate(80)
        TtsHelper.playStart()
        TtsHelper.duckBriefly()
        _state.value = DictationUiState.RECORDING
        _statusMessage.value = "Стандартное распознавание Android..."
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        activeSpeechRecognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val raw = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                destroySr()
                if (raw.isEmpty()) {
                    _state.value = DictationUiState.IDLE
                    return
                }
                val s = PrefsStore.settings.value
                val cmd = VoiceCommandProcessor.match(raw)
                if (cmd != null) {
                    _state.value = DictationUiState.IDLE
                    executeCommand(context, cmd)
                    return
                }
                if (s.useAi && s.apiKey.isNotBlank()) {
                    _state.value = DictationUiState.PROCESSING
                    scope.launch {
                        val r = GeminiClient.processText(raw, "0", s)
                        TtsHelper.postMain {
                            r.fold(
                                onSuccess = { deliverText(context, it + s.aiEndSymbols, replaceAll = s.chatMode) },
                                onFailure = { e -> _state.value = DictationUiState.IDLE; TtsHelper.speak("Ошибка: ${e.message}") }
                            )
                        }
                    }
                } else {
                    val fmt = (if (s.lowerCaseSend) raw.lowercase() else raw.replaceFirstChar { it.titlecase() }) + s.endSymbols
                    deliverText(context, fmt, replaceAll = false)
                }
            }
            override fun onError(error: Int) {
                destroySr()
                _state.value = DictationUiState.IDLE
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Сеть недоступна"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Нет разрешения на микрофон"
                    SpeechRecognizer.ERROR_NO_MATCH -> "Аудио не распознано"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Ничего не слышу"
                    else -> "Ошибка распознавания ($error)"
                }
                _statusMessage.value = msg
                TtsHelper.speak(msg)
                TtsHelper.playError()
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
        }
        sr.startListening(intent)
    }

    private fun destroySr() {
        runCatching { activeSpeechRecognizer?.destroy() }
        activeSpeechRecognizer = null
    }

    fun copyToClipboard(context: Context, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText("DictationTJ", text))
    }

    private fun saveTinyDiagnostics(model: String, res: TinyAsrResult, mic: MicStats, totalElapsedMs: Long) {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val langLine = if (res.mode == "auto" || res.mode == "ru-en") {
            val det = if (res.detectedLang.isNotEmpty()) "${res.detectedLang} (${(res.detectedProb * 100).toInt()}%)" else "не определён"
            "$det | активный: ${res.activeLang}"
        } else res.activeLang

        val verdict = if (res.error.isNotEmpty()) "ОШИБКА TinyASR: ${res.error}"
        else "TinyASR OK (${res.mode}, native ARM64, ${res.threads} потоков, задержка $totalElapsedMs мс)"
        val shortV = if (res.error.isNotEmpty()) "Ошибка TinyASR: ${res.error}"
        else "TinyASR ${res.mode} native, язык ${res.activeLang}, загрузка ${res.modelLoadMs} мс, ответ $totalElapsedMs мс"

        val report = buildString {
            appendLine("Вердикт: $verdict")
            appendLine()
            appendLine("Время: $now")
            appendLine("Движок: TinyASR (нативный Rust JNI ARM64, без WebView)")
            appendLine("Версия библиотеки: ${res.wasmOrNativeVersion} | потоков: ${res.threads}")
            appendLine("Модель: $model (режим: ${res.mode})")
            appendLine("Язык (tinylid): $langLine")
            appendLine("Время загрузки моделей: ${res.modelLoadMs} мс")
            appendLine("Время finish(): ${res.finishMs} мс (tinylid=${res.lidMs} мс, replay=${res.replayMs} мс, session_finish=${res.sessionFinishMs} мс, смена=${res.switchedLang.ifEmpty { "нет" }})")
            appendLine("Задержка после остановки: $totalElapsedMs мс")
            appendLine("Partial / commit: ${res.partialCount} / ${res.commitCount}")
            appendLine("Длина текста: ${res.text.length} симв.")
            appendLine(formatMicDiag(mic))
            appendLine("Ошибка: ${res.error.ifEmpty { "нет" }}")
            appendLine("События: ${res.firstEvents.ifEmpty { "нет" }}")
        }
        PrefsStore.saveDiagnostics(report, shortV)
    }

    private fun saveSimpleDiagnostics(engine: String, model: String, mic: MicStats, elapsedMs: Long, textLen: Int, err: String) {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val report = buildString {
            appendLine("Время: $now")
            appendLine("Движок: $engine")
            appendLine("Модель: $model")
            appendLine("Задержка: $elapsedMs мс")
            appendLine("Длина текста: $textLen симв.")
            appendLine(formatMicDiag(mic))
            appendLine("Ошибка: ${err.ifEmpty { "нет" }}")
        }
        PrefsStore.saveDiagnostics(report, if (err.isEmpty()) "$engine OK, $elapsedMs мс" else "Ошибка: $err")
    }

    private fun formatMicDiag(m: MicStats): String = buildString {
        appendLine("Микрофон: ${m.actualSource} (запрошено: ${m.requestedSource}${if (m.fallbackToMic) ", откат" else ""})")
        appendLine("AEC: ${m.aecStatus} | Усиление: ${m.gainFactor}x")
        appendLine("Пики ДО усиления (мин/сред/макс): ${m.minPeak} / ${m.avgRawPeak} / ${m.maxRawPeak}")
        appendLine("Пики ПОСЛЕ усиления (сред/макс/клиппинг): ${m.avgOutPeak} / ${m.maxOutPeak} / ${m.clippedSamples}")
    }
}
