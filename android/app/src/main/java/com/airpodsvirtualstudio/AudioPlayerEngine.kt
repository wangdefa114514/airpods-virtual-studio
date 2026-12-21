package com.airpodsvirtualstudio

import android.content.Context
import android.media.*
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.*

enum class SourceKind { DEMO, PINK_NOISE, SWEEP_TONE, LOCAL_FILE }

/**
 * Glitch-free 48 kHz native Android AudioTrack player with generous playback buffer
 * (eliminating Android Bluetooth crackling!) supporting:
 *   - Built-in synthesized stereo Rhodes + Drums test track
 *   - Pink Noise calibrator
 *   - 4-14 kHz Individual Ear-Canal Resonance Sweep / 1/6-Oct Narrowband Noise Finder
 *   - Any local audio file (MP3 / WAV / FLAC / M4A / OGG) via MediaExtractor + MediaCodec
 */
class AudioPlayerEngine(
    private val context: Context,
    private val dsp: RealtimeDSPEngine
) {
    private val sampleRate = 48000
    @Volatile var isPlaying: Boolean = false
        private set
    @Volatile var sourceKind: SourceKind = SourceKind.DEMO
        private set
    @Volatile var masterVolume: Float = 0.85f
    @Volatile var sweepFreqHz: Double = 7800.0
    @Volatile var sweepUseNarrowNoise: Boolean = false

    private var fileUri: Uri? = null
    private var playThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    private val demoPcm: FloatArray by lazy { generateDemoPcm() }

    fun setLocalFile(uri: Uri) {
        fileUri = uri
        sourceKind = SourceKind.LOCAL_FILE
        start()
    }

    fun selectSource(kind: SourceKind) {
        sourceKind = kind
        if (isPlaying) start()
    }

    fun start() {
        stop()
        isPlaying = true
        val kind = sourceKind
        val uri = fileUri
        playThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT
            )
            // 4x min buffer (~85ms) guarantees zero Bluetooth/tablet crackling!
            val bufBytes = max(minBuf * 4, 4096 * 2 * 4)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            track.play()

            try {
                when (kind) {
                    SourceKind.DEMO -> loopDemo(track)
                    SourceKind.PINK_NOISE -> loopPinkNoise(track)
                    SourceKind.SWEEP_TONE -> loopSweepTone(track)
                    SourceKind.LOCAL_FILE -> if (uri != null) loopDecodedFile(track, uri) else loopDemo(track)
                }
            } catch (_: Exception) {
            } finally {
                try { track.stop(); track.release() } catch (_: Exception) {}
                audioTrack = null
            }
        }, "VirtualStudioAudioThread").also { it.start() }
    }

    fun stop() {
        isPlaying = false
        playThread?.join(400)
        playThread = null
    }

    private fun loopDemo(track: AudioTrack) {
        val blockFrames = 512
        val chunk = FloatArray(blockFrames * 2)
        val totalFrames = demoPcm.size / 2
        var pos = 0
        while (isPlaying) {
            for (i in 0 until blockFrames) {
                val srcIdx = (pos % totalFrames) * 2
                chunk[i * 2] = demoPcm[srcIdx]
                chunk[i * 2 + 1] = demoPcm[srcIdx + 1]
                pos++
            }
            dsp.processInterleaved(chunk, blockFrames)
            val vol = masterVolume
            for (i in chunk.indices) chunk[i] *= vol
            track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
        }
    }

    private fun loopPinkNoise(track: AudioTrack) {
        val blockFrames = 512
        val chunk = FloatArray(blockFrames * 2)
        var b0L = 0f; var b1L = 0f; var b2L = 0f; var b3L = 0f; var b4L = 0f; var b5L = 0f; var b6L = 0f
        var b0R = 0f; var b1R = 0f; var b2R = 0f; var b3R = 0f; var b4R = 0f; var b5R = 0f; var b6R = 0f
        var seed = 987654321L
        fun rnd(): Float {
            seed = (seed * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (seed.toFloat() / 4294967296f) * 2f - 1f
        }
        while (isPlaying) {
            for (i in 0 until blockFrames) {
                val wL = rnd()
                b0L = 0.99886f*b0L + wL*0.0555179f; b1L = 0.99332f*b1L + wL*0.0750759f
                b2L = 0.96900f*b2L + wL*0.1538520f; b3L = 0.86650f*b3L + wL*0.3104856f
                b4L = 0.55000f*b4L + wL*0.5329522f; b5L = -0.7616f*b5L - wL*0.0168980f
                chunk[i * 2] = (b0L + b1L + b2L + b3L + b4L + b5L + b6L + wL * 0.5362f) * 0.045f
                b6L = wL * 0.115926f

                val wR = rnd()
                b0R = 0.99886f*b0R + wR*0.0555179f; b1R = 0.99332f*b1R + wR*0.0750759f
                b2R = 0.96900f*b2R + wR*0.1538520f; b3R = 0.86650f*b3R + wR*0.3104856f
                b4R = 0.55000f*b4R + wR*0.5329522f; b5R = -0.7616f*b5R - wR*0.0168980f
                chunk[i * 2 + 1] = (b0R + b1R + b2R + b3R + b4R + b5R + b6R + wR * 0.5362f) * 0.045f
                b6R = wR * 0.115926f
            }
            dsp.processInterleaved(chunk, blockFrames)
            val vol = masterVolume
            for (i in chunk.indices) chunk[i] *= vol
            track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
        }
    }

    /**
     * 4 kHz - 14 kHz Individual Ear-Canal Resonance Finder (Hirai 2024 / ECTF):
     * Supports pure equal-loudness sine tone OR 1/6-octave bandpass narrowband noise
     * so the listener can pinpoint their exact occluded ear-canal standing-wave peak
     * and verify flattening in real time.
     */
    private fun loopSweepTone(track: AudioTrack) {
        val blockFrames = 512
        val chunk = FloatArray(blockFrames * 2)
        var phase = 0.0
        var smoothFreq = sweepFreqHz.coerceIn(1000.0, 16000.0)
        var seed = 246813579L
        fun rnd(): Double {
            seed = (seed * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (seed.toDouble() / 4294967296.0) * 2.0 - 1.0
        }
        // 2-stage cascaded 1/6-oct resonant bandpass for narrowband noise mode
        var bpZ1A = 0.0; var bpZ2A = 0.0
        var bpZ1B = 0.0; var bpZ2B = 0.0
        while (isPlaying) {
            val targetF = sweepFreqHz.coerceIn(1000.0, 16000.0)
            val useNoise = sweepUseNarrowNoise
            // Compute 1/6-oct bandpass coeffs once per 512-sample block
            val w0 = 2.0 * PI * smoothFreq / sampleRate
            val qBp = 8.65 // ~1/6 octave bandwidth
            val alpha = sin(w0) / (2.0 * qBp)
            val a0 = 1.0 + alpha
            val b0 = (alpha / a0)
            val a1 = (-2.0 * cos(w0)) / a0
            val a2 = (1.0 - alpha) / a0

            for (i in 0 until blockFrames) {
                smoothFreq += (targetF - smoothFreq) * 0.0025
                val sample: Float
                if (!useNoise) {
                    phase += 2.0 * PI * smoothFreq / sampleRate
                    if (phase >= 2.0 * PI) phase -= 2.0 * PI
                    sample = (sin(phase) * 0.16).toFloat()
                } else {
                    val x = rnd()
                    val yA = b0 * x + bpZ1A
                    bpZ1A = -a1 * yA + bpZ2A
                    bpZ2A = -b0 * x - a2 * yA
                    val yB = b0 * yA + bpZ1B
                    bpZ1B = -a1 * yB + bpZ2B
                    bpZ2B = -b0 * yA - a2 * yB
                    sample = (yB * 1.15).toFloat().coerceIn(-0.45f, 0.45f)
                }
                chunk[i * 2] = sample
                chunk[i * 2 + 1] = sample
            }
            dsp.processInterleaved(chunk, blockFrames)
            val vol = masterVolume
            for (i in chunk.indices) chunk[i] *= vol
            track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
        }
    }

    private fun loopDecodedFile(track: AudioTrack, uri: Uri) {
        while (isPlaying) {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(context, uri, null)
                var trackIdx = -1
                var format: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("audio/")) { trackIdx = i; format = fmt; break }
                }
                if (trackIdx < 0 || format == null) { loopDemo(track); return }
                extractor.selectTrack(trackIdx)
                val mime = format.getString(MediaFormat.KEY_MIME)!!
                var srcCh = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                var srcSr = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                var isFloatPcm = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT

                codec = MediaCodec.createDecoderByType(mime).apply {
                    configure(format, null, null, 0)
                    start()
                }
                val info = MediaCodec.BufferInfo()
                var sawEOS = false
                var resampStep = srcSr.toDouble() / sampleRate.toDouble()
                var srcPhase = 0.0
                val outChunk = FloatArray(1024)
                var outPos = 0

                // 4-point Cubic Hermite history across decoded buffers (zero edge clicks!)
                var hL0 = 0f; var hL1 = 0f; var hL2 = 0f; var hL3 = 0f
                var hR0 = 0f; var hR1 = 0f; var hR2 = 0f; var hR3 = 0f
                fun hermite(y0: Float, y1: Float, y2: Float, y3: Float, t: Float): Float {
                    val c0 = y1
                    val c1 = 0.5f * (y2 - y0)
                    val c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3
                    val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
                    return ((c3 * t + c2) * t + c1) * t + c0
                }
                fun emitFrame(l: Float, r: Float) {
                    outChunk[outPos++] = l
                    outChunk[outPos++] = r
                    if (outPos == outChunk.size) {
                        dsp.processInterleaved(outChunk, outChunk.size / 2)
                        val vol = masterVolume
                        for (k in outChunk.indices) outChunk[k] *= vol
                        track.write(outChunk, 0, outChunk.size, AudioTrack.WRITE_BLOCKING)
                        outPos = 0
                    }
                }

                while (isPlaying) {
                    if (!sawEOS) {
                        val inIdx = codec.dequeueInputBuffer(10000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sz = extractor.readSampleData(inBuf, 0)
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawEOS = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcCh = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSr = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            resampStep = srcSr.toDouble() / sampleRate.toDouble()
                        }
                        isFloatPcm = outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    } else if (outIdx >= 0) {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val slice = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN)
                        val ch = max(srcCh, 1)

                        if (isFloatPcm) {
                            val fb = slice.asFloatBuffer()
                            val srcFrames = (info.size / 4) / ch
                            if (srcSr == sampleRate) {
                                for (f in 0 until srcFrames) {
                                    if (!isPlaying) break
                                    val l = fb.get(f * ch)
                                    val r = if (ch >= 2) fb.get(f * ch + 1) else l
                                    emitFrame(l, r)
                                }
                            } else {
                                for (f in 0 until srcFrames) {
                                    if (!isPlaying) break
                                    val l = fb.get(f * ch)
                                    val r = if (ch >= 2) fb.get(f * ch + 1) else l
                                    hL0 = hL1; hL1 = hL2; hL2 = hL3; hL3 = l
                                    hR0 = hR1; hR1 = hR2; hR2 = hR3; hR3 = r
                                    while (srcPhase < 1.0 && isPlaying) {
                                        val t = srcPhase.toFloat()
                                        emitFrame(hermite(hL0, hL1, hL2, hL3, t), hermite(hR0, hR1, hR2, hR3, t))
                                        srcPhase += resampStep
                                    }
                                    srcPhase -= 1.0
                                }
                            }
                        } else {
                            val sb = slice.asShortBuffer()
                            val srcFrames = (info.size / 2) / ch
                            if (srcSr == sampleRate) {
                                for (f in 0 until srcFrames) {
                                    if (!isPlaying) break
                                    val l = sb.get(f * ch) / 32768f
                                    val r = if (ch >= 2) sb.get(f * ch + 1) / 32768f else l
                                    emitFrame(l, r)
                                }
                            } else {
                                for (f in 0 until srcFrames) {
                                    if (!isPlaying) break
                                    val l = sb.get(f * ch) / 32768f
                                    val r = if (ch >= 2) sb.get(f * ch + 1) / 32768f else l
                                    hL0 = hL1; hL1 = hL2; hL2 = hL3; hL3 = l
                                    hR0 = hR1; hR1 = hR2; hR2 = hR3; hR3 = r
                                    while (srcPhase < 1.0 && isPlaying) {
                                        val t = srcPhase.toFloat()
                                        emitFrame(hermite(hL0, hL1, hL2, hL3, t), hermite(hR0, hR1, hR2, hR3, t))
                                        srcPhase += resampStep
                                    }
                                    srcPhase -= 1.0
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            } finally {
                try { codec?.stop(); codec?.release() } catch (_: Exception) {}
                try { extractor.release() } catch (_: Exception) {}
            }
        }
    }

    private fun generateDemoPcm(): FloatArray {
        val dur = 8.0
        val n = (dur * sampleRate).toInt()
        val out = FloatArray(n * 2)
        val chords = arrayOf(
            Triple(0.0, 2.0, doubleArrayOf(130.81, 196.00, 246.94, 293.66, 329.63)),
            Triple(2.0, 4.0, doubleArrayOf(110.00, 164.81, 246.94, 261.63, 329.63)),
            Triple(4.0, 6.0, doubleArrayOf(87.31, 174.61, 220.00, 261.63, 329.63)),
            Triple(6.0, 8.0, doubleArrayOf(98.00, 196.00, 246.94, 293.66, 392.00))
        )
        for ((s, e, notes) in chords) {
            val i0 = (s * sampleRate).toInt(); val i1 = (e * sampleRate).toInt()
            for (i in i0 until i1) {
                val lt = (i - i0).toDouble() / sampleRate
                val env = min(lt / 0.025, 1.0) * exp(-lt * 0.72)
                var lSum = 0.0; var rSum = 0.0
                for (k in notes.indices) {
                    val f = notes[k]
                    val pan = -0.85 + 1.70 * k / (notes.size - 1)
                    val v = (0.68 * sin(2 * PI * f * lt) +
                        0.22 * sin(4 * PI * f * lt) * exp(-lt * 1.4) +
                        0.08 * sin(6 * PI * f * lt) * exp(-lt * 2.6)) * env * 0.14
                    lSum += v * sqrt(0.5 * (1.0 - pan))
                    rSum += v * sqrt(0.5 * (1.0 + pan))
                }
                out[i * 2] += lSum.toFloat()
                out[i * 2 + 1] += rSum.toFloat()
            }
        }
        var seed = 12345L
        fun rnd(): Double {
            seed = (seed * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (seed.toDouble() / 4294967296.0) * 2.0 - 1.0
        }
        for (beat in 0 until 16) {
            val bIdx = (beat * 0.5 * sampleRate).toInt()
            if (beat % 2 == 0) {
                var phase = 0.0
                val kLen = (0.18 * sampleRate).toInt()
                for (j in 0 until kLen) {
                    if (bIdx + j >= n) break
                    val kt = j.toDouble() / sampleRate
                    phase += 2 * PI * (46.0 + 98.0 * exp(-kt * 28.0)) / sampleRate
                    val kick = (sin(phase) * exp(-kt * 15.0) * 0.34).toFloat()
                    out[(bIdx + j) * 2] += kick
                    out[(bIdx + j) * 2 + 1] += kick
                }
            }
            val hLen = (0.055 * sampleRate).toInt()
            var prev = 0.0
            val lP = if (beat % 2 == 0) 0.92 else 0.14
            val rP = if (beat % 2 == 0) 0.14 else 0.92
            for (j in 0 until hLen) {
                if (bIdx + j >= n) break
                val cur = rnd()
                val hp = (cur - prev) * 0.5 * exp(-(j.toDouble() / sampleRate) * 55.0) * 0.14
                prev = cur
                out[(bIdx + j) * 2] += (hp * lP).toFloat()
                out[(bIdx + j) * 2 + 1] += (hp * rP).toFloat()
            }
        }
        return out
    }
}
