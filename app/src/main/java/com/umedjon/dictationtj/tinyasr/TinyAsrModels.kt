package com.umedjon.dictationtj.tinyasr

import android.content.Context
import com.umedjon.dictationtj.data.Defaults
import com.umedjon.dictationtj.util.TtsHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

data class TinyAsrModelSpec(
    val plainName: String,
    val url: String,
    val label: String,
    val minBytes: Long,
    val bundledAsset: String? = null,
)

data class TinyAsrDownloadState(
    val downloading: Boolean = false,
    val statusText: String = "",
    val progressPercent: Int = 0,
    val totalBytes: Long = 0L,
    val readyCount: Int = 0,
    val totalCount: Int = 0,
    val allReady: Boolean = false,
)

object TinyAsrModels {
    private const val HF_BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/"
    val SPECS = listOf(
        TinyAsrModelSpec(
            plainName = "silero_vad.onnx",
            url = HF_BASE + "silero_vad.onnx.gz",
            label = "Silero VAD",
            minBytes = 1_500_000L,
            bundledAsset = "tinyasr/silero_vad.onnx.gz",
        ),
        TinyAsrModelSpec(
            plainName = "tinylid.bin",
            url = HF_BASE + "tinylid.bin.gz",
            label = "TinyLID (78 языков)",
            minBytes = 3_000_000L,
            bundledAsset = "tinyasr/tinylid.bin.gz",
        ),
        TinyAsrModelSpec(
            plainName = "tinypar.tpar",
            url = HF_BASE + "tinypar.tpar.gz",
            label = "TinyPar (абзацы)",
            minBytes = 500_000L,
            bundledAsset = "tinyasr/tinypar.tpar.gz",
        ),
        TinyAsrModelSpec(
            plainName = "tg.tzf",
            url = HF_BASE + "tg.tzf.gz",
            label = "Таджикский (tg)",
            minBytes = 30_000_000L,
        ),
        TinyAsrModelSpec(
            plainName = "en-ru-uk.tzf",
            url = HF_BASE + "en-ru-uk.tzf.gz",
            label = "Русский / Английский (en-ru-uk)",
            minBytes = 30_000_000L,
        ),
    )

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(TinyAsrDownloadState())
    val state: StateFlow<TinyAsrDownloadState> = _state.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        scope.launch {
            extractBundledAssets()
            refreshStatus()
        }
    }

    fun modelsDir(): File = File(appContext.filesDir, "tinyasr_models").apply { mkdirs() }
    fun fileOf(plainName: String): File = File(modelsDir(), plainName)

    private fun extractBundledAssets() {
        for (spec in SPECS) {
            val asset = spec.bundledAsset ?: continue
            val out = fileOf(spec.plainName)
            if (out.exists() && out.length() >= spec.minBytes) continue
            runCatching {
                val part = File(modelsDir(), "${spec.plainName}.part")
                appContext.assets.open(asset).use { raw ->
                    GZIPInputStream(raw, 65_536).use { gz ->
                        FileOutputStream(part).use { fos ->
                            gz.copyTo(fos, 65_536)
                            fos.flush()
                        }
                    }
                }
                if (part.length() >= spec.minBytes) {
                    if (out.exists()) out.delete()
                    part.renameTo(out)
                } else {
                    part.delete()
                }
            }
        }
    }

    fun isReady(plainName: String): Boolean {
        val spec = SPECS.find { it.plainName == plainName } ?: return false
        val f = fileOf(plainName)
        return f.exists() && f.length() >= spec.minBytes
    }

    fun missingForModel(modelName: String): List<TinyAsrModelSpec> {
        val mode = Defaults.tinyAsrMode(modelName)
        val required = mutableListOf("silero_vad.onnx")
        when (mode) {
            "tg" -> required.add("tg.tzf")
            "ru-en" -> required.add("en-ru-uk.tzf")
            else -> {
                required.add("tg.tzf")
                required.add("en-ru-uk.tzf")
                required.add("tinylid.bin")
            }
        }
        return SPECS.filter { it.plainName in required && !isReady(it.plainName) }
    }

    fun refreshStatus() {
        var bytes = 0L
        var ready = 0
        val lines = mutableListOf<String>()
        for (spec in SPECS) {
            val f = fileOf(spec.plainName)
            if (f.exists() && f.length() >= spec.minBytes) {
                ready++
                bytes += f.length()
                lines.add("✓ ${spec.label} (${formatMb(f.length())})")
            } else {
                lines.add("✗ ${spec.label} (не скачан)")
            }
        }
        val allOk = ready == SPECS.size
        lines.add(
            if (allOk) "Все ${SPECS.size} файлов готовы (${formatMb(bytes)}). 100% офлайн."
            else "Скачано $ready из ${SPECS.size} (${formatMb(bytes)})."
        )
        _state.value = TinyAsrDownloadState(
            downloading = _state.value.downloading,
            statusText = lines.joinToString("\n"),
            progressPercent = if (allOk) 100 else _state.value.progressPercent,
            totalBytes = bytes,
            readyCount = ready,
            totalCount = SPECS.size,
            allReady = allOk,
        )
    }

    fun downloadMissing() {
        if (_state.value.downloading) {
            TtsHelper.speak("Загрузка TinyASR уже выполняется")
            return
        }
        scope.launch {
            extractBundledAssets()
            val missing = SPECS.filter { !isReady(it.plainName) }
            if (missing.isEmpty()) {
                refreshStatus()
                TtsHelper.speak("Все пакеты TinyASR уже скачаны")
                return@launch
            }
            _state.value = _state.value.copy(downloading = true, statusText = "Начинаю загрузку...", progressPercent = 0)
            TtsHelper.speak("Начинаю загрузку пакетов TinyASR: ${missing.size} файлов")
            try {
                for ((idx, spec) in missing.withIndex()) {
                    val req = Request.Builder()
                        .url(spec.url)
                        .header("User-Agent", "DictationGeminiTJ/1.0")
                        .build()
                    val resp = client.newCall(req).execute()
                    resp.use { r ->
                        if (!r.isSuccessful) error("HTTP ${r.code} для ${spec.plainName}")
                        val body = r.body ?: error("Пустой ответ для ${spec.plainName}")
                        val total = body.contentLength().coerceAtLeast(1L)
                        val gzPart = File(modelsDir(), "${spec.plainName}.gz.part")
                        val plainPart = File(modelsDir(), "${spec.plainName}.part")
                        gzPart.delete()
                        plainPart.delete()
                        var readTotal = 0L
                        var lastMark = -1
                        body.byteStream().use { inp ->
                            FileOutputStream(gzPart).use { fos ->
                                val buf = ByteArray(65_536)
                                while (true) {
                                    val c = inp.read(buf)
                                    if (c < 0) break
                                    fos.write(buf, 0, c)
                                    readTotal += c
                                    val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                    val mark = (pct / 25) * 25
                                    _state.value = _state.value.copy(
                                        downloading = true,
                                        progressPercent = pct,
                                        statusText = "Файл ${idx + 1}/${missing.size}: ${spec.label} — $pct%",
                                    )
                                    if (mark in 25..75 && mark > lastMark) {
                                        lastMark = mark
                                        TtsHelper.speak("${spec.label}: $mark процентов", interrupt = false)
                                    }
                                }
                                fos.flush()
                            }
                        }
                        _state.value = _state.value.copy(
                            statusText = "Распаковка ${spec.label}..."
                        )
                        gzPart.inputStream().use { raw ->
                            GZIPInputStream(raw, 65_536).use { gz ->
                                FileOutputStream(plainPart).use { out ->
                                    gz.copyTo(out, 65_536)
                                    out.flush()
                                }
                            }
                        }
                        gzPart.delete()
                        if (plainPart.length() < spec.minBytes) {
                            plainPart.delete()
                            error("Повреждённый файл: ${spec.plainName}")
                        }
                        val target = fileOf(spec.plainName)
                        if (target.exists()) target.delete()
                        if (!plainPart.renameTo(target)) error("Не удалось сохранить ${spec.plainName}")
                    }
                    TtsHelper.speak("Скачан ${idx + 1} из ${missing.size}: ${spec.label}")
                }
                _state.value = _state.value.copy(downloading = false)
                refreshStatus()
                TtsHelper.speak("Все пакеты TinyASR успешно скачаны и готовы офлайн")
                TtsHelper.vibrate(120)
            } catch (e: Throwable) {
                _state.value = _state.value.copy(
                    downloading = false,
                    statusText = "Ошибка загрузки: ${e.message ?: e::class.java.simpleName}"
                )
                TtsHelper.speak("Ошибка загрузки TinyASR: ${e.message ?: "проверьте интернет"}")
                TtsHelper.vibrate(250)
            }
        }
    }

    fun deleteDownloadedLanguages() {
        if (_state.value.downloading) return
        var freed = 0L
        for (name in listOf("tg.tzf", "en-ru-uk.tzf")) {
            val f = fileOf(name)
            if (f.exists()) {
                freed += f.length()
                f.delete()
            }
        }
        TinyAsrEngine.unloadAll()
        refreshStatus()
        TtsHelper.speak("Языковые пакеты TinyASR удалены. Освобождено ${formatMb(freed)}")
    }

    private fun formatMb(bytes: Long): String =
        String.format(java.util.Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0))
}
