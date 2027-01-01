package com.umedjon.dictationtj

import com.umedjon.dictationtj.commands.VoiceCommandProcessor
import com.umedjon.dictationtj.data.AppSettings
import com.umedjon.dictationtj.data.AppThemeMode
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.EngineKind
import com.umedjon.dictationtj.data.PrefsStore
import com.umedjon.dictationtj.network.ElevenLabsClient
import com.umedjon.dictationtj.network.GeminiClient
import com.umedjon.dictationtj.service.DictationController
import com.umedjon.dictationtj.tinyasr.TinyAsrEngine
import com.umedjon.dictationtj.tinyasr.TinyAsrModels
import com.umedjon.dictationtj.util.AudioUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationCoreTest {
    @Test
    fun modelRoutingSeparatesAllThreeEngines() {
        assertTrue(Defaults.isTinyAsr("tinyasr-auto"))
        assertTrue(Defaults.isTinyAsr("tinyasr-tg"))
        assertTrue(Defaults.isTinyAsr("tinyasr-ru-en"))
        assertFalse(Defaults.isElevenLabs("tinyasr-auto"))
        assertFalse(Defaults.isTinyAsr("scribe_v3_live"))
        assertTrue(Defaults.isElevenLabs("scribe_v3_live"))
        assertFalse(Defaults.isElevenLabs("gemini-transcribe-live-1"))
        assertEquals(EngineKind.TINYASR, Defaults.engineOf("tinyasr-auto"))
        assertEquals(EngineKind.GEMINI_LIVE, Defaults.engineOf("gemini-4-live"))
        assertEquals(EngineKind.GEMINI_BATCH, Defaults.engineOf("gemini-3.5-flash"))
        assertEquals(EngineKind.ELEVENLABS_LIVE, Defaults.engineOf("scribe_v3_live"))
        assertEquals(EngineKind.ELEVENLABS_BATCH, Defaults.engineOf("elevenlabs-batch"))
    }

    @Test
    fun tinyAsrModesMatch() {
        assertEquals("auto", Defaults.tinyAsrMode("tinyasr-auto"))
        assertEquals("tg", Defaults.tinyAsrMode("tinyasr-tg"))
        assertEquals("ru-en", Defaults.tinyAsrMode("tinyasr-ru-en"))
    }

    @Test
    fun geminiLiveConfigMatchesModelRules() {
        val c1 = GeminiClient.resolveLiveConfig("gemini-3.8-live-extended-thinking", "AUTO")
        assertEquals("v1alpha", c1.apiVersion)
        assertEquals("LOW", c1.thinkingLevel)

        val c2 = GeminiClient.resolveLiveConfig("gemini-3.8-live", "HIGH")
        assertEquals("v1alpha", c2.apiVersion)
        assertEquals(null, c2.thinkingLevel)

        val c3 = GeminiClient.resolveLiveConfig("gemini-4-live", "MINIMAL")
        assertEquals("v1beta", c3.apiVersion)
        assertEquals("MINIMAL", c3.thinkingLevel)
    }

    @Test
    fun elevenLabsLangParamsAndFormat() {
        assertEquals("tg" to listOf("ru"), ElevenLabsClient.langParams("TG_RU"))
        assertEquals("" to emptyList<String>(), ElevenLabsClient.langParams("AUTO"))
        assertEquals("1 234 567", AudioUtils.formatIntSpaces(1_234_567L))

        val qsTgRu = ElevenLabsClient.buildRealtimeQuery("scribe_v3_live", "TG_RU", elevenSmartEdit = false)
        assertFalse(qsTgRu.contains("multilang_mode"))
        assertTrue(qsTgRu.contains("model_id=scribe_v3_live"))
        assertTrue(qsTgRu.contains("language_code=tg"))
        assertTrue(qsTgRu.contains("secondary_languages=ru"))

        val qsAuto = ElevenLabsClient.buildRealtimeQuery("scribe_v3_live", "AUTO", elevenSmartEdit = false)
        assertFalse(qsAuto.contains("multilang_mode"))
        assertFalse(qsAuto.contains("language_code="))
    }

    @Test
    fun geminiLiveEndWaitMsMatchesRules() {
        assertEquals(130L, GeminiClient.LIVE_FINAL_TAIL_MS)
        assertEquals(130L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = true, timeoutMs = 15_000L))
        assertEquals(130L, GeminiClient.computeLiveEndWaitMs("gemini-4-live", hasFinal = true, timeoutMs = 15_000L))
        assertEquals(10_000L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = false, timeoutMs = 5_000L))
        assertEquals(15_000L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = false, timeoutMs = 15_000L))
        assertEquals(25_000L, GeminiClient.computeLiveEndWaitMs("gemini-3.5-transcribe-live", hasFinal = false, timeoutMs = 60_000L))
        assertEquals(6_000L, GeminiClient.computeLiveEndWaitMs("gemini-4-live", hasFinal = false, timeoutMs = 5_000L))
        assertEquals(15_000L, GeminiClient.computeLiveEndWaitMs("gemini-4-live", hasFinal = false, timeoutMs = 30_000L))
        val withInterim = GeminiClient.computeLiveEndWaitMs(
            "gemini-transcribe-live-1",
            hasFinal = false,
            timeoutMs = 15_000L,
            hasInterim = true,
        )
        assertTrue(withInterim <= 6_000L)
        assertEquals(6_000L, withInterim)
        assertEquals(4_500L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = false, timeoutMs = 2_000L, hasInterim = true))
        assertEquals(5_000L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = false, timeoutMs = 5_000L, hasInterim = true))
        assertEquals(130L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = true, timeoutMs = 15_000L, hasInterim = true))

        // SMART mode with interim extends timeout so long phrases don't get cut off at 5s
        val smartWait = GeminiClient.computeLiveEndWaitMs(
            "gemini-transcribe-live-1",
            hasFinal = false,
            timeoutMs = 5_000L,
            hasInterim = true,
            isSmartMode = true,
        )
        assertTrue(smartWait >= 10_000L)
        assertEquals(10_000L, smartWait)
        assertEquals(
            18_000L,
            GeminiClient.computeLiveEndWaitMs(
                "gemini-transcribe-live-1",
                hasFinal = false,
                timeoutMs = 30_000L,
                hasInterim = true,
                isSmartMode = true,
            ),
        )
        assertEquals(
            130L,
            GeminiClient.computeLiveEndWaitMs(
                "gemini-transcribe-live-1",
                hasFinal = true,
                timeoutMs = 5_000L,
                hasInterim = true,
                isSmartMode = true,
            ),
        )

        // Replay of long recordings scales wait time with audio duration up to 60s
        val replayLong = GeminiClient.computeLiveEndWaitMs(
            "gemini-transcribe-live-1",
            hasFinal = false,
            timeoutMs = 5_000L,
            audioDurationMs = 52_000L,
            isReplay = true,
        )
        assertTrue(replayLong in 34_000L..60_000L)
        assertEquals(
            12_000L,
            GeminiClient.computeLiveEndWaitMs(
                "gemini-transcribe-live-1",
                hasFinal = false,
                timeoutMs = 5_000L,
                audioDurationMs = 4_000L,
                isReplay = true,
            ),
        )
        assertEquals(
            60_000L,
            GeminiClient.computeLiveEndWaitMs(
                "gemini-transcribe-live-1",
                hasFinal = false,
                timeoutMs = 5_000L,
                audioDurationMs = 150_000L,
                isReplay = true,
            ),
        )
        assertEquals(
            130L,
            GeminiClient.computeLiveEndWaitMs(
                "gemini-transcribe-live-1",
                hasFinal = true,
                timeoutMs = 5_000L,
                audioDurationMs = 52_000L,
                isReplay = true,
            ),
        )
    }

    @Test
    fun transientErrorsAndFallbackModel() {
        assertTrue(DictationController.isTransientServerError("closed:1011:Internal error encountered"))
        assertTrue(DictationController.isTransientServerError("This model is currently experiencing HIGH DEMAND"))
        assertTrue(DictationController.isTransientServerError("server:overloaded"))
        assertTrue(DictationController.isTransientServerError("HTTP 503 UNAVAILABLE"))
        assertTrue(DictationController.isTransientServerError("server:internal error"))
        assertFalse(DictationController.isTransientServerError("HTTP 401 API key invalid"))
        assertFalse(DictationController.isTransientServerError("wserror:timeout"))

        assertEquals("gemini-3.5-transcribe-live", DictationController.pickFallbackLiveModel("gemini-transcribe-live-1"))
        assertEquals("gemini-4-live", DictationController.pickFallbackLiveModel("gemini-3.5-transcribe-live"))
        assertEquals(null, DictationController.pickFallbackLiveModel("gemini-4-live"))
        assertEquals(null, DictationController.pickFallbackLiveModel("tinyasr-auto"))
    }

    @Test
    fun voiceCommandsMatchBeforeHistory() {
        assertEquals(VoiceCommandProcessor.Action.OpenHistory, VoiceCommandProcessor.match("последний"))
        assertEquals(VoiceCommandProcessor.Action.OpenHistory, VoiceCommandProcessor.match("Последние."))
        assertEquals(VoiceCommandProcessor.Action.CheckBalance, VoiceCommandProcessor.match("баланс"))
        assertEquals(VoiceCommandProcessor.Action.OpenSettings, VoiceCommandProcessor.match("настройки"))
        assertEquals(null, VoiceCommandProcessor.match("Привет, как у тебя дела сегодня"))
    }

    @Test
    fun expandedHintsAndCaseInsensitiveMatching() {
        assertTrue(Defaults.HINTS.contains("Сообщение"))
        assertTrue(Defaults.HINTS.contains("Спросить Gemini"))
        assertTrue(Defaults.HINTS.contains("Паём нависед"))
        assertTrue(Defaults.HINTS.contains("Ask Gemini"))
        assertTrue(Defaults.HINTS.contains("Ответить..."))
        assertTrue(Defaults.isHintText("  ответить…  ", Defaults.HINTS))
        assertTrue(Defaults.isHintText("ОТВЕТИТЬ...", Defaults.HINTS))
        assertTrue(Defaults.isHintText("сообщение", Defaults.HINTS))
        assertTrue(Defaults.isHintText("ask gemini", Defaults.HINTS))
        assertTrue(Defaults.isHintText("паём", Defaults.HINTS))
        assertFalse(Defaults.isHintText("Привет, как дела?", Defaults.HINTS))
        assertFalse(Defaults.isHintText("   ", Defaults.HINTS))

        val custom = listOf("Сообщение", "Моя подсказка")
        val merged = Defaults.mergeMissingHints(custom)
        assertEquals(1, merged.count { it.equals("Сообщение", ignoreCase = true) })
        assertTrue(merged.contains("Моя подсказка"))
        assertTrue(merged.contains("Паём нависед"))
        assertTrue(merged.contains("Search"))
    }

    @Test
    fun allTinyAsrModelsHaveBundledAssets() {
        assertEquals(5, TinyAsrModels.SPECS.size)
        for (spec in TinyAsrModels.SPECS) {
            assertFalse("Missing bundledAsset for ${spec.plainName}", spec.bundledAsset.isNullOrBlank())
        }
        val tg = TinyAsrModels.SPECS.first { it.plainName == "tg.tzf" }
        val ruEn = TinyAsrModels.SPECS.first { it.plainName == "en-ru-uk.tzf" }
        assertEquals("tinyasr/tg.tzf.gzip", tg.bundledAsset)
        assertEquals("tinyasr/en-ru-uk.tzf.gzip", ruEn.bundledAsset)
    }

    @Test
    fun detectHintsDefaultsToTrue() {
        assertTrue(AppSettings().detectHints)
    }

    @Test
    fun settingsBackupJsonRoundTripPreservesAllKeyFields() {
        val original = AppSettings(
            apiKey = "gem-key-primary",
            apiKeysList = listOf("gem-key-primary", "gem-key-backup"),
            elevenLabsKey = "sk_test_123456",
            geminiModel = "gemini-3.5-flash",
            transcribeModel = "scribe_v3_live",
            liveFastTranslate = true,
            hints = listOf("Сообщение", "Моя особая подсказка"),
            detectHints = false,
            transcribeCustomVocab = "Хуҷанд, Душанбе, Jieshuo",
            overlayAutoFocusOnKeyboard = true,
            postDictationFocus = "button",
            autoSend = true,
            soundVolume = 60,
            timeoutMs = 30_000L,
            liveLangMode = "TG_RU_EN",
            transcribeSmartMode = false,
            elevenSmartEdit = false,
        )
        val json = PrefsStore.exportSettingsToJson(original, appVersion = "1.0.9", exportedAt = "2026-12-29T00:00:00+0500")
        val res = PrefsStore.parseSettingsFromJson(json, base = AppSettings())
        assertTrue(res.isSuccess)
        val (restored, count) = res.getOrThrow()
        assertTrue(count >= 40)
        assertEquals(original.apiKey, restored.apiKey)
        assertEquals(original.apiKeysList, restored.apiKeysList)
        assertEquals(original.elevenLabsKey, restored.elevenLabsKey)
        assertEquals(original.hints, restored.hints)
        assertEquals(original.detectHints, restored.detectHints)
        assertEquals(original.transcribeCustomVocab, restored.transcribeCustomVocab)
        assertEquals(original.overlayAutoFocusOnKeyboard, restored.overlayAutoFocusOnKeyboard)
        assertEquals(original.postDictationFocus, restored.postDictationFocus)
        assertEquals(original.autoSend, restored.autoSend)
        assertEquals(original.soundVolume, restored.soundVolume)
        assertEquals(original.timeoutMs, restored.timeoutMs)
        assertEquals(original.liveLangMode, restored.liveLangMode)
        assertEquals(original.transcribeSmartMode, restored.transcribeSmartMode)
        assertEquals(original.elevenSmartEdit, restored.elevenSmartEdit)
        assertEquals(original.liveFastTranslate, restored.liveFastTranslate)
        assertEquals(original.themeMode, restored.themeMode)
    }

    @Test
    fun themeModeDefaultsToDarkAndRoundTripsInJson() {
        assertEquals("dark", AppSettings().themeMode)
        assertEquals(listOf("dark", "system", "light"), AppThemeMode.entries.map { it.value })

        for (mode in AppThemeMode.entries) {
            val json = PrefsStore.exportSettingsToJson(
                AppSettings(themeMode = mode.value),
                appVersion = "1.0.11",
                exportedAt = "2026-12-29T00:00:00+0500",
            )
            val (restored, _) = PrefsStore.parseSettingsFromJson(json, base = AppSettings()).getOrThrow()
            assertEquals(mode.value, restored.themeMode)
        }
    }

    @Test
    fun transcribeAndTextModelsListsMatchV17Spec() {
        val expectedText = listOf(
            "gemini-3.1-flash-lite",
            "gemini-3.5-flash-lite",
            "gemini-3.5-flash",
            "gemini-3.6-flash",
            "gemini-3.7-flash",
        )
        assertEquals(5, Defaults.TEXT_MODELS.size)
        assertEquals(expectedText, Defaults.TEXT_MODELS)
        assertEquals("gemini-3.1-flash-lite", AppSettings().geminiModel)

        val expectedTranscribe = listOf(
            "gemini-4-live",
            "gemini-3.1-flash-lite",
            "gemini-3.5-flash-lite",
            "gemini-3.5-flash",
            "gemini-3.6-flash",
            "gemini-3.7-flash",
            "gemini-3.5-transcribe-live",
            "gemini-3.8-live",
            "gemini-3.8-live-extended-thinking",
            "gemini-transcribe-live-1",
            "scribe_v3_live",
            "gemini-live-1",
            "tinyasr-auto",
            "tinyasr-tg",
            "tinyasr-ru-en",
        )
        assertEquals(15, Defaults.TRANSCRIBE_MODELS.size)
        assertEquals(expectedTranscribe, Defaults.TRANSCRIBE_MODELS)
        assertEquals("tinyasr-auto", AppSettings().transcribeModel)
        assertFalse(AppSettings().liveFastTranslate)

        assertEquals(EngineKind.TINYASR, Defaults.engineOf("tinyasr-auto"))
        assertEquals(EngineKind.ELEVENLABS_LIVE, Defaults.engineOf("scribe_v3_live"))
        assertEquals(EngineKind.GEMINI_BATCH, Defaults.engineOf("gemini-3.6-flash"))
        assertEquals(EngineKind.GEMINI_BATCH, Defaults.engineOf("gemini-3.7-flash"))
        assertEquals(EngineKind.GEMINI_LIVE, Defaults.engineOf("gemini-live-1"))
        assertEquals(EngineKind.GEMINI_LIVE, Defaults.engineOf("gemini-3.8-live"))
        assertEquals(EngineKind.GEMINI_LIVE, Defaults.engineOf("gemini-3.8-live-extended-thinking"))

        val live1 = GeminiClient.resolveLiveConfig("gemini-live-1", "AUTO")
        assertEquals("v1beta", live1.apiVersion)
        assertEquals("AUDIO", live1.modality)
        assertEquals(null, live1.thinkingLevel)

        val transLive1 = GeminiClient.resolveLiveConfig("gemini-transcribe-live-1", "HIGH")
        assertEquals("v1beta", transLive1.apiVersion)
        assertEquals("TEXT", transLive1.modality)
        assertEquals(null, transLive1.thinkingLevel)

        val g38 = GeminiClient.resolveLiveConfig("gemini-3.8-live", "HIGH")
        assertEquals("v1alpha", g38.apiVersion)
        assertEquals("AUDIO", g38.modality)
        assertEquals(null, g38.thinkingLevel)

        val g38Ext = GeminiClient.resolveLiveConfig("gemini-3.8-live-extended-thinking", "MEDIUM")
        assertEquals("v1alpha", g38Ext.apiVersion)
        assertEquals("AUDIO", g38Ext.modality)
        assertEquals("MEDIUM", g38Ext.thinkingLevel)
    }

    @Test
    fun formatLiveErrorProducesReadableMessages() {
        val jsonErr = """server:{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded"}"""
        assertEquals("код 429, RESOURCE_EXHAUSTED, Quota exceeded", DictationController.formatLiveError(jsonErr))

        val elevenErr = "server:rate_limited:Too many requests"
        val elevenFmt = DictationController.formatLiveError(elevenErr)
        assertFalse(elevenFmt.startsWith("server:"))
        assertTrue(elevenFmt.contains("rate_limited"))
        assertTrue(elevenFmt.contains("Too many requests"))

        assertEquals(
            "соединение закрыто сервером: 1011:Internal error",
            DictationController.formatLiveError("closed:1011:Internal error"),
        )
        assertEquals("connection reset", DictationController.formatLiveError("wserror:connection reset"))
        assertEquals("bad token", DictationController.formatLiveError("token:bad token"))
    }

    @Test
    fun detectAudioMimeHandlesSupportedFormats() {
        assertEquals("audio/wav", GeminiClient.detectAudioMime("rec_1.wav"))
        assertEquals("audio/mp3", GeminiClient.detectAudioMime("track.MP3"))
        assertEquals("audio/m4a", GeminiClient.detectAudioMime("voice.m4a"))
        assertEquals("audio/ogg", GeminiClient.detectAudioMime("note.ogg"))
        assertEquals("audio/aac", GeminiClient.detectAudioMime("clip.aac"))
        assertEquals("audio/flac", GeminiClient.detectAudioMime("lossless.flac"))
        assertEquals("audio/webm", GeminiClient.detectAudioMime("stream.webm"))
        assertEquals("audio/opus", GeminiClient.detectAudioMime("tg.opus"))
        assertEquals("audio/ogg", GeminiClient.detectAudioMime("unknown.bin"))
    }

    @Test
    fun liveTranslateLangCodeMapsSupportedAndExcludesTajik() {
        assertEquals("ru", GeminiClient.liveTranslateLangCode("русский"))
        assertEquals("en", GeminiClient.liveTranslateLangCode("Английский"))
        assertEquals("fa", GeminiClient.liveTranslateLangCode("персидский"))
        assertEquals("zh-Hans", GeminiClient.liveTranslateLangCode("китайский упрощённый"))
        assertEquals("zh-Hant", GeminiClient.liveTranslateLangCode("китайский традиционный"))
        assertEquals("pt-PT", GeminiClient.liveTranslateLangCode("португальский"))
        assertEquals(null, GeminiClient.liveTranslateLangCode("таджикский"))
        assertEquals(null, GeminiClient.liveTranslateLangCode("Таджикский"))
    }

    @Test
    fun mergeMissingItemsPreservesOrderAndDeduplicatesCaseInsensitive() {
        val existing = listOf("custom-model", "Gemini-Live-1", "tinyasr-auto")
        val merged = Defaults.mergeMissingItems(existing, Defaults.TRANSCRIBE_MODELS)
        assertEquals("custom-model", merged[0])
        assertEquals("Gemini-Live-1", merged[1])
        assertEquals("tinyasr-auto", merged[2])
        assertEquals(1, merged.count { it.equals("gemini-live-1", ignoreCase = true) })
        assertEquals(1, merged.count { it.equals("tinyasr-auto", ignoreCase = true) })
        assertEquals(16, merged.size)
        assertTrue(merged.contains("gemini-3.7-flash"))
        assertTrue(merged.contains("gemini-3.6-flash"))
    }

    @Test
    fun tinyAsrMapsPersianToTajik() {
        assertEquals("tg", TinyAsrEngine.mapDetectedLang("fa"))
        assertEquals("tg", TinyAsrEngine.mapDetectedLang("tg"))
        assertEquals("ru", TinyAsrEngine.mapDetectedLang("ru"))
        assertEquals("en", TinyAsrEngine.mapDetectedLang("en"))
        assertEquals("", TinyAsrEngine.mapDetectedLang(""))
    }

    @Test
    fun tinyAsrShouldSwitchLangMatchesThresholds() {
        assertEquals(0.005f, TinyAsrEngine.LID_FINAL_MIN_PROB)
        assertTrue(TinyAsrEngine.shouldSwitchLang(prob = 0.02f, isFinal = true, step = 0))
        assertTrue(TinyAsrEngine.shouldSwitchLang(prob = 0.005f, isFinal = true, step = 0))
        assertFalse(TinyAsrEngine.shouldSwitchLang(prob = 0.001f, isFinal = true, step = 0))
        assertFalse(TinyAsrEngine.shouldSwitchLang(prob = 0.0049f, isFinal = true, step = 3))

        assertTrue(TinyAsrEngine.shouldSwitchLang(prob = 0.30f, isFinal = false, step = 0))
        assertFalse(TinyAsrEngine.shouldSwitchLang(prob = 0.29f, isFinal = false, step = 0))
        assertTrue(TinyAsrEngine.shouldSwitchLang(prob = 0.22f, isFinal = false, step = 1))
        assertFalse(TinyAsrEngine.shouldSwitchLang(prob = 0.21f, isFinal = false, step = 1))
        assertTrue(TinyAsrEngine.shouldSwitchLang(prob = 0.16f, isFinal = false, step = 2))
        assertFalse(TinyAsrEngine.shouldSwitchLang(prob = 0.15f, isFinal = false, step = 2))
        assertTrue(TinyAsrEngine.shouldSwitchLang(prob = 0.12f, isFinal = false, step = 3))
        assertFalse(TinyAsrEngine.shouldSwitchLang(prob = 0.11f, isFinal = false, step = 3))
        assertTrue(TinyAsrEngine.shouldSwitchLang(prob = 0.12f, isFinal = false, step = 99))
    }

    @Test
    fun tinyAsrLidCandidatesMatchesLiveLangMode() {
        assertEquals("ru", TinyAsrEngine.lidCandidates("auto", "RU"))
        assertEquals("tg,fa", TinyAsrEngine.lidCandidates("auto", "TG"))
        assertEquals("tg,fa,ru", TinyAsrEngine.lidCandidates("auto", "TG_RU"))
        assertEquals("tg,fa,ru,en", TinyAsrEngine.lidCandidates("auto", "TG_RU_EN"))
        assertEquals("tg,fa,ru,en", TinyAsrEngine.lidCandidates("auto", "AUTO"))
        assertEquals("ru,en", TinyAsrEngine.lidCandidates("ru-en", "TG_RU"))
        assertEquals("ru,en", TinyAsrEngine.lidCandidates("ru-en", "TG_RU_EN"))
    }

    @Test
    fun settingsBackupRejectsInvalidOrEmptyJson() {
        assertTrue(PrefsStore.parseSettingsFromJson("").isFailure)
        assertTrue(PrefsStore.parseSettingsFromJson("{not valid json").isFailure)
        assertTrue(PrefsStore.parseSettingsFromJson("""{"unrelated": 123}""").isFailure)
        assertTrue(PrefsStore.parseSettingsFromJson("""{"schemaVersion": 0, "settings": {"apiKey": "x"}}""").isFailure)
    }

    @Test
    fun explicitSettingsIntentHelperDetectsOnlySettingsLaunches() {
        assertFalse(MainActivity.isExplicitSettingsIntentFlags(action = null))
        assertFalse(MainActivity.isExplicitSettingsIntentFlags(action = "android.intent.action.MAIN"))
        assertTrue(MainActivity.isExplicitSettingsIntentFlags(action = null, openSettingsExtra = true))
        assertTrue(MainActivity.isExplicitSettingsIntentFlags(action = MainActivity.ACTION_OPEN_SETTINGS))
        assertTrue(MainActivity.isExplicitSettingsIntentFlags(action = "android.intent.action.MAIN", hasTabExtra = true))
        assertTrue(MainActivity.isExplicitSettingsIntentFlags(action = null, showCommandsExtra = true))
        assertTrue(MainActivity.isExplicitSettingsIntentFlags(action = null, pickAudioExtra = true))
    }

    @Test
    fun needsLeadingSpaceHandlesBoundaries() {
        assertTrue(Defaults.needsLeadingSpace("Привет", "мир"))
        assertTrue(Defaults.needsLeadingSpace("123", "abc"))
        assertTrue(Defaults.needsLeadingSpace("Привет.", "Как"))
        assertFalse(Defaults.needsLeadingSpace("Привет ", "мир"))
        assertFalse(Defaults.needsLeadingSpace("Привет\n", "мир"))
        assertFalse(Defaults.needsLeadingSpace("Привет", ", мир"))
        assertFalse(Defaults.needsLeadingSpace("Привет", "."))
        assertFalse(Defaults.needsLeadingSpace("Привет", "!"))
        assertFalse(Defaults.needsLeadingSpace("Привет", "?"))
        assertFalse(Defaults.needsLeadingSpace("Привет", ";"))
        assertFalse(Defaults.needsLeadingSpace("Привет", ":"))
        assertFalse(Defaults.needsLeadingSpace("Привет", ")"))
        assertFalse(Defaults.needsLeadingSpace("Привет", " мир"))
        assertFalse(Defaults.needsLeadingSpace("", "мир"))
        assertFalse(Defaults.needsLeadingSpace("Привет", ""))
    }

    @Test
    fun normalizeHintStripsBidiMarkers() {
        assertEquals("сообщение", Defaults.normalizeHint("\u200EСообщение\u200F"))
        assertEquals("паём", Defaults.normalizeHint("\u202AПаём…\u202C"))
        assertEquals("message", Defaults.normalizeHint("\u2066Message...\u2069"))
    }

    @Test
    fun cleanAiTextStripsThinkBlocksAndOuterQuotes() {
        assertEquals("Привет, мир!", Defaults.cleanAiText("<think>\nразмышления\n</think>\n«Привет, мир!»"))
        assertEquals("Чистый текст", Defaults.cleanAiText("  <THINK>step 1</THINK>  \"Чистый текст\"  "))
        assertEquals("Hello", Defaults.cleanAiText("“Hello”"))
        assertEquals("Без кавычек", Defaults.cleanAiText("  Без кавычек  "))
    }

    @Test
    fun cleanTranscriptNoiseTagsRemovesBracketsAndCollapsesSpaces() {
        assertEquals("Привет мир", Defaults.cleanTranscriptNoiseTags("[laughter] Привет   [музыка] мир [шум]"))
        assertEquals("Салом, чӣ хел?", Defaults.cleanTranscriptNoiseTags("[music] Салом, [applause] чӣ хел?"))
        assertEquals("Первая строка\nВторая строка", Defaults.cleanTranscriptNoiseTags("[intro] Первая строка\n  [pause] Вторая строка"))
    }
}
