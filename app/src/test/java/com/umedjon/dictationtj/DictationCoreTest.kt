package com.umedjon.dictationtj

import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.EngineKind
import com.umedjon.dictationtj.network.ElevenLabsClient
import com.umedjon.dictationtj.network.GeminiClient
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
}
