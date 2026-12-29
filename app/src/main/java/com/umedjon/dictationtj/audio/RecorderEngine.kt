package com.umedjon.dictationtj.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import com.umedjon.dictationtj.data.AppSettings
import com.umedjon.dictationtj.util.AudioUtils
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class MicStats(
    val requestedSource: String = "MIC",
    val actualSource: String = "MIC",
    val fallbackToMic: Boolean = false,
    val aecStatus: String = "выкл",
    val gainFactor: Float = 1.0f,
    val minPeak: Int = 0,
    val avgRawPeak: Int = 0,
    val maxRawPeak: Int = 0,
    val avgOutPeak: Int = 0,
    val maxOutPeak: Int = 0,
    val clippedSamples: Int = 0,
)

class RecorderEngine {
    private val recording = AtomicBoolean(false)
    private var thread: Thread? = null
    @Volatile var stats: MicStats = MicStats()
        private set

    fun isRecording(): Boolean = recording.get()

    @SuppressLint("MissingPermission")
    fun start(
        settings: AppSettings,
        onChunk: (pcm16: ByteArray, floats: FloatArray) -> Unit,
        onAutoSilenceStop: () -> Unit,
        onFinished: (allPcm16: ByteArray, durationMs: Long, stats: MicStats) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (!recording.compareAndSet(false, true)) return
        thread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val sr = AudioUtils.SAMPLE_RATE
            val chunkShorts = 1024 // 64 ms
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
            val bufSize = minBuf * 2

            val targetSrc = if (settings.voiceRecSource) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.MIC
            val reqName = sourceName(targetSrc)
            var fallback = false
            var recorder = createRecorder(targetSrc, sr, bufSize)
            if (recorder == null && targetSrc != MediaRecorder.AudioSource.MIC) {
                fallback = true
                recorder = createRecorder(MediaRecorder.AudioSource.MIC, sr, bufSize)
            }
            if (recorder == null) {
                recording.set(false)
                onError("Не удалось инициализировать микрофон")
                return@Thread
            }
            val actualName = runCatching { sourceName(recorder.audioSource) }.getOrDefault(if (fallback) "MIC" else reqName)
            var aec: AcousticEchoCanceler? = null
            val aecStatus = if (settings.liveAecEnabled) {
                runCatching {
                    if (AcousticEchoCanceler.isAvailable()) {
                        val a = AcousticEchoCanceler.create(recorder.audioSessionId)
                        if (a != null) { a.enabled = true; aec = a; "включён (session=${recorder.audioSessionId})" }
                        else "не создан"
                    } else "недоступен на устройстве"
                }.getOrElse { "ошибка: ${it.message}" }
            } else "выкл"

            val gain = settings.liveMicGainMode.toFloatOrNull()?.coerceAtLeast(1.0f) ?: 1.0f
            val pcmAll = ByteArrayOutputStream()
            val buf = ShortArray(chunkShorts)
            var rawSum = 0L; var outSum = 0L; var cnt = 0L
            var minP = Int.MAX_VALUE; var maxRawP = 0; var maxOutP = 0; var clipped = 0
            var silenceMs = 0L; var hasVoice = false
            val tStart = System.currentTimeMillis()
            val chunkMs = (chunkShorts * 1000L) / sr

            try {
                if (settings.soundEnabled && settings.soundVolume >= 10) {
                    runCatching { Thread.sleep(90L) }
                    if (!recording.get()) return@Thread
                }
                recorder.startRecording()
                while (recording.get()) {
                    val read = recorder.read(buf, 0, chunkShorts)
                    if (read <= 0) break
                    var rawPeak = 0
                    for (i in 0 until read) {
                        val v = abs(buf[i].toInt())
                        if (v > rawPeak) rawPeak = v
                    }
                    var outPeak = rawPeak
                    if (gain > 1.01f) {
                        outPeak = 0
                        for (i in 0 until read) {
                            var s = (buf[i] * gain).toInt()
                            if (s > 32767) { s = 32767; clipped++ }
                            else if (s < -32768) { s = -32768; clipped++ }
                            buf[i] = s.toShort()
                            val av = abs(s)
                            if (av > outPeak) outPeak = av
                        }
                    }
                    cnt++
                    rawSum += rawPeak
                    outSum += outPeak
                    if (rawPeak < minP) minP = rawPeak
                    if (rawPeak > maxRawP) maxRawP = rawPeak
                    if (outPeak > maxOutP) maxOutP = outPeak

                    val pcmBytes = AudioUtils.shortsToPcm16Bytes(buf, read)
                    val floats = AudioUtils.shortsToFloat(buf, read)
                    pcmAll.write(pcmBytes)
                    onChunk(pcmBytes, floats)

                    if (outPeak >= settings.silenceThreshold) {
                        silenceMs = 0L
                        hasVoice = true
                    } else {
                        silenceMs += chunkMs
                        if (hasVoice && settings.autoStopOnSilence && silenceMs >= settings.silenceMs) {
                            recording.set(false)
                            onAutoSilenceStop()
                            break
                        }
                    }
                }
            } catch (e: Throwable) {
                recording.set(false)
                onError("Ошибка записи: ${e.message ?: e::class.java.simpleName}")
            } finally {
                runCatching { aec?.enabled = false; aec?.release() }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                recording.set(false)
            }

            val finalStats = MicStats(
                requestedSource = reqName,
                actualSource = actualName,
                fallbackToMic = fallback,
                aecStatus = aecStatus,
                gainFactor = gain,
                minPeak = if (cnt > 0) minP else 0,
                avgRawPeak = if (cnt > 0) (rawSum / cnt).toInt() else 0,
                maxRawPeak = maxRawP,
                avgOutPeak = if (cnt > 0) (outSum / cnt).toInt() else 0,
                maxOutPeak = maxOutP,
                clippedSamples = clipped,
            )
            stats = finalStats
            onFinished(pcmAll.toByteArray(), (System.currentTimeMillis() - tStart).coerceAtLeast(0L), finalStats)
        }.apply { name = "DictationAudioRecord"; start() }
    }

    fun stop() {
        recording.set(false)
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(source: Int, sr: Int, bufSize: Int): AudioRecord? {
        return runCatching {
            val r = AudioRecord(source, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
            if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
        }.getOrNull()
    }

    private fun sourceName(src: Int): String = when (src) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION ($src)"
        MediaRecorder.AudioSource.MIC -> "MIC ($src)"
        else -> "код $src"
    }

    @SuppressLint("MissingPermission")
    fun measureNoiseLevel(onResult: (avg: Int, peak: Int) -> Unit, onError: (String) -> Unit) {
        Thread {
            val sr = AudioUtils.SAMPLE_RATE
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
            val rec = createRecorder(MediaRecorder.AudioSource.MIC, sr, minBuf * 2)
            if (rec == null) { onError("Не удалось запустить измерение шума"); return@Thread }
            val buf = ShortArray(1024)
            var sum = 0L; var peak = 0; var cnt = 0
            try {
                rec.startRecording()
                for (step in 1..20) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read <= 0) break
                    if (step <= 3) continue
                    var p = 0
                    for (i in 0 until read) {
                        val av = abs(buf[i].toInt())
                        if (av > p) p = av
                    }
                    sum += p; cnt++
                    if (p > peak) peak = p
                }
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
            onResult(if (cnt > 0) (sum / cnt).toInt() else 0, peak)
        }.start()
    }
}
