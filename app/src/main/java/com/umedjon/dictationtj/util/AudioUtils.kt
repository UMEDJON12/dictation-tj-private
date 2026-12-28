package com.umedjon.dictationtj.util

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AudioUtils {
    const val SAMPLE_RATE = 16_000

    fun pcm16BytesToFloat(pcm: ByteArray): FloatArray {
        val n = pcm.size / 2
        val out = FloatArray(n)
        val bb = ByteBuffer.wrap(pcm, 0, n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) out[i] = bb.short / 32768f
        return out
    }

    fun shortsToPcm16Bytes(shorts: ShortArray, count: Int): ByteArray {
        val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(shorts, 0, count)
        return bb.array()
    }

    fun shortsToFloat(shorts: ShortArray, count: Int): FloatArray {
        val out = FloatArray(count)
        for (i in 0 until count) out[i] = shorts[i] / 32768f
        return out
    }

    fun writeWav(file: File, pcm16: ByteArray, sampleRate: Int = SAMPLE_RATE) {
        file.parentFile?.mkdirs()
        val dataLen = pcm16.size
        val totalLen = dataLen + 36
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalLen)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataLen)
        }
        FileOutputStream(file).use { out ->
            out.write(hdr.array())
            out.write(pcm16)
            out.flush()
        }
    }

    fun readWavPcm16(file: File): ByteArray {
        val bytes = file.readBytes()
        if (bytes.size <= 44) return ByteArray(0)
        // Find "data" chunk safely
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            pos += 8
            if (id == "data") {
                val end = (pos + sz).coerceAtMost(bytes.size)
                return bytes.copyOfRange(pos, end)
            }
            pos += sz.coerceAtLeast(0)
        }
        return bytes.copyOfRange(44, bytes.size)
    }

    /** Decode any Android-supported audio URI/file to mono 16 kHz Float32 PCM in [-1, 1]. */
    fun decodeUriToMono16kFloat(context: Context, uri: Uri): FloatArray {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var audioTrack = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                audioTrack = i
                format = f
                break
            }
        }
        require(audioTrack >= 0 && format != null) { "Аудиодорожка не найдена" }
        extractor.selectTrack(audioTrack)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val pcmOut = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var sawInputEos = false
        var sawOutputEos = false
        try {
            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val read = extractor.readSampleData(buf, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        outBuf.get(chunk)
                        pcmOut.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEos = true
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }

        val raw = pcmOut.toByteArray()
        val totalShorts = raw.size / 2
        val bb = ByteBuffer.wrap(raw, 0, totalShorts * 2).order(ByteOrder.LITTLE_ENDIAN)
        val frames = totalShorts / channels
        val mono = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) sum += bb.short / 32768f
            mono[f] = sum / channels
        }
        return if (srcRate == SAMPLE_RATE || frames == 0) mono else resampleLinear(mono, srcRate, SAMPLE_RATE)
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = ((input.size / ratio).toInt()).coerceAtLeast(1)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            val a = input[idx.coerceAtMost(input.lastIndex)]
            val b = input[(idx + 1).coerceAtMost(input.lastIndex)]
            out[i] = a + (b - a) * frac
        }
        return out
    }

    fun shareAudioFile(context: Context, wavFile: File) {
        if (!wavFile.exists()) return
        var shareUri: Uri? = null
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "dictation_$ts.wav")
                    put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/Dictation")
                }
                val cr = context.contentResolver
                val ins = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv)
                if (ins != null) {
                    cr.openOutputStream(ins)?.use { out ->
                        wavFile.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    shareUri = ins
                }
            }
        }
        val uri = shareUri ?: FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            File(context.cacheDir, "share").apply { mkdirs() }.let { dir ->
                val copy = File(dir, "share_last.wav")
                wavFile.copyTo(copy, overwrite = true)
                copy
            }
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Поделиться аудио").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    fun formatIntSpaces(n: Long): String {
        val neg = n < 0
        val s = kotlin.math.abs(n).toString()
        val out = s.reversed().chunked(3).joinToString(" ").reversed()
        return if (neg) "-$out" else out
    }
}
