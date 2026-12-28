package com.umedjon.dictationtj

import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.EngineKind
import com.umedjon.dictationtj.network.ElevenLabsClient
import com.umedjon.dictationtj.network.GeminiClient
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
        assertEquals(EngineKind.GEMINI_BATCH, Defaults.engineOf("gemini-2.5-flash"))
        assertEquals(EngineKind.ELEVENLABS_LIVE, Defaults.engineOf("scribe_v3_live"))
        assertEquals(EngineKind.ELEVENLABS_BATCH, Defaults.engineOf("scribe_v3"))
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
    }

    @Test
    fun geminiLiveEndWaitMsMatchesRules() {
        assertEquals(450L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = true, timeoutMs = 15_000L))
        assertEquals(450L, GeminiClient.computeLiveEndWaitMs("gemini-4-live", hasFinal = true, timeoutMs = 15_000L))
        assertEquals(10_000L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = false, timeoutMs = 5_000L))
        assertEquals(15_000L, GeminiClient.computeLiveEndWaitMs("gemini-transcribe-live-1", hasFinal = false, timeoutMs = 15_000L))
        assertEquals(25_000L, GeminiClient.computeLiveEndWaitMs("gemini-3.5-transcribe-live", hasFinal = false, timeoutMs = 60_000L))
        assertEquals(6_000L, GeminiClient.computeLiveEndWaitMs("gemini-4-live", hasFinal = false, timeoutMs = 5_000L))
        assertEquals(15_000L, GeminiClient.computeLiveEndWaitMs("gemini-4-live", hasFinal = false, timeoutMs = 30_000L))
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
}
