package com.umedjon.dictationtj.data

import android.content.Context
import android.content.SharedPreferences
import com.umedjon.dictationtj.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PrefsStore {
    private const val PREFS_NAME = "dictation_tj_prefs"
    private const val MAX_HISTORY = 10
    private const val KEY_LEARNED_HINTS = "learned_hints"
    private const val MAX_LEARNED_HINTS = 300

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _history = MutableStateFlow<List<HistoryItem>>(emptyList())
    val history: StateFlow<List<HistoryItem>> = _history.asStateFlow()

    private val _diagReport = MutableStateFlow("")
    val diagReport: StateFlow<String> = _diagReport.asStateFlow()

    private val _diagShort = MutableStateFlow("")
    val diagShort: StateFlow<String> = _diagShort.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _settings.value = loadSettings()
        _history.value = loadHistory()
        _diagReport.value = prefs.getString("last_diag_report", "").orEmpty()
        _diagShort.value = prefs.getString("last_diag_short", "").orEmpty()
    }

    fun historyDir(): File = File(appContext.filesDir, "history").apply { mkdirs() }

    private fun splitPipe(raw: String?, fallback: List<String>): List<String> {
        if (raw.isNullOrBlank()) return fallback
        val list = raw.split('|').map { it.trim() }.filter { it.isNotEmpty() }
        return if (list.isEmpty()) fallback else list
    }

    private fun loadSettings(): AppSettings {
        val rawTextModels = splitPipe(prefs.getString("model_list", null), Defaults.TEXT_MODELS)
        val textModels = if (!prefs.getBoolean("text_models_migrated_v17", false)) {
            val replaced = Defaults.TEXT_MODELS
            prefs.edit()
                .putString("model_list", replaced.joinToString("|"))
                .putBoolean("text_models_migrated_v17", true)
                .apply()
            replaced
        } else {
            rawTextModels
        }
        val rawTransModels = splitPipe(prefs.getString("model_list2", null), Defaults.TRANSCRIBE_MODELS)
        val transModels = if (!prefs.getBoolean("transcribe_models_migrated_v17", false)) {
            val replaced = Defaults.TRANSCRIBE_MODELS
            prefs.edit()
                .putString("model_list2", replaced.joinToString("|"))
                .putBoolean("transcribe_models_migrated_v17", true)
                .apply()
            replaced
        } else {
            rawTransModels
        }
        val savedGeminiModel = prefs.getString("gemini_model", textModels.first()).orEmpty().ifBlank { textModels.first() }
        val effectiveGeminiModel = if (savedGeminiModel in textModels) {
            savedGeminiModel
        } else {
            val fallback = textModels.first()
            prefs.edit().putString("gemini_model", fallback).apply()
            fallback
        }
        val savedTransModel = prefs.getString("gemini_model2", "tinyasr-auto").orEmpty().ifBlank { "tinyasr-auto" }
        val effectiveTransModel = if (savedTransModel in transModels) {
            savedTransModel
        } else {
            val fallback = "tinyasr-auto"
            prefs.edit().putString("gemini_model2", fallback).apply()
            fallback
        }
        val rawHints = splitPipe(prefs.getString("hint_list", null), Defaults.HINTS)
        val hints = if (!prefs.getBoolean("hints_migrated_v2", false)) {
            val merged = Defaults.mergeMissingHints(rawHints)
            prefs.edit()
                .putString("hint_list", merged.joinToString("|"))
                .putBoolean("hints_migrated_v2", true)
                .apply()
            merged
        } else {
            rawHints
        }
        val langs = splitPipe(prefs.getString("languages_order", null), Defaults.LANGUAGES)
        val keys = prefs.getString("api_keys_list", "").orEmpty()
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
        return AppSettings(
            apiKey = prefs.getString("api_key", "").orEmpty().trim(),
            apiKeysList = keys,
            elevenLabsKey = prefs.getString("elevenlabs_api_key", "").orEmpty().trim(),
            geminiModel = effectiveGeminiModel,
            transcribeModel = effectiveTransModel,
            textModels = textModels,
            transcribeModels = transModels,
            hints = hints,
            useAi = prefs.getBoolean("use_ai", true),
            recordTranscribe = prefs.getBoolean("record_transcribe", true),
            dopApi = prefs.getBoolean("ch_dopapi", false),
            detectHints = prefs.getBoolean("ch_hints", true),
            forceCursorEnd = prefs.getBoolean("ch_cursor", false),
            autoStopOnSilence = prefs.getBoolean("ch_auto", false),
            silenceMs = prefs.getInt("silence_ms", 2000),
            silenceThreshold = prefs.getInt("silence_threshold", 2500),
            autoModelSwitch = prefs.getBoolean("auto_model_switch", true),
            enableTranslation = prefs.getBoolean("enable_translation", false),
            liveFastTranslate = prefs.getBoolean("live_fast_translate", false),
            selectedLanguage = prefs.getString("selected_language", "русский").orEmpty().ifBlank { "русский" },
            languagesOrder = langs,
            addEmojis = prefs.getBoolean("add_emojis", false),
            emojiMode = prefs.getString("emoji_mode", "Обычные").orEmpty().ifBlank { "Обычные" },
            endSymbols = prefs.getString("end_symbols", "").orEmpty(),
            aiEndSymbols = prefs.getString("ai_end_symbols", "").orEmpty(),
            chatMode = prefs.getBoolean("chat_mode", false),
            detailedAnswers = prefs.getBoolean("detailed_answers", false),
            focusMode = prefs.getBoolean("focus_mode", false),
            soundEnabled = prefs.getBoolean("sound_enabled", true),
            vibrationEnabled = prefs.getBoolean("vibration_enabled", true),
            soundVolume = prefs.getInt("sound_val", 80),
            autoSend = prefs.getBoolean("auto_send", false),
            showServerErrors = prefs.getBoolean("show_server_errors", false),
            timeoutMs = prefs.getLong("timeout_ms", 15000L).coerceIn(5000L, 90000L),
            lowerCaseSend = prefs.getBoolean("registr_send", false),
            liveThinkingLevel = prefs.getString("live_thinking_level", "AUTO").orEmpty().ifBlank { "AUTO" },
            liveLangMode = prefs.getString("live_lang_mode", "TG_RU").orEmpty().ifBlank { "TG_RU" },
            voiceRecSource = prefs.getBoolean("voice_rec_source", false),
            liveAecEnabled = prefs.getBoolean("live_aec_enabled", false),
            liveRealtimeInsert = prefs.getBoolean("live_realtime_insert", true),
            liveMicGainMode = prefs.getString("live_mic_gain_mode", "1.0").orEmpty().ifBlank { "1.0" },
            transcribeSmartMode = prefs.getBoolean("transcribe_smart_mode", true),
            transcribeCustomVocab = prefs.getString("transcribe_custom_vocab", "").orEmpty(),
            elevenSmartEdit = prefs.getBoolean("elevenlabs_smart_edit", true),
            tinyAsrLastLang = prefs.getString("tinyasr_last_lang", "tg").orEmpty().ifBlank { "tg" },
            lastAudioDir = prefs.getString("last_audio_dir", "").orEmpty(),
            overlayMode = prefs.getString("overlay_mode", "keyboard").orEmpty().ifBlank { "keyboard" },
            overlayPosition = prefs.getString("overlay_position", "top_right").orEmpty().ifBlank { "top_right" },
            overlayCustomPos = prefs.getBoolean("overlay_custom_pos", false),
            overlayX = prefs.getInt("overlay_x", 24),
            overlayY = prefs.getInt("overlay_y", 260),
            overlayAutoFocusOnKeyboard = prefs.getBoolean("overlay_auto_focus_on_keyboard", false),
            postDictationFocus = prefs.getString("post_dictation_focus", "input").orEmpty().ifBlank { "input" },
            imeAutoStart = prefs.getBoolean("ime_auto_start", true),
            imeAutoReturn = prefs.getBoolean("ime_auto_return", false),
            volumeKeyShortcut = prefs.getBoolean("volume_key_shortcut", false),
            themeMode = prefs.getString("theme_mode", "dark").orEmpty().ifBlank { "dark" },
            lastLaunchInfo = prefs.getString("last_launch_info", "").orEmpty(),
        )
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putString("api_key", next.apiKey.trim())
            .putString("api_keys_list", next.apiKeysList.joinToString("\n"))
            .putString("elevenlabs_api_key", next.elevenLabsKey.trim())
            .putString("gemini_model", next.geminiModel)
            .putString("gemini_model2", next.transcribeModel)
            .putString("model_list", next.textModels.joinToString("|"))
            .putString("model_list2", next.transcribeModels.joinToString("|"))
            .putString("hint_list", next.hints.joinToString("|"))
            .putString("languages_order", next.languagesOrder.joinToString("|"))
            .putBoolean("use_ai", next.useAi)
            .putBoolean("record_transcribe", next.recordTranscribe)
            .putBoolean("ch_dopapi", next.dopApi)
            .putBoolean("ch_hints", next.detectHints)
            .putBoolean("ch_cursor", next.forceCursorEnd)
            .putBoolean("ch_auto", next.autoStopOnSilence)
            .putInt("silence_ms", next.silenceMs)
            .putInt("silence_threshold", next.silenceThreshold)
            .putBoolean("auto_model_switch", next.autoModelSwitch)
            .putBoolean("enable_translation", next.enableTranslation)
            .putBoolean("live_fast_translate", next.liveFastTranslate)
            .putString("selected_language", next.selectedLanguage)
            .putBoolean("add_emojis", next.addEmojis)
            .putString("emoji_mode", next.emojiMode)
            .putString("end_symbols", next.endSymbols)
            .putString("ai_end_symbols", next.aiEndSymbols)
            .putBoolean("chat_mode", next.chatMode)
            .putBoolean("detailed_answers", next.detailedAnswers)
            .putBoolean("focus_mode", next.focusMode)
            .putBoolean("sound_enabled", next.soundEnabled)
            .putBoolean("vibration_enabled", next.vibrationEnabled)
            .putInt("sound_val", next.soundVolume)
            .putBoolean("auto_send", next.autoSend)
            .putBoolean("show_server_errors", next.showServerErrors)
            .putLong("timeout_ms", next.timeoutMs)
            .putBoolean("registr_send", next.lowerCaseSend)
            .putString("live_thinking_level", next.liveThinkingLevel)
            .putString("live_lang_mode", next.liveLangMode)
            .putBoolean("voice_rec_source", next.voiceRecSource)
            .putBoolean("live_aec_enabled", next.liveAecEnabled)
            .putBoolean("live_realtime_insert", next.liveRealtimeInsert)
            .putString("live_mic_gain_mode", next.liveMicGainMode)
            .putBoolean("transcribe_smart_mode", next.transcribeSmartMode)
            .putString("transcribe_custom_vocab", next.transcribeCustomVocab)
            .putBoolean("elevenlabs_smart_edit", next.elevenSmartEdit)
            .putString("tinyasr_last_lang", next.tinyAsrLastLang)
            .putString("last_audio_dir", next.lastAudioDir)
            .putString("overlay_mode", next.overlayMode)
            .putString("overlay_position", next.overlayPosition)
            .putBoolean("overlay_custom_pos", next.overlayCustomPos)
            .putInt("overlay_x", next.overlayX)
            .putInt("overlay_y", next.overlayY)
            .putBoolean("overlay_auto_focus_on_keyboard", next.overlayAutoFocusOnKeyboard)
            .putString("post_dictation_focus", next.postDictationFocus)
            .putBoolean("ime_auto_start", next.imeAutoStart)
            .putBoolean("ime_auto_return", next.imeAutoReturn)
            .putBoolean("volume_key_shortcut", next.volumeKeyShortcut)
            .putString("theme_mode", next.themeMode)
            .putString("last_launch_info", next.lastLaunchInfo)
            .apply()
    }

    fun promoteLanguage(lang: String) {
        update { s ->
            val list = s.languagesOrder.toMutableList()
            list.remove(lang)
            list.add(0, lang)
            s.copy(selectedLanguage = lang, languagesOrder = list)
        }
    }

    fun rotateGeminiKey(): Pair<Int, String>? {
        val s = _settings.value
        val keys = s.apiKeysList.filter { it.isNotBlank() }
        if (keys.isEmpty()) return null
        val curIdx = keys.indexOf(s.apiKey)
        val nextIdx = if (curIdx >= 0 && curIdx + 1 < keys.size) curIdx + 1 else 0
        val nextKey = keys[nextIdx]
        update { it.copy(apiKey = nextKey) }
        return (nextIdx + 1) to nextKey
    }

    fun exportSettingsJson(): String = exportSettingsToJson(_settings.value, appVersion = BuildConfig.VERSION_NAME)

    fun importSettingsJson(rawJson: String): Result<Int> {
        val parsed = parseSettingsFromJson(rawJson, base = AppSettings())
        return parsed.map { (restored, count) ->
            update { restored }
            count
        }
    }

    fun exportSettingsToJson(
        s: AppSettings,
        appVersion: String = BuildConfig.VERSION_NAME,
        exportedAt: String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date()),
    ): String {
        val settingsObj = JSONObject().apply {
            put("apiKey", s.apiKey)
            put("apiKeysList", JSONArray(s.apiKeysList))
            put("elevenLabsKey", s.elevenLabsKey)
            put("geminiModel", s.geminiModel)
            put("transcribeModel", s.transcribeModel)
            put("textModels", JSONArray(s.textModels))
            put("transcribeModels", JSONArray(s.transcribeModels))
            put("hints", JSONArray(s.hints))
            put("useAi", s.useAi)
            put("recordTranscribe", s.recordTranscribe)
            put("dopApi", s.dopApi)
            put("detectHints", s.detectHints)
            put("forceCursorEnd", s.forceCursorEnd)
            put("autoStopOnSilence", s.autoStopOnSilence)
            put("silenceMs", s.silenceMs)
            put("silenceThreshold", s.silenceThreshold)
            put("autoModelSwitch", s.autoModelSwitch)
            put("enableTranslation", s.enableTranslation)
            put("liveFastTranslate", s.liveFastTranslate)
            put("selectedLanguage", s.selectedLanguage)
            put("languagesOrder", JSONArray(s.languagesOrder))
            put("addEmojis", s.addEmojis)
            put("emojiMode", s.emojiMode)
            put("endSymbols", s.endSymbols)
            put("aiEndSymbols", s.aiEndSymbols)
            put("chatMode", s.chatMode)
            put("detailedAnswers", s.detailedAnswers)
            put("focusMode", s.focusMode)
            put("soundEnabled", s.soundEnabled)
            put("vibrationEnabled", s.vibrationEnabled)
            put("soundVolume", s.soundVolume)
            put("autoSend", s.autoSend)
            put("showServerErrors", s.showServerErrors)
            put("timeoutMs", s.timeoutMs)
            put("lowerCaseSend", s.lowerCaseSend)
            put("liveThinkingLevel", s.liveThinkingLevel)
            put("liveLangMode", s.liveLangMode)
            put("voiceRecSource", s.voiceRecSource)
            put("liveAecEnabled", s.liveAecEnabled)
            put("liveRealtimeInsert", s.liveRealtimeInsert)
            put("liveMicGainMode", s.liveMicGainMode)
            put("transcribeSmartMode", s.transcribeSmartMode)
            put("transcribeCustomVocab", s.transcribeCustomVocab)
            put("elevenSmartEdit", s.elevenSmartEdit)
            put("tinyAsrLastLang", s.tinyAsrLastLang)
            put("lastAudioDir", s.lastAudioDir)
            put("overlayMode", s.overlayMode)
            put("overlayPosition", s.overlayPosition)
            put("overlayCustomPos", s.overlayCustomPos)
            put("overlayX", s.overlayX)
            put("overlayY", s.overlayY)
            put("overlayAutoFocusOnKeyboard", s.overlayAutoFocusOnKeyboard)
            put("postDictationFocus", s.postDictationFocus)
            put("imeAutoStart", s.imeAutoStart)
            put("imeAutoReturn", s.imeAutoReturn)
            put("volumeKeyShortcut", s.volumeKeyShortcut)
            put("themeMode", s.themeMode)
            put("lastLaunchInfo", s.lastLaunchInfo)
        }
        return JSONObject().apply {
            put("schemaVersion", 1)
            put("appVersion", appVersion)
            put("exportedAt", exportedAt)
            put("settings", settingsObj)
        }.toString(2)
    }

    fun parseSettingsFromJson(rawJson: String, base: AppSettings = AppSettings()): Result<Pair<AppSettings, Int>> {
        if (rawJson.isBlank()) {
            return Result.failure(IllegalArgumentException("Пустой файл настроек"))
        }
        return runCatching {
            val root = JSONObject(rawJson)
            if (root.has("schemaVersion")) {
                val ver = root.optInt("schemaVersion", -1)
                require(ver >= 1) { "Неподдерживаемая версия формата настроек: $ver" }
            }
            val obj = root.optJSONObject("settings") ?: root
            var count = 0
            var cur = base

            fun readString(key: String, apply: (String) -> Unit) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val v = obj.opt(key)
                    if (v is String) {
                        apply(v)
                        count++
                    }
                }
            }

            fun readBool(key: String, apply: (Boolean) -> Unit) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val v = obj.opt(key)
                    if (v is Boolean) {
                        apply(v)
                        count++
                    }
                }
            }

            fun readInt(key: String, apply: (Int) -> Unit) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val v = obj.opt(key)
                    if (v is Number) {
                        apply(v.toInt())
                        count++
                    }
                }
            }

            fun readLong(key: String, apply: (Long) -> Unit) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val v = obj.opt(key)
                    if (v is Number) {
                        apply(v.toLong())
                        count++
                    }
                }
            }

            fun readStringList(key: String, allowEmpty: Boolean, apply: (List<String>) -> Unit) {
                if (obj.has(key) && !obj.isNull(key)) {
                    val arr = obj.optJSONArray(key) ?: return
                    val list = buildList {
                        for (i in 0 until arr.length()) {
                            val item = arr.opt(i)
                            if (item is String) {
                                val trimmed = item.trim()
                                if (trimmed.isNotEmpty()) add(trimmed)
                            }
                        }
                    }
                    if (allowEmpty || list.isNotEmpty()) {
                        apply(list)
                        count++
                    }
                }
            }

            readString("apiKey") { cur = cur.copy(apiKey = it.trim()) }
            readStringList("apiKeysList", allowEmpty = true) { cur = cur.copy(apiKeysList = it) }
            readString("elevenLabsKey") { cur = cur.copy(elevenLabsKey = it.trim()) }
            readString("geminiModel") { if (it.isNotBlank()) cur = cur.copy(geminiModel = it.trim()) }
            readString("transcribeModel") { if (it.isNotBlank()) cur = cur.copy(transcribeModel = it.trim()) }
            readStringList("textModels", allowEmpty = false) { cur = cur.copy(textModels = it) }
            readStringList("transcribeModels", allowEmpty = false) { cur = cur.copy(transcribeModels = it) }
            readStringList("hints", allowEmpty = false) { cur = cur.copy(hints = it) }
            readBool("useAi") { cur = cur.copy(useAi = it) }
            readBool("recordTranscribe") { cur = cur.copy(recordTranscribe = it) }
            readBool("dopApi") { cur = cur.copy(dopApi = it) }
            readBool("detectHints") { cur = cur.copy(detectHints = it) }
            readBool("forceCursorEnd") { cur = cur.copy(forceCursorEnd = it) }
            readBool("autoStopOnSilence") { cur = cur.copy(autoStopOnSilence = it) }
            readInt("silenceMs") { cur = cur.copy(silenceMs = it.coerceIn(500, 10000)) }
            readInt("silenceThreshold") { cur = cur.copy(silenceThreshold = it.coerceIn(100, 32000)) }
            readBool("autoModelSwitch") { cur = cur.copy(autoModelSwitch = it) }
            readBool("enableTranslation") { cur = cur.copy(enableTranslation = it) }
            readBool("liveFastTranslate") { cur = cur.copy(liveFastTranslate = it) }
            readString("selectedLanguage") { if (it.isNotBlank()) cur = cur.copy(selectedLanguage = it.trim()) }
            readStringList("languagesOrder", allowEmpty = false) { cur = cur.copy(languagesOrder = it) }
            readBool("addEmojis") { cur = cur.copy(addEmojis = it) }
            readString("emojiMode") { if (it.isNotBlank()) cur = cur.copy(emojiMode = it) }
            readString("endSymbols") { cur = cur.copy(endSymbols = it) }
            readString("aiEndSymbols") { cur = cur.copy(aiEndSymbols = it) }
            readBool("chatMode") { cur = cur.copy(chatMode = it) }
            readBool("detailedAnswers") { cur = cur.copy(detailedAnswers = it) }
            readBool("focusMode") { cur = cur.copy(focusMode = it) }
            readBool("soundEnabled") { cur = cur.copy(soundEnabled = it) }
            readBool("vibrationEnabled") { cur = cur.copy(vibrationEnabled = it) }
            readInt("soundVolume") { cur = cur.copy(soundVolume = it.coerceIn(0, 100)) }
            readBool("autoSend") { cur = cur.copy(autoSend = it) }
            readBool("showServerErrors") { cur = cur.copy(showServerErrors = it) }
            readLong("timeoutMs") { cur = cur.copy(timeoutMs = it.coerceIn(5000L, 90000L)) }
            readBool("lowerCaseSend") { cur = cur.copy(lowerCaseSend = it) }
            readString("liveThinkingLevel") { if (it.isNotBlank()) cur = cur.copy(liveThinkingLevel = it) }
            readString("liveLangMode") { if (it.isNotBlank()) cur = cur.copy(liveLangMode = it) }
            readBool("voiceRecSource") { cur = cur.copy(voiceRecSource = it) }
            readBool("liveAecEnabled") { cur = cur.copy(liveAecEnabled = it) }
            readBool("liveRealtimeInsert") { cur = cur.copy(liveRealtimeInsert = it) }
            readString("liveMicGainMode") { if (it.isNotBlank()) cur = cur.copy(liveMicGainMode = it) }
            readBool("transcribeSmartMode") { cur = cur.copy(transcribeSmartMode = it) }
            readString("transcribeCustomVocab") { cur = cur.copy(transcribeCustomVocab = it) }
            readBool("elevenSmartEdit") { cur = cur.copy(elevenSmartEdit = it) }
            readString("tinyAsrLastLang") { if (it.isNotBlank()) cur = cur.copy(tinyAsrLastLang = it) }
            readString("lastAudioDir") { cur = cur.copy(lastAudioDir = it) }
            readString("overlayMode") { if (it.isNotBlank()) cur = cur.copy(overlayMode = it) }
            readString("overlayPosition") { if (it.isNotBlank()) cur = cur.copy(overlayPosition = it) }
            readBool("overlayCustomPos") { cur = cur.copy(overlayCustomPos = it) }
            readInt("overlayX") { cur = cur.copy(overlayX = it) }
            readInt("overlayY") { cur = cur.copy(overlayY = it) }
            readBool("overlayAutoFocusOnKeyboard") { cur = cur.copy(overlayAutoFocusOnKeyboard = it) }
            readString("postDictationFocus") { if (it.isNotBlank()) cur = cur.copy(postDictationFocus = it) }
            readBool("imeAutoStart") { cur = cur.copy(imeAutoStart = it) }
            readBool("imeAutoReturn") { cur = cur.copy(imeAutoReturn = it) }
            readBool("volumeKeyShortcut") { cur = cur.copy(volumeKeyShortcut = it) }
            readString("themeMode") { if (it.isNotBlank()) cur = cur.copy(themeMode = it.trim()) }
            readString("lastLaunchInfo") { cur = cur.copy(lastLaunchInfo = it) }

            require(count > 0) { "В файле не найдено настроек Диктовки TJ" }
            cur to count
        }
    }

    fun learnHint(pkg: String, viewId: String, rawText: String) {
        val norm = Defaults.normalizeHint(rawText)
        if (norm.isEmpty()) return
        val entry = "${pkg.trim()}|${viewId.trim()}|$norm"
        val current = prefs.getStringSet(KEY_LEARNED_HINTS, emptySet()).orEmpty().toMutableSet()
        if (current.contains(entry)) return
        if (current.size >= MAX_LEARNED_HINTS) {
            val it = current.iterator()
            while (current.size >= MAX_LEARNED_HINTS && it.hasNext()) {
                it.next()
                it.remove()
            }
        }
        current.add(entry)
        prefs.edit().putStringSet(KEY_LEARNED_HINTS, HashSet(current)).apply()
    }

    fun isLearnedHint(pkg: String, viewId: String, rawText: String): Boolean {
        val norm = Defaults.normalizeHint(rawText)
        if (norm.isEmpty()) return false
        val entry = "${pkg.trim()}|${viewId.trim()}|$norm"
        return prefs.getStringSet(KEY_LEARNED_HINTS, emptySet()).orEmpty().contains(entry)
    }

    fun resetAll() {
        prefs.edit().clear().apply()
        _settings.value = loadSettings()
        _diagReport.value = ""
        _diagShort.value = ""
    }

    fun saveDiagnostics(report: String, shortReport: String) {
        _diagReport.value = report
        _diagShort.value = shortReport
        prefs.edit()
            .putString("last_diag_report", report)
            .putString("last_diag_short", shortReport)
            .apply()
    }

    fun saveLaunchInfo(source: String, result: String) {
        val now = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "$now [$source] $result"
        _settings.value = _settings.value.copy(lastLaunchInfo = line)
        prefs.edit().putString("last_launch_info", line).apply()
    }

    private fun loadHistory(): List<HistoryItem> {
        val raw = prefs.getString("history_meta", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val path = o.optString("file")
                    if (path.isNotBlank() && File(path).exists()) {
                        add(
                            HistoryItem(
                                id = o.optString("id"),
                                filePath = path,
                                time = o.optString("time"),
                                durationSec = o.optString("sec"),
                                preview = o.optString("preview"),
                                model = o.optString("model"),
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun persistHistory(list: List<HistoryItem>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("file", item.filePath)
                    .put("time", item.time)
                    .put("sec", item.durationSec)
                    .put("preview", item.preview)
                    .put("model", item.model)
            )
        }
        prefs.edit().putString("history_meta", arr.toString()).apply()
        _history.value = list
    }

    fun addHistory(wavFile: File, durationMs: Long, previewText: String, model: String): HistoryItem {
        val id = System.currentTimeMillis().toString()
        val time = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date())
        val sec = String.format(Locale.US, "%.1f", durationMs / 1000.0)
        val trimmed = previewText.trim()
        val prev = when {
            trimmed.isEmpty() -> "[нет текста]"
            trimmed.length > 60 -> trimmed.take(60) + "..."
            else -> trimmed
        }
        val item = HistoryItem(id, wavFile.absolutePath, time, sec, prev, model)
        val updated = (listOf(item) + _history.value).toMutableList()
        while (updated.size > MAX_HISTORY) {
            val removed = updated.removeAt(updated.lastIndex)
            runCatching { File(removed.filePath).delete() }
        }
        persistHistory(updated)
        return item
    }

    fun deleteHistory(id: String) {
        val cur = _history.value
        val target = cur.find { it.id == id }
        if (target != null) runCatching { File(target.filePath).delete() }
        persistHistory(cur.filterNot { it.id == id })
    }

    fun clearHistory() {
        for (item in _history.value) runCatching { File(item.filePath).delete() }
        persistHistory(emptyList())
    }
}
