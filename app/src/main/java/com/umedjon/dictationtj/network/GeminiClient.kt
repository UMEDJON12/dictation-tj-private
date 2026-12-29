package com.umedjon.dictationtj.network

import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.umedjon.dictationtj.data.AppSettings
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.LiveLangMode
import com.umedjon.dictationtj.data.PrefsStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

object HttpShared {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
}

data class GeminiLiveConfig(
    val modality: String,
    val thinkingLevel: String?,
    val apiVersion: String,
    val note: String,
)

object GeminiClient {
    const val LIVE_FINAL_TAIL_MS = 130L

    fun resolveLiveConfig(model: String, requested: String): GeminiLiveConfig {
        val m = model.trim().lowercase()
        val req = requested.uppercase()
        if (m.contains("transcribe")) {
            return GeminiLiveConfig("TEXT", null, "v1beta", "Модель Transcribe не использует thinkingLevel")
        }
        if (m == "gemini-3.8-live-extended-thinking") {
            val lvl = if (req in listOf("LOW", "MEDIUM", "HIGH")) req else "LOW"
            return GeminiLiveConfig("AUDIO", lvl, "v1alpha", "Применён уровень $lvl")
        }
        if (m == "gemini-3.8-live") {
            return GeminiLiveConfig("AUDIO", null, "v1alpha", "Обычная gemini-3.8-live без thinkingConfig")
        }
        val lvl = if (req in listOf("MINIMAL", "LOW", "MEDIUM", "HIGH")) req else null
        val note = if (lvl != null) "Применён уровень $lvl" else "Быстрый режим (thinkingConfig не отправлен)"
        return GeminiLiveConfig("AUDIO", lvl, "v1beta", note)
    }

    fun computeLiveEndWaitMs(
        model: String,
        hasFinal: Boolean,
        timeoutMs: Long,
        hasInterim: Boolean = false,
    ): Long {
        if (hasFinal) return LIVE_FINAL_TAIL_MS
        if (hasInterim) return timeoutMs.coerceIn(4_500L, 6_000L)
        val m = model.trim().lowercase()
        return if (m.contains("transcribe")) {
            timeoutMs.coerceIn(10_000L, 25_000L)
        } else {
            timeoutMs.coerceIn(6_000L, 15_000L)
        }
    }

    fun transcribeAudioBatch(file: File, settings: AppSettings): Result<String> = runCatching {
        val key = settings.apiKey.trim()
        require(key.isNotEmpty()) { "Нет сохранённого API-ключа Gemini" }
        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        val mime = if (file.name.lowercase().endsWith(".wav")) "audio/wav" else "audio/ogg"
        var prompt = "Транскрибируй это аудио. Верни только текст транскрипции, без комментариев."
        val isTranscribeOnly = settings.transcribeModel.lowercase().contains("transcribe")
        if (!isTranscribeOnly && !settings.dopApi) {
            if (settings.enableTranslation) {
                prompt = "Транскрибируй это аудио и переведи на язык ${settings.selectedLanguage}. Верни только переведённый текст."
            }
            if (settings.addEmojis) {
                prompt += " Добавь один-два смайлика в конце, подходящих по смыслу."
            }
        }
        val useInteractions = isTranscribeOnly && !settings.transcribeModel.lowercase().contains("live")
        val url: String
        val body: JSONObject
        if (useInteractions) {
            url = "https://generativelanguage.googleapis.com/v1beta/interactions"
            body = JSONObject()
                .put("model", settings.transcribeModel)
                .put(
                    "input",
                    JSONArray()
                        .put(JSONObject().put("type", "text").put("text", prompt))
                        .put(JSONObject().put("type", "audio").put("data", b64).put("mime_type", mime))
                )
        } else {
            url = "https://generativelanguage.googleapis.com/v1beta/models/${settings.transcribeModel}:generateContent"
            body = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", prompt))
                            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", mime).put("data", b64)))
                    )
                )
            )
        }
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody(HttpShared.JSON_MEDIA))
            .build()
        val call = HttpShared.client.newBuilder().callTimeout(settings.timeoutMs.coerceAtLeast(15_000L), TimeUnit.MILLISECONDS).build()
        call.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(240)}")
            val data = JSONObject(raw)
            if (useInteractions) {
                val steps = data.optJSONArray("steps") ?: error("Нет steps в ответе")
                for (i in 0 until steps.length()) {
                    val step = steps.optJSONObject(i) ?: continue
                    if (step.optString("type") == "model_output") {
                        val content = step.optJSONArray("content") ?: continue
                        for (j in 0 until content.length()) {
                            val p = content.optJSONObject(j) ?: continue
                            if (p.optString("type") == "text" && p.has("text")) {
                                return@runCatching Defaults.cleanTranscriptNoiseTags(p.getString("text"))
                            }
                        }
                    }
                }
                error("Текст не найден в interactions ответе")
            } else {
                val rawText = data.optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")
                    ?.optJSONObject(0)?.optString("text").orEmpty()
                val text = Defaults.cleanTranscriptNoiseTags(rawText)
                if (text.isEmpty()) error("Пустой ответ от Gemini")
                text
            }
        }
    }

    fun processText(inputText: String, mode: String, settings: AppSettings): Result<String> = runCatching {
        val key = settings.apiKey.trim()
        require(key.isNotEmpty()) { "Нет сохранённого API-ключа Gemini" }
        var text = inputText.trim()
        val isEmojiReq = text.lowercase().startsWith("дай смайл")
        val sysPrompt = if (isEmojiReq) {
            text = text.replace(Regex("[^\\p{L}\\p{N}\\s]"), "")
            Defaults.PROMPT_EMOJI_REQ.format(text)
        } else {
            var p = when {
                mode == "2" -> Defaults.PROMPT_EDITOR2
                settings.chatMode -> {
                    if (settings.detailedAnswers) Defaults.PROMPT_CHAT_DETAILED.format("русский")
                    else Defaults.PROMPT_CHAT_BRIEF.format("русский")
                }
                settings.enableTranslation -> Defaults.PROMPT_TRANSLATE.format(settings.selectedLanguage)
                else -> Defaults.PROMPT_EDITOR
            }
            if (settings.addEmojis && !settings.chatMode) {
                p += "\n\n" + if (settings.emojiMode == "Без цензуры") Defaults.PROMPT_EMOJI_EXPLICIT else Defaults.PROMPT_EMOJI_NEUTRAL
            }
            p
        }
        val fullPrompt = "$sysPrompt\n\n### НАЧАЛО ТЕКСТА ###\n```\n$text\n```\n### КОНЕЦ ТЕКСТА ###"

        val models = settings.textModels.ifEmpty { Defaults.TEXT_MODELS }
        var idx = models.indexOf(settings.geminiModel).coerceAtLeast(0)
        val maxAttempts = if (settings.autoModelSwitch) models.size else 1
        var lastError = "Неизвестная ошибка"

        for (attempt in 0 until maxAttempts) {
            val curModel = models[idx]
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$curModel:generateContent"
            val payload = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", fullPrompt)))
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.1)
                        .put("maxOutputTokens", 2500)
                        .put("topP", 0.95)
                        .put("topK", 40)
                )
                .put(
                    "safetySettings",
                    JSONArray()
                        .put(JSONObject().put("category", "HARM_CATEGORY_HARASSMENT").put("threshold", "BLOCK_ONLY_HIGH"))
                        .put(JSONObject().put("category", "HARM_CATEGORY_HATE_SPEECH").put("threshold", "BLOCK_ONLY_HIGH"))
                        .put(JSONObject().put("category", "HARM_CATEGORY_SEXUALLY_EXPLICIT").put("threshold", "BLOCK_ONLY_HIGH"))
                        .put(JSONObject().put("category", "HARM_CATEGORY_DANGEROUS_CONTENT").put("threshold", "BLOCK_ONLY_HIGH"))
                )
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", key)
                .post(payload.toString().toRequestBody(HttpShared.JSON_MEDIA))
                .build()
            val call = HttpShared.client.newBuilder().callTimeout(settings.timeoutMs.coerceAtLeast(10_000L), TimeUnit.MILLISECONDS).build()
            call.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val rawOut = JSONObject(raw).optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")
                        ?.optJSONObject(0)?.optString("text").orEmpty()
                    val out = Defaults.cleanAiText(rawOut)
                    if (out.isEmpty()) error("Пустой ответ от модели")
                    if (attempt > 0) PrefsStore.update { it.copy(geminiModel = curModel) }
                    return@runCatching out
                }
                lastError = "HTTP ${resp.code}: ${raw.take(200)}"
                if (settings.autoModelSwitch && resp.code in listOf(429, 503, 404) && attempt + 1 < maxAttempts) {
                    idx = (idx + 1) % models.size
                } else {
                    error(lastError)
                }
            }
        }
        error(lastError)
    }
}

class GeminiLiveClient(
    private val settings: AppSettings,
    private val onInterim: (finalText: String, interimText: String) -> Unit,
    private val onDone: (finalText: String, diag: String, err: String) -> Unit,
) {
    @Volatile
    private var ws: WebSocket? = null
    private var cfg: GeminiLiveConfig = GeminiClient.resolveLiveConfig(settings.transcribeModel, settings.liveThinkingLevel)
    @Volatile
    private var setupDone = false
    private val pending = mutableListOf<String>()
    private var chunksSent = 0
    private val finalSb = StringBuilder()
    private var lastInterim = ""
    private var longestInterim = ""
    private var interimCount = 0
    private var inputChunks = 0
    private var msgCount = 0
    private var thoughtsTokens = 0
    private val interactionStatuses = mutableSetOf<String>()
    private var hasThoughtParts = false
    private var setupSent = ""
    private var firstFrames = mutableListOf<String>()
    private var closed = false
    private var modalityRetried = false
    private var endRequestedAt = 0L
    @Volatile
    private var finishDeadlineAt = 0L
    private var finishedReported = false
    private var lastErr = ""
    private val timerHandler = Handler(Looper.getMainLooper())
    private val finishRunnable = Runnable { finishOnce() }

    private fun scheduleFinish(delayMs: Long) {
        finishDeadlineAt = System.currentTimeMillis() + delayMs
        timerHandler.removeCallbacks(finishRunnable)
        timerHandler.postDelayed(finishRunnable, delayMs)
    }

    private fun isAudioChunk(msg: String): Boolean =
        msg.startsWith("""{"realtimeInput":{"audio":""")

    fun start() {
        connect(cfg.modality)
    }

    private fun connect(modality: String) {
        val model = settings.transcribeModel.trim().lowercase()
        val key = settings.apiKey.trim()
        val langCodes = LiveLangMode.entries.find { it.value == settings.liveLangMode }?.codes.orEmpty()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.${cfg.apiVersion}.GenerativeService.BidiGenerateContent"
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", key)
            .build()
        ws = HttpShared.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val genCfg = JSONObject().put("responseModalities", JSONArray().put(modality))
                if (cfg.thinkingLevel != null) {
                    genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", cfg.thinkingLevel))
                }
                val setup = JSONObject()
                    .put("model", "models/$model")
                    .put("generationConfig", genCfg)
                    .put(
                        "realtimeInputConfig",
                        JSONObject().put("automaticActivityDetection", JSONObject().put("disabled", true))
                    )
                if (modality == "AUDIO") {
                    setup.put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Always listen carefully and respond to every user utterance.")))
                    )
                    setup.put("inputAudioTranscription", JSONObject().put("languageCodes", JSONArray(langCodes)))
                    setup.put("outputAudioTranscription", JSONObject())
                } else {
                    val iat = JSONObject().put("languageCodes", JSONArray(langCodes))
                    if (model.contains("transcribe")) {
                        if (settings.transcribeSmartMode) iat.put("mode", "SMART")
                        val vocab = settings.transcribeCustomVocab.split(Regex("[,;\\r\\n]+"))
                            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(1000)
                        if (vocab.isNotEmpty()) iat.put("customVocabulary", JSONArray(vocab))
                    }
                    setup.put("inputAudioTranscription", iat)
                }
                setupSent = JSONObject().put("setup", setup).toString().replace("\\/", "/")
                webSocket.send(setupSent)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleMessage(webSocket, bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lastErr = "wserror:${t.message ?: t::class.java.simpleName}"
                closed = true
                finishOnce()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (code == 1007 && reason.contains("modalit", ignoreCase = true) && !modalityRetried) {
                    modalityRetried = true
                    synchronized(pending) { setupDone = false }
                    connect("AUDIO")
                    return
                }
                if (code != 1000 && lastErr.isEmpty()) lastErr = "closed:$code:$reason"
                closed = true
                finishOnce()
            }
        })
    }

    private fun handleMessage(webSocket: WebSocket, raw: String) {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return
        msgCount++
        if (firstFrames.size < 3) firstFrames.add(trimmed.take(170))
        val resp = runCatching { JSONObject(trimmed) }.getOrNull() ?: return
        resp.optJSONObject("error")?.let { err ->
            val errTxt = err.toString()
            if (errTxt.contains("modalit", ignoreCase = true) && !modalityRetried) {
                modalityRetried = true
                synchronized(pending) { setupDone = false }
                runCatching { webSocket.close(1000, "retry") }
                connect("AUDIO")
                return
            }
            lastErr = "server:$errTxt"
            finishOnce()
            return
        }
        if (resp.has("setupComplete")) {
            synchronized(pending) {
                webSocket.send("""{"realtimeInput":{"activityStart":{}}}""")
                for (msg in pending) {
                    webSocket.send(msg)
                    if (isAudioChunk(msg)) chunksSent++
                }
                pending.clear()
                setupDone = true
            }
            return
        }
        resp.optJSONObject("usageMetadata")?.let { u ->
            thoughtsTokens = maxOf(thoughtsTokens, u.optInt("thoughtsTokenCount", 0))
        }
        resp.optJSONObject("serverContent")?.let { sc ->
            val status = sc.optString("interactionStatus")
            if (status.isNotEmpty()) interactionStatuses.add(status)
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    if (p.optBoolean("thought") || p.has("thoughtSignature")) hasThoughtParts = true
                }
            }
            sc.optJSONObject("interimInputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { inter ->
                interimCount++
                lastInterim = inter
                if (inter.length >= longestInterim.length) longestInterim = inter
                onInterim(finalSb.toString(), inter)
                if (endRequestedAt > 0L) {
                    val now = System.currentTimeMillis()
                    val capMs = settings.timeoutMs.coerceIn(10_000L, 25_000L)
                    val remainingToCap = capMs - (now - endRequestedAt)
                    if (remainingToCap > 0L && (finishDeadlineAt - now) < 3000L) {
                        scheduleFinish(minOf(3000L, remainingToCap))
                    }
                }
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { txt ->
                inputChunks++
                finalSb.append(txt)
                onInterim(finalSb.toString(), "")
                if (endRequestedAt > 0L) {
                    // Final text arrived after stop: wait briefly for any trailing fragment, then finish fast.
                    scheduleFinish(GeminiClient.LIVE_FINAL_TAIL_MS)
                }
            }
            if (sc.optBoolean("turnComplete") && endRequestedAt > 0L && (finalSb.isNotEmpty() || longestInterim.isNotEmpty())) {
                timerHandler.removeCallbacks(finishRunnable)
                finishOnce()
            }
        }
    }

    fun sendPcm16(pcm: ByteArray) {
        val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
        val msg = """{"realtimeInput":{"audio":{"data":"$b64","mimeType":"audio/pcm;rate=16000"}}}"""
        sendOrQueue(msg)
    }

    fun endStream() {
        endRequestedAt = System.currentTimeMillis()
        sendOrQueue("""{"realtimeInput":{"activityEnd":{}}}""")
        val waitMs = GeminiClient.computeLiveEndWaitMs(
            model = settings.transcribeModel,
            hasFinal = finalSb.isNotEmpty(),
            timeoutMs = settings.timeoutMs,
            hasInterim = longestInterim.isNotBlank(),
        )
        scheduleFinish(waitMs)
    }

    private fun sendOrQueue(msg: String) {
        synchronized(pending) {
            val cur = ws
            if (setupDone && cur != null) {
                cur.send(msg)
                if (isAudioChunk(msg)) chunksSent++
            } else {
                pending.add(msg)
            }
        }
    }

    fun close() {
        closed = true
        timerHandler.removeCallbacks(finishRunnable)
        runCatching { ws?.close(1000, "done") }
        ws = null
    }

    fun checkTimeout() {
        if (endRequestedAt > 0L && !finishedReported) {
            val now = System.currentTimeMillis()
            val waitMs = GeminiClient.computeLiveEndWaitMs(
                model = settings.transcribeModel,
                hasFinal = finalSb.isNotEmpty(),
                timeoutMs = settings.timeoutMs,
                hasInterim = longestInterim.isNotBlank(),
            )
            val deadline = if (finishDeadlineAt > 0L) finishDeadlineAt else endRequestedAt + waitMs
            if (now >= deadline) {
                finishOnce()
            }
        }
    }

    private fun finishOnce() {
        if (finishedReported) return
        finishedReported = true
        timerHandler.removeCallbacks(finishRunnable)
        val (sentCount, pendingCount) = synchronized(pending) { chunksSent to pending.size }
        var text = finalSb.toString().trim()
        var smartNote = ""
        if (text.isEmpty() && longestInterim.isNotBlank()) {
            text = longestInterim.trim()
            smartNote = "ТАЙМАУТ ФИНАЛА: взят накопленный interim (${text.length} симв.)"
        }
        if (text.isNotEmpty() && settings.transcribeSmartMode && settings.transcribeModel.lowercase().contains("transcribe")) {
            val rawLen = longestInterim.trim().length
            if (rawLen >= 80 && text.length < (rawLen * 0.65).toInt()) {
                text = longestInterim.trim()
                smartNote = "ЗАЩИТА SMART: восстановлен полный сырой текст ($rawLen симв.)"
            }
        }
        val elapsed = if (endRequestedAt > 0L) (System.currentTimeMillis() - endRequestedAt).coerceAtLeast(0L) else 0L
        val rawTrim = longestInterim.trim()
        val finalTrim = text.trim()
        val diag = buildString {
            appendLine("Движок: Gemini Live (нативный OkHttp WebSocket, без WebView)")
            appendLine("Модель: ${settings.transcribeModel}")
            appendLine("Endpoint: ${cfg.apiVersion} | thinkingLevel: ${cfg.thinkingLevel ?: "по умолчанию"}")
            appendLine("Комментарий: ${cfg.note}")
            appendLine("setupComplete: ${if (setupDone) "Да" else "Нет"}")
            appendLine("Чанков аудио (отправлено / в очереди): $sentCount / $pendingCount")
            appendLine("interactionStatus: ${interactionStatuses.joinToString(", ").ifEmpty { "не приходили" }}")
            appendLine("thoughtsTokenCount: $thoughtsTokens | thought parts: ${if (hasThoughtParts) "Да" else "Нет"}")
            appendLine("Задержка после остановки: $elapsed мс")
            appendLine("Кадров / inputTranscription / interim: $msgCount / $inputChunks / $interimCount")
            if (rawTrim.isNotEmpty()) {
                if (rawTrim == finalTrim) {
                    appendLine("SMART-сравнение: сырой (interim) и финал совпали (${finalTrim.length} симв.)")
                } else {
                    appendLine("SMART-сравнение:")
                    appendLine("  Сырой (interim, ${rawTrim.length} симв.): $rawTrim")
                    appendLine("  Финал (${finalTrim.length} симв.): $finalTrim")
                }
            }
            if (smartNote.isNotEmpty()) appendLine(smartNote)
            appendLine("Ошибка: ${lastErr.ifEmpty { "нет" }}")
            appendLine("Первые кадры: ${firstFrames.joinToString(" || ").ifEmpty { "нет" }}")
            appendLine("setup JSON: $setupSent")
        }
        close()
        onDone(text, diag, lastErr)
    }
}
