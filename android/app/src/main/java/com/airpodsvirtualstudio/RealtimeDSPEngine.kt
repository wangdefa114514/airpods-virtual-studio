package com.airpodsvirtualstudio

import kotlin.math.*

/**
 * Real-time 48 kHz Android DSP Engine:
 * - Cascaded RBJ Biquads (zero allocation per block)
 * - True-Stereo 2x2 Partitioned Overlap-Add FFT Convolver (block=512, FFT=1024)
 * - Sony MDR-R10 asymmetric Zelkova wood-cup micro-reflections
 * - HE 90 / HE 1 2nd-order vacuum tube harmonics + 12 Hz DC blocker
 * - Optional M/S width (default 100% = bit-exact passthrough)
 * - Soft brickwall safety limiter (zero digital clipping/crackling!)
 */
class RealtimeDSPEngine(
    private val hrirEngine: KemarHrirEngine,
    private val fs: Double = 48000.0
) {
    private val lock = Any()
    private var config = DSPConfig()

    // Cascaded biquad arrays
    private var numBiquads = 0
    private var b0 = DoubleArray(0); private var b1 = DoubleArray(0); private var b2 = DoubleArray(0)
    private var a1 = DoubleArray(0); private var a2 = DoubleArray(0)
    private var z1L = DoubleArray(0); private var z2L = DoubleArray(0)
    private var z1R = DoubleArray(0); private var z2R = DoubleArray(0)

    private var preampLin = 0.72f
    private var bypassMatchLin = 0.72f
    private var tubeK = 0f
    private var dcStateL = 0f; private var dcStateR = 0f
    private var dcPrevInL = 0f; private var dcPrevInR = 0f

    // Earcup / acoustic chamber delay line (max 512 samples) + wooden LPF state
    private var cupAcoustics = CupAcoustics.NONE
    private var cupWet = 0f
    private val cupRingL = FloatArray(512)
    private val cupRingR = FloatArray(512)
    private var cupPos = 0
    private var woodLpL = 0f
    private var woodLpR = 0f

    // Partitioned Overlap-Add FFT Convolver (block = 512, FFT = 1024)
    private val blockSize = 512
    private val fftSize = 1024
    private var numParts = 0
    private var hLLRe = Array(0) { FloatArray(0) }; private var hLLIm = Array(0) { FloatArray(0) }
    private var hLRRe = Array(0) { FloatArray(0) }; private var hLRIm = Array(0) { FloatArray(0) }
    private var hRLRe = Array(0) { FloatArray(0) }; private var hRLIm = Array(0) { FloatArray(0) }
    private var hRRRe = Array(0) { FloatArray(0) }; private var hRRIm = Array(0) { FloatArray(0) }
    private var fdlLRe = Array(0) { FloatArray(0) }; private var fdlLIm = Array(0) { FloatArray(0) }
    private var fdlRRe = Array(0) { FloatArray(0) }; private var fdlRIm = Array(0) { FloatArray(0) }
    private var fdlIdx = 0

    private val inAccL = FloatArray(blockSize)
    private val inAccR = FloatArray(blockSize)
    private var inPos = 0
    private val outBlkL = FloatArray(blockSize)
    private val outBlkR = FloatArray(blockSize)
    private val ovlL = FloatArray(blockSize)
    private val ovlR = FloatArray(blockSize)

    // Preallocated FFT scratch buffers (zero GC on audio thread)
    private val tmpReL = FloatArray(fftSize); private val tmpImL = FloatArray(fftSize)
    private val tmpReR = FloatArray(fftSize); private val tmpImR = FloatArray(fftSize)
    private val accLRe = FloatArray(fftSize); private val accLIm = FloatArray(fftSize)
    private val accRRe = FloatArray(fftSize); private val accRIm = FloatArray(fftSize)

    // Precomputed twiddle tables for radix-2 FFT
    private val cosTable = FloatArray(fftSize / 2)
    private val sinTable = FloatArray(fftSize / 2)
    private val bitRev = IntArray(fftSize)

    init {
        for (i in 0 until fftSize / 2) {
            val ang = -2.0 * PI * i / fftSize
            cosTable[i] = cos(ang).toFloat()
            sinTable[i] = sin(ang).toFloat()
        }
        val bits = Integer.numberOfTrailingZeros(fftSize)
        for (i in 0 until fftSize) {
            bitRev[i] = Integer.reverse(i) ushr (32 - bits)
        }
        applyConfig(DSPConfig(), rebuildBrir = true)
    }

    fun applyConfig(newCfg: DSPConfig, rebuildBrir: Boolean) {
        val copy = newCfg.copy()
        val filters = copy.activeFilters()
        val n = filters.size
        val nb0 = DoubleArray(n); val nb1 = DoubleArray(n); val nb2 = DoubleArray(n)
        val na1 = DoubleArray(n); val na2 = DoubleArray(n)
        for (i in 0 until n) {
            val c = filters[i].rbjCoeffs(fs)
            nb0[i] = c[0]; nb1[i] = c[1]; nb2[i] = c[2]; na1[i] = c[3]; na2[i] = c[4]
        }
        val preDb = copy.computePreampDb(filters)
        val preLin = 10.0.pow(preDb / 20.0).toFloat()
        val bypLin = 10.0.pow(min(preDb, -3.5) / 20.0).toFloat()
        val intensity = (copy.characterIntensityPct / 100.0).coerceIn(0.4, 1.6)
        val newTubeK = if (copy.mode == AudioMode.HEADPHONE && copy.headphonePreset.tubeDriveDb > -110.0) {
            (2.2 * 10.0.pow(copy.headphonePreset.tubeDriveDb / 20.0) * intensity).toFloat().coerceAtMost(0.28f)
        } else 0f
        val newCup = if (copy.mode == AudioMode.HEADPHONE) copy.headphonePreset.cupAcoustics else CupAcoustics.NONE
        val fecScale = if (copy.headphonePreset.isOpenBack) (0.40 + 0.60 * copy.fecPinnaCouplingPct / 100.0) else 1.0
        val newCupWet = (intensity * fecScale).toFloat().coerceIn(0f, 1.5f)

        var newParts: Array<Array<FloatArray>>? = null
        var newNParts = 0
        if (copy.mode == AudioMode.STUDIO && (rebuildBrir || numParts == 0)) {
            val brir = StudioBrirEngine.generate(copy, hrirEngine, fs)
            val np = (brir.ll.size + blockSize - 1) / blockSize
            newNParts = np
            fun partition(ir: FloatArray): Pair<Array<FloatArray>, Array<FloatArray>> {
                val reArr = Array(np) { FloatArray(fftSize) }
                val imArr = Array(np) { FloatArray(fftSize) }
                for (p in 0 until np) {
                    val start = p * blockSize
                    val cnt = min(blockSize, ir.size - start)
                    for (k in 0 until cnt) reArr[p][k] = ir[start + k]
                    fftInPlace(reArr[p], imArr[p], inverse = false)
                }
                return Pair(reArr, imArr)
            }
            val (llR, llI) = partition(brir.ll)
            val (lrR, lrI) = partition(brir.lr)
            val (rlR, rlI) = partition(brir.rl)
            val (rrR, rrI) = partition(brir.rr)
            newParts = arrayOf(llR, llI, lrR, lrI, rlR, rlI, rrR, rrI)
        }

        synchronized(lock) {
            config = copy
            numBiquads = n
            b0 = nb0; b1 = nb1; b2 = nb2; a1 = na1; a2 = na2
            if (z1L.size != n) {
                z1L = DoubleArray(n); z2L = DoubleArray(n)
                z1R = DoubleArray(n); z2R = DoubleArray(n)
            }
            preampLin = preLin
            bypassMatchLin = bypLin
            tubeK = newTubeK
            cupAcoustics = newCup
            cupWet = newCupWet

            if (newParts != null) {
                numParts = newNParts
                hLLRe = newParts[0]; hLLIm = newParts[1]
                hLRRe = newParts[2]; hLRIm = newParts[3]
                hRLRe = newParts[4]; hRLIm = newParts[5]
                hRRRe = newParts[6]; hRRIm = newParts[7]
                fdlLRe = Array(newNParts) { FloatArray(fftSize) }
                fdlLIm = Array(newNParts) { FloatArray(fftSize) }
                fdlRRe = Array(newNParts) { FloatArray(fftSize) }
                fdlRIm = Array(newNParts) { FloatArray(fftSize) }
                fdlIdx = 0; inPos = 0
                ovlL.fill(0f); ovlR.fill(0f)
                outBlkL.fill(0f); outBlkR.fill(0f)
            }
        }
    }

    /** Process interleaved stereo float buffer [L0, R0, L1, R1, ...] in-place. */
    fun processInterleaved(buf: FloatArray, frameCount: Int) {
        synchronized(lock) {
            if (config.bypass) {
                val g = bypassMatchLin
                for (i in 0 until frameCount * 2) buf[i] *= g
                return
            }

            val pre = preampLin
            val isStudio = config.mode == AudioMode.STUDIO && numParts > 0
            val nb = numBiquads
            val presetWidth = if (config.mode == AudioMode.HEADPHONE) {
                val delta = (config.headphonePreset.nativeWidthPct - 100) * (config.characterIntensityPct / 100f)
                (100f + delta) / 100f
            } else 1f
            val wRatio = (config.stereoWidthPct / 100f) * presetWidth
            val doWidth = abs(wRatio - 1f) > 0.01f
            val midG = if (doWidth) 1f / sqrt(0.5f + 0.5f * wRatio * wRatio) else 1f
            val sideG = wRatio * midG
            val cupMode = cupAcoustics
            val cw = cupWet

            for (i in 0 until frameCount) {
                var l = buf[i * 2] * pre
                var r = buf[i * 2 + 1] * pre

                // 1. Studio True-Stereo 2x2 Partitioned BRIR Convolution
                if (isStudio) {
                    inAccL[inPos] = l
                    inAccR[inPos] = r
                    l = outBlkL[inPos]
                    r = outBlkR[inPos]
                    inPos++
                    if (inPos == blockSize) {
                        inPos = 0
                        runPartitionedBlock()
                    }
                }

                // 2. Cascaded RBJ Biquads (Direct Form II Transposed)
                var dl = l.toDouble(); var dr = r.toDouble()
                for (k in 0 until nb) {
                    val yl = b0[k] * dl + z1L[k]
                    z1L[k] = b1[k] * dl - a1[k] * yl + z2L[k]
                    z2L[k] = b2[k] * dl - a2[k] * yl
                    dl = yl

                    val yr = b0[k] * dr + z1R[k]
                    z1R[k] = b1[k] * dr - a1[k] * yr + z2R[k]
                    z2R[k] = b2[k] * dr - a2[k] * yr
                    dr = yr
                }
                l = dl.toFloat(); r = dr.toFloat()

                // 3. Headphone Earcup / Acoustic Chamber Micro-Reflections (ZERO mono-izing crossfeed!)
                if (cupMode != CupAcoustics.NONE && cw > 0.01f) {
                    cupRingL[cupPos] = l
                    cupRingR[cupPos] = r
                    when (cupMode) {
                        CupAcoustics.OPEN_ANGLED_WIDE -> {
                            // HD 800 S angled-driver spacious open earcup reflections + subtle decorrelated width
                            val refL = 0.14f * cupRingL[(cupPos - 23) and 511] -
                                0.09f * cupRingL[(cupPos - 59) and 511] +
                                0.06f * cupRingL[(cupPos - 131) and 511] -
                                0.05f * cupRingR[(cupPos - 97) and 511]
                            val refR = 0.14f * cupRingR[(cupPos - 29) and 511] -
                                0.09f * cupRingR[(cupPos - 67) and 511] +
                                0.06f * cupRingR[(cupPos - 149) and 511] -
                                0.05f * cupRingL[(cupPos - 103) and 511]
                            l = (l + refL * cw) * 0.94f
                            r = (r + refR * cw) * 0.94f
                        }
                        CupAcoustics.ELECTROSTATIC_OPEN -> {
                            // HE 90 / HE 1 large open electrostatic diaphragm airy shimmer (0.35-2.6ms)
                            val refL = 0.11f * cupRingL[(cupPos - 19) and 511] +
                                0.07f * cupRingL[(cupPos - 73) and 511] -
                                0.04f * cupRingR[(cupPos - 113) and 511]
                            val refR = 0.11f * cupRingR[(cupPos - 23) and 511] +
                                0.07f * cupRingR[(cupPos - 79) and 511] -
                                0.04f * cupRingL[(cupPos - 127) and 511]
                            l = (l + refL * cw) * 0.95f
                            r = (r + refR * cw) * 0.95f
                        }
                        CupAcoustics.ZELKOVA_WOOD -> {
                            // Sony MDR-R10 unmistakable asymmetric Zelkova wood-cup damped cavity resonance
                            val rawL = 0.22f * cupRingL[(cupPos - 65) and 511] -
                                0.14f * cupRingL[(cupPos - 121) and 511] +
                                0.09f * cupRingL[(cupPos - 187) and 511]
                            val rawR = 0.22f * cupRingR[(cupPos - 75) and 511] -
                                0.14f * cupRingR[(cupPos - 137) and 511] +
                                0.09f * cupRingR[(cupPos - 207) and 511]
                            // Warm wooden absorption low-pass (~3.2 kHz)
                            woodLpL += 0.34f * (rawL - woodLpL)
                            woodLpR += 0.34f * (rawR - woodLpR)
                            l = (l + woodLpL * cw) * 0.92f
                            r = (r + woodLpR * cw) * 0.92f
                        }
                        CupAcoustics.NONE -> {}
                    }
                    cupPos = (cupPos + 1) and 511
                }

                // 4. Vacuum-Tube 2nd-Order Harmonic Sheen (HE 90 / HE 1) + DC Blocker
                if (tubeK > 0f) {
                    val yl = l + tubeK * l * l - 0.18f * tubeK * l * l * l
                    val yr = r + tubeK * r * r - 0.18f * tubeK * r * r * r
                    dcStateL = yl - dcPrevInL + 0.9984f * dcStateL
                    dcPrevInL = yl
                    dcStateR = yr - dcPrevInR + 0.9984f * dcStateR
                    dcPrevInR = yr
                    l = dcStateL; r = dcStateR
                }

                // 5. Optional M/S Stereo Width (combines preset open-back width + user slider)
                if (doWidth) {
                    val m = 0.5f * (l + r) * midG
                    val s = 0.5f * (l - r) * sideG
                    l = m + s; r = m - s
                }

                // 6. Soft Brickwall Limiter (prevents any digital clipping distortion)
                buf[i * 2] = softLimit(l)
                buf[i * 2 + 1] = softLimit(r)
            }
        }
    }

    private fun softLimit(x: Float): Float {
        if (x > 0.92f) return 0.92f + 0.07f * tanh((x - 0.92f) / 0.07f)
        if (x < -0.92f) return -0.92f + 0.07f * tanh((x + 0.92f) / 0.07f)
        return x
    }

    private fun runPartitionedBlock() {
        val fLRe = fdlLRe[fdlIdx]; val fLIm = fdlLIm[fdlIdx]
        val fRRe = fdlRRe[fdlIdx]; val fRIm = fdlRIm[fdlIdx]
        for (k in 0 until blockSize) {
            fLRe[k] = inAccL[k]; fLIm[k] = 0f
            fRRe[k] = inAccR[k]; fRIm[k] = 0f
        }
        for (k in blockSize until fftSize) {
            fLRe[k] = 0f; fLIm[k] = 0f
            fRRe[k] = 0f; fRIm[k] = 0f
        }
        fftInPlace(fLRe, fLIm, inverse = false)
        fftInPlace(fRRe, fRIm, inverse = false)

        accLRe.fill(0f); accLIm.fill(0f); accRRe.fill(0f); accRIm.fill(0f)
        for (p in 0 until numParts) {
            val slot = (fdlIdx - p + numParts) % numParts
            val xLR = fdlLRe[slot]; val xLI = fdlLIm[slot]
            val xRR = fdlRRe[slot]; val xRI = fdlRIm[slot]
            val llR = hLLRe[p]; val llI = hLLIm[p]; val lrR = hLRRe[p]; val lrI = hLRIm[p]
            val rlR = hRLRe[p]; val rlI = hRLIm[p]; val rrR = hRRRe[p]; val rrI = hRRIm[p]
            for (k in 0 until fftSize) {
                accLRe[k] += (xLR[k] * llR[k] - xLI[k] * llI[k]) + (xRR[k] * rlR[k] - xRI[k] * rlI[k])
                accLIm[k] += (xLR[k] * llI[k] + xLI[k] * llR[k]) + (xRR[k] * rlI[k] + xRI[k] * rlR[k])
                accRRe[k] += (xLR[k] * lrR[k] - xLI[k] * lrI[k]) + (xRR[k] * rrR[k] - xRI[k] * rrI[k])
                accRIm[k] += (xLR[k] * lrI[k] + xLI[k] * lrR[k]) + (xRR[k] * rrI[k] + xRI[k] * rrR[k])
            }
        }
        fftInPlace(accLRe, accLIm, inverse = true)
        fftInPlace(accRRe, accRIm, inverse = true)

        for (k in 0 until blockSize) {
            outBlkL[k] = accLRe[k] + ovlL[k]
            ovlL[k] = accLRe[k + blockSize]
            outBlkR[k] = accRRe[k] + ovlR[k]
            ovlR[k] = accRRe[k + blockSize]
        }
        fdlIdx = (fdlIdx + 1) % numParts
    }

    private fun fftInPlace(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = fftSize
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val step = n / len
            for (i in 0 until n step len) {
                var idx = 0
                for (j in 0 until half) {
                    val wr = cosTable[idx]
                    val wi = if (inverse) -sinTable[idx] else sinTable[idx]
                    val uR = re[i + j]; val uI = im[i + j]
                    val vR = re[i + j + half] * wr - im[i + j + half] * wi
                    val vI = re[i + j + half] * wi + im[i + j + half] * wr
                    re[i + j] = uR + vR; im[i + j] = uI + vI
                    re[i + j + half] = uR - vR; im[i + j + half] = uI - vI
                    idx += step
                }
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1f / n
            for (i in 0 until n) { re[i] *= invN; im[i] *= invN }
        }
    }
}
