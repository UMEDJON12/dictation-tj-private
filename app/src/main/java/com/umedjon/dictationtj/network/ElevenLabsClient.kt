package com.umedjon.dictationtj.network

import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.umedjon.dictationtj.data.AppSettings
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.util.AudioUtils
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object ElevenLabsClient {
    fun langParams(langMode: String): Pair<String, List<String>> = when (langMode) {
        "AUTO" -> "" to emptyList()
        "TG" -> "tg" to emptyList()
        "RU" -> "ru" to emptyList()
        "TG_RU" -> "tg" to listOf("ru")
        "TG_RU_EN" -> "tg" to listOf("ru", "en")
        else -> "tg" to listOf("ru")
    }

    fun checkBalance(apiKey: String): Result<Pair<String, String>> = runCatching {
        val key = apiKey.trim()
        require(key.isNotEmpty()) { "Нет сохранённого ключа ElevenLabs" }
        val req = Request.Builder()
            .url("https://api.elevenlabs.io/v1/user/subscription")
            .header("xi-api-key", key)
            .get()
            .build()
        HttpShared.client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(200)}")
            val data = JSONObject(raw)
            val used = data.optLong("character_count", 0L)
            val limit = data.optLong("character_limit", 0L)
            val left = (limit - used).coerceAtLeast(0L)
            val pct = if (limit > 0) (left * 100 / limit) else 0L
            val tier = data.optString("tier", "неизвестно")
            val status = data.optString("status", "active")
            val resetUnix = data.optLong("next_character_count_reset_unix", 0L)
            val resetStr = if (resetUnix > 0) {
                SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(resetUnix * 1000L))
            } else "не указана"
            val spoken = "Баланс ElevenLabs. Осталось ${AudioUtils.formatIntSpaces(left)} из ${AudioUtils.formatIntSpaces(limit)} кредитов ($pct%). Сброс: $resetStr"
            val report = listOf(
                "Тариф: $tier ($status)",
                "Осталось: ${AudioUtils.formatIntSpaces(left)} ($pct%)",
                "Использовано: ${AudioUtils.formatIntSpaces(used)}",
                "Месячный лимит: ${AudioUtils.formatIntSpaces(limit)}",
                "Дата сброса: $resetStr",
            ).joinToString("\n")
            spoken to report
        }
    }

    fun transcribeBatch(file: File, settings: AppSettings): Result<String> = runCatching {
        val key = settings.elevenLabsKey.trim()
        require(key.isNotEmpty()) { "Нет сохранённого ключа ElevenLabs" }
        var modelId = settings.transcribeModel.trim()
        if (modelId.contains("live", ignoreCase = true)) modelId = "scribe_v3"
        val (primary, secondary) = langParams(settings.liveLangMode)
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model_id", modelId)
        if (primary.isNotEmpty()) mb.addFormDataPart("language_code", primary)
        for (sl in secondary) if (sl.isNotEmpty()) mb.addFormDataPart("secondary_language_codes", sl)
        if (settings.elevenSmartEdit) mb.addFormDataPart("transcript_edit", Defaults.ELEVENLABS_EDIT_PROMPT)
        mb.addFormDataPart("file", file.name, file.asRequestBody("application/octet-stream".toMediaType()))

        val req = Request.Builder()
            .url("https://api.elevenlabs.io/v1/speech-to-text")
            .header("xi-api-key", key)
            .post(mb.build())
            .build()
        val call = HttpShared.client.newBuilder().callTimeout(settings.timeoutMs.coerceAtLeast(30_000L), TimeUnit.MILLISECONDS).build()
        call.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("ElevenLabs HTTP ${resp.code}: ${raw.take(220)}")
            val data = JSONObject(raw)
            val edited = data.optJSONObject("edited_transcript")
            val text = if (edited != null && edited.optString("kind") == "transcript" && edited.has("text")) {
                edited.getString("text")
            } else data.optString("text")
            val cleaned = Defaults.cleanTranscriptNoiseTags(text)
            if (cleaned.isEmpty()) error("Пустой ответ ElevenLabs")
            cleaned
        }
    }
}

class ElevenLabsLiveClient(
    private val settings: AppSettings,
    private val onInterim: (finalText: String, interimText: String) -> Unit,
    private val onDone: (finalText: String, diag: String, err: String) -> Unit,
) {
    private var ws: WebSocket? = null
    private var setupDone = false
    private val pending = mutableListOf<String>()
    private val finalParts = mutableListOf<String>()
    private var lastInterim = ""
    private var pendingCommitted = ""
    private var finished = false
    private var lastErr = ""
    private var endRequestedAt = 0L
    private var msgCount = 0
    private val timerHandler = Handler(Looper.getMainLooper())
    private val finishRunnable = Runnable { finishOnce() }

    private fun scheduleFinish(delayMs: Long) {
        timerHandler.removeCallbacks(finishRunnable)
        timerHandler.postDelayed(finishRunnable, delayMs)
    }

    fun start() {
        Thread {
            try {
                val tokReq = Request.Builder()
                    .url("https://api.elevenlabs.io/v1/single-use-token/realtime_scribe")
                    .header("xi-api-key", settings.elevenLabsKey.trim())
                    .post("".toRequestBody(null))
                    .build()
                val token = HttpShared.client.newCall(tokReq).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    if (!r.isSuccessful) error("Token HTTP ${r.code}: ${raw.take(160)}")
                    JSONObject(raw).getString("token")
                }
                connect(token)
            } catch (e: Throwable) {
                lastErr = "token:${e.message ?: e::class.java.simpleName}"
                finishOnce()
            }
        }.start()
    }

    private fun connect(token: String) {
        val (primary, secondary) = ElevenLabsClient.langParams(settings.liveLangMode)
        val qs = buildString {
            append("model_id=").append(settings.transcribeModel.trim())
            append("&audio_format=pcm_16000&commit_strategy=manual")
            if (primary.isNotEmpty()) append("&language_code=").append(primary)
            for (sl in secondary) append("&secondary_language_codes=").append(sl)
            if (settings.elevenSmartEdit) {
                append("&transcript_edit=").append(URLEncoder.encode(Defaults.ELEVENLABS_EDIT_PROMPT, "UTF-8").replace("+", "%20"))
            }
            append("&token=").append(URLEncoder.encode(token, "UTF-8"))
        }
        val req = Request.Builder().url("wss://api.elevenlabs.io/v1/speech-to-text/realtime?$qs").build()
        ws = HttpShared.client.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                msgCount++
                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (val mt = obj.optString("message_type")) {
                    "session_started" -> {
                        setupDone = true
                        synchronized(pending) {
                            for (m in pending) webSocket.send(m)
                            pending.clear()
                        }
                    }
                    "partial_transcript" -> {
                        val t = obj.optString("text")
                        if (t.isNotEmpty()) {
                            lastInterim = t
                            onInterim(finalParts.joinToString(" "), t)
                        }
                    }
                    "committed_transcript", "committed_transcript_with_timestamps" -> {
                        val seg = obj.optString("text")
                        if (settings.elevenSmartEdit && seg.isNotEmpty()) {
                            pendingCommitted = seg
                            lastInterim = seg
                            if (endRequestedAt > 0L) scheduleFinish(1800L)
                        } else {
                            if (seg.isNotEmpty()) finalParts.add(seg)
                            finishOnce()
                        }
                    }
                    "edited_transcript" -> {
                        val ed = obj.optString("edited_text").ifBlank { obj.optString("text") }.ifBlank { pendingCommitted }
                        if (ed.isNotEmpty()) finalParts.add(ed)
                        finishOnce()
                    }
                    "error", "auth_error", "quota_exceeded", "rate_limited", "transcriber_error", "input_error" -> {
                        lastErr = "server:$mt:${obj.optString("message", obj.optString("error"))}"
                        finishOnce()
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lastErr = "wserror:${t.message ?: t::class.java.simpleName}"
                finishOnce()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (pendingCommitted.isNotEmpty() && finalParts.isEmpty()) finalParts.add(pendingCommitted)
                if (code != 1000 && lastErr.isEmpty() && finalParts.isEmpty()) lastErr = "closed:$code:$reason"
                finishOnce()
            }
        })
    }

    fun sendPcm16(pcm: ByteArray) {
        val msg = JSONObject()
            .put("message_type", "input_audio_chunk")
            .put("audio_base_64", Base64.encodeToString(pcm, Base64.NO_WRAP))
            .put("commit", false)
            .put("sample_rate", 16000)
            .toString()
        sendOrQueue(msg)
    }

    fun endStream() {
        endRequestedAt = System.currentTimeMillis()
        val msg = """{"message_type":"input_audio_chunk","audio_base_64":"","commit":true,"sample_rate":16000}"""
        sendOrQueue(msg)
        scheduleFinish(if (settings.elevenSmartEdit) 4500L else 3000L)
    }

    private fun sendOrQueue(msg: String) {
        val cur = ws
        if (setupDone && cur != null) cur.send(msg)
        else synchronized(pending) { pending.add(msg) }
    }

    fun close() {
        timerHandler.removeCallbacks(finishRunnable)
        runCatching { ws?.close(1000, "done") }
        ws = null
    }

    private fun finishOnce() {
        if (finished) return
        finished = true
        timerHandler.removeCallbacks(finishRunnable)
        if (pendingCommitted.isNotEmpty() && finalParts.isEmpty()) finalParts.add(pendingCommitted)
        val out = Defaults.cleanTranscriptNoiseTags(
            finalParts.joinToString(" ").trim().ifEmpty { lastInterim.trim() }
        )
        val elapsed = if (endRequestedAt > 0L) (System.currentTimeMillis() - endRequestedAt).coerceAtLeast(0L) else 0L
        val diag = buildString {
            appendLine("Движок: ElevenLabs Scribe Realtime (нативный OkHttp WebSocket)")
            appendLine("Модель: ${settings.transcribeModel}")
            appendLine("Smart edit: ${if (settings.elevenSmartEdit) "вкл" else "выкл"}")
            appendLine("Задержка после остановки: $elapsed мс")
            appendLine("Сообщений от сервера: $msgCount")
            appendLine("Ошибка: ${lastErr.ifEmpty { "нет" }}")
        }
        close()
        onDone(out, diag, lastErr)
    }
}
