package com.umedjon.dictationtj.tinyasr

import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.data.PrefsStore
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

data class TinyAsrResult(
    val text: String,
    val mode: String,
    val activeLang: String,
    val detectedLang: String,
    val detectedProb: Float,
    val switchedLang: String,
    val modelLoadMs: Long,
    val lidMs: Long,
    val replayMs: Long,
    val sessionFinishMs: Long,
    val finishMs: Long,
    val partialCount: Int,
    val commitCount: Int,
    val threads: Int,
    val wasmOrNativeVersion: Int,
    val firstEvents: String,
    val error: String = "",
)

object TinyAsrEngine {
    const val LID_FINAL_MIN_PROB = 0.005f
    val LID_STREAMING_CHECKS = listOf(
        1.0 to 0.30f,
        2.0 to 0.22f,
        3.5 to 0.16f,
        6.0 to 0.12f,
    )

    private val lock = Any()
    private var mTg = 0L
    private var mEnRu = 0L
    private var lidHandle = 0L
    private var activeThreads = 1
    private var lastLoadMs = 0L

    private var sessionHandle = 0L
    private var curMode = "auto"
    private var curLiveLangMode = ""
    private var curLang = "tg"
    private var curModelKey = "tg"
    private var detectedLang = ""
    private var detectedProb = 0f
    private var lidConfirmed = false
    private var lidStep = 0
    private var voicedSamples = 0L
    private var totalSamples = 0L
    private var recBuffer = mutableListOf<FloatArray>()
    private val committedWords = mutableListOf<JSONObject>()
    private var openWords = listOf<JSONObject>()
    private var tailWords = listOf<JSONObject>()
    private var partialCount = 0
    private var commitCount = 0
    private var lidMs = 0L
    private var replayMs = 0L
    private var sessionFinishMs = 0L
    private var switchedLang = ""
    private val firstEvents = mutableListOf<String>()

    fun ensureLoaded(mode: String): Long = synchronized(lock) {
        if (!TinyAsrNative.loaded) error("Нативная библиотека libtinyasr_jni.so не загружена (${TinyAsrNative.loadError})")
        val needTg = mode == "tg" || mode == "auto"
        val needEnRu = mode == "ru-en" || mode == "auto"
        val needLid = mode == "auto"
        val optLid = mode == "ru-en"
        val already = (!needTg || mTg != 0L) && (!needEnRu || mEnRu != 0L) && (!needLid || lidHandle != 0L)
        if (already) return lastLoadMs

        val t0 = System.currentTimeMillis()
        val vadPath = TinyAsrModels.fileOf("silero_vad.onnx").absolutePath
        val paraFile = TinyAsrModels.fileOf("tinypar.tpar")
        val paraPath = if (paraFile.exists()) paraFile.absolutePath else ""
        activeThreads = TinyAsrNative.bigCoreCount()

        if ((needLid || optLid) && lidHandle == 0L && TinyAsrModels.isReady("tinylid.bin")) {
            lidHandle = TinyAsrNative.loadLid(
                TinyAsrModels.fileOf("tinylid.bin").absolutePath,
                vadPath,
                activeThreads,
            )
        }
        if (needTg && mTg == 0L) {
            mTg = TinyAsrNative.loadModel(
                TinyAsrModels.fileOf("tg.tzf").absolutePath,
                vadPath,
                paraPath,
                activeThreads,
            )
        }
        if (needEnRu && mEnRu == 0L) {
            mEnRu = TinyAsrNative.loadModel(
                TinyAsrModels.fileOf("en-ru-uk.tzf").absolutePath,
                vadPath,
                paraPath,
                activeThreads,
            )
        }
        lastLoadMs = System.currentTimeMillis() - t0
        return lastLoadMs
    }

    fun startSession(modelName: String, liveLangMode: String, lastDetectedLang: String) = synchronized(lock) {
        freeSessionLocked()
        curMode = Defaults.tinyAsrMode(modelName)
        curLiveLangMode = liveLangMode
        ensureLoaded(curMode)

        committedWords.clear()
        openWords = emptyList()
        tailWords = emptyList()
        recBuffer.clear()
        voicedSamples = 0L
        totalSamples = 0L
        detectedLang = ""
        detectedProb = 0f
        lidConfirmed = false
        lidStep = 0
        partialCount = 0
        commitCount = 0
        lidMs = 0L
        replayMs = 0L
        sessionFinishMs = 0L
        switchedLang = ""
        firstEvents.clear()

        val initLang = when (curMode) {
            "tg" -> { lidConfirmed = true; "tg" }
            "ru-en" -> {
                if (liveLangMode == "RU") { lidConfirmed = true; "ru" } else "ru"
            }
            else -> when {
                liveLangMode == "RU" -> "ru"
                liveLangMode == "TG" -> "tg"
                lastDetectedLang in listOf("tg", "ru", "en") -> lastDetectedLang
                else -> "tg"
            }
        }
        curLang = initLang
        curModelKey = if (initLang == "tg") "tg" else "enru"
        val modelPtr = if (curModelKey == "tg") mTg else mEnRu
        sessionHandle = TinyAsrNative.createSession(modelPtr, curLang, beam = 1, lowCpu = true)
    }

    /** Push PCM float chunk and return (committed, partial) preview strings. */
    fun pushChunk(pcm: FloatArray): Pair<String, String> = synchronized(lock) {
        if (sessionHandle == 0L || pcm.isEmpty()) return currentCommitted() to currentPartial()
        totalSamples += pcm.size
        voicedSamples += estimateVoiced(pcm)
        if ((curMode == "auto" || curMode == "ru-en") && !lidConfirmed && totalSamples <= 35L * 16_000L) {
            recBuffer.add(pcm.copyOf())
        }
        val evJson = TinyAsrNative.pushSession(sessionHandle, pcm)
        applyEvents(evJson)
        maybeRunLid(isFinal = false)
        return currentCommitted() to currentPartial()
    }

    fun finishSession(): TinyAsrResult = synchronized(lock) {
        val t0 = System.currentTimeMillis()
        var err = ""
        try {
            if (sessionHandle != 0L) {
                val finishedByFile = maybeRunLid(isFinal = true)
                if (!finishedByFile && sessionHandle != 0L) {
                    val tSF = System.currentTimeMillis()
                    val evJson = TinyAsrNative.finishSession(sessionHandle)
                    applyEvents(evJson)
                    freeSessionLocked()
                    sessionFinishMs = System.currentTimeMillis() - tSF
                }
            }
        } catch (e: Throwable) {
            err = e.message ?: e::class.java.simpleName
            freeSessionLocked()
        }
        recBuffer.clear()
        val finishMs = System.currentTimeMillis() - t0
        if (detectedLang in listOf("tg", "ru", "en") && detectedProb >= LID_FINAL_MIN_PROB) {
            PrefsStore.update { it.copy(tinyAsrLastLang = detectedLang) }
        }
        return TinyAsrResult(
            text = currentCommitted().trim(),
            mode = curMode,
            activeLang = curLang,
            detectedLang = detectedLang,
            detectedProb = detectedProb,
            switchedLang = switchedLang,
            modelLoadMs = lastLoadMs,
            lidMs = lidMs,
            replayMs = replayMs,
            sessionFinishMs = sessionFinishMs,
            finishMs = finishMs,
            partialCount = partialCount,
            commitCount = commitCount,
            threads = activeThreads,
            wasmOrNativeVersion = if (TinyAsrNative.loaded) TinyAsrNative.version() else 0,
            firstEvents = firstEvents.joinToString(" || "),
            error = err,
        )
    }

    /** Fast offline full-file transcription using tinyasr_file_* (no streaming overhead). */
    fun transcribeAudio(modelName: String, liveLangMode: String, pcm: FloatArray): TinyAsrResult = synchronized(lock) {
        val mode = Defaults.tinyAsrMode(modelName)
        val loadMs = ensureLoaded(mode)
        val t0 = System.currentTimeMillis()
        var detLang = ""
        var detProb = 0f
        var lMs = 0L
        val lang = when (mode) {
            "tg" -> "tg"
            "ru-en" -> {
                if (liveLangMode == "RU" || lidHandle == 0L || pcm.size < 8_000) "ru"
                else {
                    val tl = System.currentTimeMillis()
                    val res = runCatching {
                        JSONObject(
                            TinyAsrNative.detectLanguage(
                                lidHandle,
                                pcm.takeCap(30 * 16_000),
                                lidCandidates(mode, liveLangMode),
                            )
                        )
                    }.getOrNull()
                    lMs = System.currentTimeMillis() - tl
                    if (res != null && res.optBoolean("ok")) {
                        detLang = res.optString("lang")
                        detProb = res.optDouble("p", 0.0).toFloat()
                        detLang.ifBlank { "ru" }
                    } else "ru"
                }
            }
            else -> {
                val tl = System.currentTimeMillis()
                val res = if (lidHandle != 0L && pcm.size >= 8_000) {
                    runCatching {
                        JSONObject(
                            TinyAsrNative.detectLanguage(
                                lidHandle,
                                pcm.takeCap(30 * 16_000),
                                lidCandidates(mode, liveLangMode),
                            )
                        )
                    }.getOrNull()
                } else null
                lMs = System.currentTimeMillis() - tl
                if (res != null && res.optBoolean("ok")) {
                    detLang = mapDetectedLang(res.optString("lang"))
                    detProb = res.optDouble("p", 0.0).toFloat()
                    detLang.ifBlank { PrefsStore.settings.value.tinyAsrLastLang }
                } else PrefsStore.settings.value.tinyAsrLastLang
            }
        }
        val ptr = if (lang == "tg") mTg else mEnRu
        val wordsJson = TinyAsrNative.transcribeFile(ptr, lang, pcm, beam = 1)
        val words = parseWords(runCatching { JSONArray(wordsJson) }.getOrNull())
        val text = joinWords(words).trim()
        val finMs = System.currentTimeMillis() - t0
        if (detLang in listOf("tg", "ru", "en") && detProb >= LID_FINAL_MIN_PROB) {
            PrefsStore.update { it.copy(tinyAsrLastLang = detLang) }
        }
        return TinyAsrResult(
            text = text,
            mode = mode,
            activeLang = lang,
            detectedLang = detLang,
            detectedProb = detProb,
            switchedLang = "",
            modelLoadMs = loadMs,
            lidMs = lMs,
            replayMs = 0L,
            sessionFinishMs = finMs - lMs,
            finishMs = finMs,
            partialCount = 0,
            commitCount = 1,
            threads = activeThreads,
            wasmOrNativeVersion = if (TinyAsrNative.loaded) TinyAsrNative.version() else 0,
            firstEvents = wordsJson.take(180),
        )
    }

    fun unloadAll() = synchronized(lock) {
        freeSessionLocked()
        if (mTg != 0L) { TinyAsrNative.freeModel(mTg); mTg = 0L }
        if (mEnRu != 0L) { TinyAsrNative.freeModel(mEnRu); mEnRu = 0L }
        if (lidHandle != 0L) { TinyAsrNative.freeLid(lidHandle); lidHandle = 0L }
        lastLoadMs = 0L
    }

    fun mapDetectedLang(rawLang: String): String =
        if (rawLang == "fa") "tg" else rawLang

    fun lidCandidates(mode: String, liveLangMode: String): String = when {
        mode == "ru-en" -> "ru,en"
        mode == "auto" && liveLangMode == "RU" -> "ru"
        mode == "auto" && liveLangMode == "TG" -> "tg,fa"
        mode == "auto" && liveLangMode == "TG_RU" -> "tg,fa,ru"
        else -> "tg,fa,ru,en"
    }

    fun lidMinProb(isFinal: Boolean, step: Int): Float =
        if (isFinal) LID_FINAL_MIN_PROB
        else LID_STREAMING_CHECKS[step.coerceIn(0, LID_STREAMING_CHECKS.lastIndex)].second

    fun shouldSwitchLang(prob: Float, isFinal: Boolean, step: Int): Boolean =
        prob >= lidMinProb(isFinal, step)

    private fun maybeRunLid(isFinal: Boolean): Boolean {
        if (lidHandle == 0L || lidConfirmed) return false
        if (curMode != "auto" && curMode != "ru-en") return false
        val candidates = lidCandidates(curMode, curLiveLangMode)
        val vSec = voicedSamples / 16_000.0
        val usedStep: Int
        if (isFinal) {
            if (totalSamples < 8_000L || vSec < 0.35) return false
            usedStep = 0
        } else {
            val checks = LID_STREAMING_CHECKS
            if (lidStep >= checks.size || vSec < checks[lidStep].first) return false
            while (lidStep + 1 < checks.size && vSec >= checks[lidStep + 1].first) lidStep++
            usedStep = lidStep
            lidStep++
        }
        val allPcm = concatChunks(30 * 16_000)
        if (allPcm.size < 8_000) return false
        val tL = System.currentTimeMillis()
        val obj = runCatching { JSONObject(TinyAsrNative.detectLanguage(lidHandle, allPcm, candidates)) }.getOrNull()
        if (isFinal) lidMs = System.currentTimeMillis() - tL
        if (obj == null || !obj.optBoolean("ok")) return false
        val rawLang = obj.optString("lang")
        val lang = mapDetectedLang(rawLang)
        val prob = obj.optDouble("p", 0.0).toFloat()
        detectedLang = lang
        detectedProb = prob
        if (shouldSwitchLang(prob, isFinal, usedStep) && lang.isNotBlank()) {
            lidConfirmed = true
            if (lang != curLang) {
                val switchedToFile = switchAndReplay(lang, isFinal)
                recBuffer.clear()
                return switchedToFile
            }
            recBuffer.clear()
        }
        return false
    }

    private fun switchAndReplay(targetLang: String, isFinal: Boolean): Boolean {
        val nextKey = if (targetLang == "tg") "tg" else "enru"
        val ptr = if (nextKey == "tg") mTg else mEnRu
        if (ptr == 0L) return false
        val tR = System.currentTimeMillis()
        switchedLang = "$curLang->$targetLang"
        freeSessionLocked()
        committedWords.clear()
        openWords = emptyList()
        tailWords = emptyList()
        val allPcm = concatChunks(35 * 16_000)
        curLang = targetLang
        curModelKey = nextKey
        if (isFinal) {
            val wordsJson = TinyAsrNative.transcribeFile(ptr, targetLang, allPcm, beam = 1)
            val words = parseWords(runCatching { JSONArray(wordsJson) }.getOrNull())
            committedWords.addAll(words)
            commitCount++
            replayMs = System.currentTimeMillis() - tR
            return true
        }
        sessionHandle = TinyAsrNative.createSession(ptr, targetLang, beam = 1, lowCpu = true)
        if (allPcm.isNotEmpty()) {
            val evJson = TinyAsrNative.pushSession(sessionHandle, allPcm)
            applyEvents(evJson)
        }
        replayMs = System.currentTimeMillis() - tR
        return false
    }

    private fun applyEvents(evJson: String) {
        if (evJson.isBlank() || evJson == "[]") return
        val arr = runCatching { JSONArray(evJson) }.getOrNull() ?: return
        if (arr.length() == 0) return
        if (firstEvents.size < 3) firstEvents.add(evJson.take(170))
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            when (item.optString("type")) {
                "commit" -> {
                    commitCount++
                    committedWords.addAll(parseWords(item.optJSONArray("words")))
                    openWords = emptyList()
                    tailWords = emptyList()
                }
                "replace" -> {
                    commitCount++
                    committedWords.clear()
                    committedWords.addAll(parseWords(item.optJSONArray("words")))
                    openWords = emptyList()
                    tailWords = emptyList()
                }
                "partial" -> {
                    partialCount++
                    openWords = parseWords(item.optJSONArray("open"))
                    tailWords = parseWords(item.optJSONArray("tail"))
                }
            }
        }
    }

    private fun parseWords(arr: JSONArray?): List<JSONObject> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { add(it) }
        }
    }

    private fun joinWords(words: List<JSONObject>): String {
        val sb = StringBuilder()
        for (w in words) {
            val t = w.optString("text")
            if (t.isEmpty()) continue
            if (t == "\n" || t == "\n\n") { sb.append(t); continue }
            val join = w.optBoolean("join", false)
            if (sb.isNotEmpty() && !join && sb.last() != '\n') sb.append(' ')
            sb.append(t)
        }
        return sb.toString()
    }

    private fun currentCommitted(): String = joinWords(committedWords)
    private fun currentPartial(): String = joinWords(openWords + tailWords)

    private fun estimateVoiced(pcm: FloatArray): Long {
        val hop = 480
        var voiced = 0L
        var i = 0
        while (i + hop <= pcm.size) {
            var sum = 0.0
            for (j in i until i + hop) sum += pcm[j] * pcm[j]
            if (sqrt(sum / hop) > 0.008) voiced += hop
            i += hop
        }
        return voiced
    }

    private fun concatChunks(maxSamples: Int): FloatArray {
        val total = recBuffer.sumOf { it.size }.coerceAtMost(maxSamples)
        val out = FloatArray(total)
        var off = 0
        for (ch in recBuffer) {
            if (off >= total) break
            val take = ch.size.coerceAtMost(total - off)
            System.arraycopy(ch, 0, out, off, take)
            off += take
        }
        return out
    }

    private fun FloatArray.takeCap(max: Int): FloatArray =
        if (size <= max) this else copyOf(max)

    private fun freeSessionLocked() {
        if (sessionHandle != 0L) {
            TinyAsrNative.freeSession(sessionHandle)
            sessionHandle = 0L
        }
    }
}
