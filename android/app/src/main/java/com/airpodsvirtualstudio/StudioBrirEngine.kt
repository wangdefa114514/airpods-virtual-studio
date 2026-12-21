package com.airpodsvirtualstudio

import kotlin.math.*

data class TrueStereoBRIR(
    val ll: FloatArray,
    val lr: FloatArray,
    val rl: FloatArray,
    val rr: FloatArray,
    val rt60_1kHz: Double
)

object StudioBrirEngine {
    fun computeRt60(cfg: DSPConfig): Double {
        val L = cfg.roomLength; val W = cfg.roomWidth; val H = cfg.roomHeight
        val tr = cfg.treatment
        val V = L * W * H
        val areas = doubleArrayOf(W * H, W * H, L * H, L * H, L * W, L * W)
        val alphas = doubleArrayOf(tr.f, tr.b, tr.l, tr.r, tr.fl, tr.ce)
        val S = areas.sum()
        var aBar = 0.0
        for (i in 0 until 6) aBar += areas[i] * alphas[i]
        aBar = (aBar / S).coerceIn(0.05, 0.92)
        return (0.161 * V) / max(-S * ln(1.0 - aBar) + 4.0 * 0.0012 * V, 1e-5)
    }

    fun generate(cfg: DSPConfig, hrirEngine: KemarHrirEngine, fs: Double = 48000.0): TrueStereoBRIR {
        val L = cfg.roomLength; val W = cfg.roomWidth; val H = cfg.roomHeight
        val tr = cfg.treatment
        val rt60 = computeRt60(cfg)
        // Cap at 16384 samples (~341ms) for silky real-time mobile convolution
        val irLen = ((rt60 * 1.25 + 0.08) * fs).roundToInt().coerceIn(8192, 16384)
        val earZ = min(1.22, H * 0.45)
        val lisX = W * 0.5; val lisY = L * 0.62
        val tri = minOf(W * 0.54, L * 0.40, 2.35)
        val spkY = max(0.55, lisY - tri * 0.78)
        val spkLX = max(0.35, W * 0.5 - tri * 0.52)
        val spkRX = min(W - 0.35, W * 0.5 + tri * 0.52)
        val yawRad = Math.toRadians(cfg.headYawDeg)
        val c = 343.0
        val orderMax = 3
        val offAxisCut = cfg.speaker.offAxisCut

        fun injectHrir(dest: DoubleArray, hrir: FloatArray, exactDelay: Double, gain: Double, lpfHz: Double) {
            val idx0 = floor(exactDelay).toInt()
            val frac = exactDelay - idx0
            val nTaps = hrir.size
            if (idx0 < 0 || idx0 + nTaps + 2 >= irLen) return
            val useLp = lpfHz < fs * 0.42
            val p = if (useLp) exp(-1.0 / (fs / (2.0 * PI * max(600.0, lpfHz)))) else 0.0
            var stLp = 0.0
            for (k in 0 until nTaps) {
                var v = hrir[k] * gain
                if (useLp) { stLp = (1.0 - p) * v + p * stLp; v = stLp }
                dest[idx0 + k] += v * (1.0 - frac)
                dest[idx0 + k + 1] += v * frac
            }
        }

        fun renderOne(sx: Double, sy: Double, sz: Double, isLeftSpk: Boolean, seedInit: Long): Pair<DoubleArray, DoubleArray> {
            val earL = DoubleArray(irLen); val earR = DoubleArray(irLen)
            val dDist = sqrt((sx - lisX).pow(2) + (sy - lisY).pow(2) + (sz - earZ).pow(2))
            val tRef = dDist / c

            for (ix in -orderMax..orderMax) {
                for (iy in -orderMax..orderMax) {
                    for (iz in -orderMax..orderMax) {
                        val ord = abs(ix) + abs(iy) + abs(iz)
                        if (ord > orderMax) continue
                        val imgX = ix * W + if (ix % 2 != 0) W - sx else sx
                        val imgY = iy * L + if (iy % 2 != 0) L - sy else sy
                        val imgZ = iz * H + if (iz % 2 != 0) H - sz else sz
                        val vx = imgX - lisX; val vy = imgY - lisY; val vz = imgZ - earZ
                        val dist = sqrt(vx * vx + vy * vy + vz * vz)
                        if (dist < 0.2) continue
                        val delayS = dist / c - tRef + 0.002
                        if (delayS < 0.0) continue

                        val az = atan2(vx, -vy) - yawRad
                        val el = atan2(vz, max(hypot(vx, vy), 1e-6))
                        val (hl, hr) = hrirEngine.getHrir(az, el, cfg.hrirMode, fs)

                        var gain = dDist / dist
                        var wallCut = 22000.0
                        if (ord > 0) {
                            val hf = abs(iy) / 2 + if (iy < 0 && abs(iy) % 2 == 1) 1 else 0
                            val hb = abs(iy) - hf
                            val hlW = abs(ix) / 2 + if (ix < 0 && abs(ix) % 2 == 1) 1 else 0
                            val hrW = abs(ix) - hlW
                            val hfl = abs(iz) / 2 + if (iz < 0 && abs(iz) % 2 == 1) 1 else 0
                            val hce = abs(iz) - hfl
                            gain *= sqrt(1.0 - tr.f).pow(hf) * sqrt(1.0 - tr.b).pow(hb) *
                                sqrt(1.0 - tr.l).pow(hlW) * sqrt(1.0 - tr.r).pow(hrW) *
                                sqrt(1.0 - tr.fl).pow(hfl) * sqrt(1.0 - tr.ce).pow(hce) *
                                (1.0 - 0.14 * tr.diff).pow(ord)
                            wallCut = min(offAxisCut, 14500.0 * 0.78.pow(ord))
                        }
                        // Li et al. (2018) contralateral early-reflection externalization boost
                        val cL = if (ord == 1 && !isLeftSpk) 1.25 else 1.0
                        val cR = if (ord == 1 && isLeftSpk) 1.25 else 1.0
                        val sign = if (ord % 2 == 1) -1.0 else 1.0
                        injectHrir(earL, hl, delayS * fs, sign * gain * cL, wallCut)
                        injectHrir(earR, hr, delayS * fs, sign * gain * cR, wallCut)
                    }
                }
            }

            var dirE = 0.0
            for (i in 0 until min(2048, irLen)) dirE += earL[i] * earL[i] + earR[i] * earR[i]
            dirE = sqrt(0.5 * dirE) + 1e-12
            val tailTargetE = dirE * (0.24 * sqrt(rt60 / 0.22)).coerceIn(0.10, 0.52)

            var s = seedInit and 0xFFFFFFFFL
            fun nextRand(): Double {
                s = (s * 1664525L + 1013904223L) and 0xFFFFFFFFL
                return (s.toDouble() / 4294967296.0) * 2.0 - 1.0
            }
            val onsetS = 0.042; val tau = max(rt60 / 6.907755, 0.025)
            for (ear in arrayOf(earL, earR)) {
                val tail = DoubleArray(irLen)
                var lp = 0.0; var tE = 0.0
                for (i in 0 until irLen) {
                    val t = i / fs
                    if (t < onsetS) continue
                    val envIn = min((t - onsetS) / 0.025, 1.0)
                    lp = lp * 0.58 + nextRand() * 0.42
                    val v = lp * envIn * envIn * exp(-(t - onsetS) / tau)
                    tail[i] = v; tE += v * v
                }
                val scale = tailTargetE / (sqrt(tE) + 1e-12)
                for (i in 0 until irLen) ear[i] += tail[i] * scale
            }
            return Pair(earL, earR)
        }

        val (ll, lr) = renderOne(spkLX, spkY, earZ, true, 42L)
        val (rl, rr) = renderOne(spkRX, spkY, earZ, false, 142L)

        var eL = 0.0; var eR = 0.0
        for (i in 0 until irLen) {
            eL += ll[i] * ll[i] + rl[i] * rl[i]
            eR += lr[i] * lr[i] + rr[i] * rr[i]
        }
        val norm = 0.86 / max(0.5 * (sqrt(eL) + sqrt(eR)), 1e-9)
        val fadeN = min((0.02 * fs).toInt(), irLen / 10)

        val fLL = FloatArray(irLen); val fLR = FloatArray(irLen)
        val fRL = FloatArray(irLen); val fRR = FloatArray(irLen)
        for (i in 0 until irLen) {
            var g = norm
            if (i >= irLen - fadeN) g *= 0.5 * (1.0 + cos(PI * (i - (irLen - fadeN)) / fadeN))
            fLL[i] = (ll[i] * g).toFloat(); fLR[i] = (lr[i] * g).toFloat()
            fRL[i] = (rl[i] * g).toFloat(); fRR[i] = (rr[i] * g).toFloat()
        }
        return TrueStereoBRIR(fLL, fLR, fRL, fRR, rt60)
    }
}
