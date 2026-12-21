package com.airpodsvirtualstudio

import kotlin.math.*

enum class AudioMode { HEADPHONE, STUDIO }
enum class HrirMode { KEMAR, BROWN_DUDA }

enum class BiquadType { PEAKING, LOW_SHELF, HIGH_SHELF, HIGH_PASS, LOW_PASS }

data class BiquadSpec(
    val type: BiquadType,
    val freq: Double,
    val gainDb: Double = 0.0,
    val q: Double = 0.7071
) {
    /** Returns [b0, b1, b2, a1, a2] normalized RBJ Audio EQ Cookbook coefficients. */
    fun rbjCoeffs(fs: Double = 48000.0): DoubleArray {
        val f0 = freq.coerceIn(10.0, fs * 0.49)
        val qv = max(q, 0.1)
        val w0 = 2.0 * PI * f0 / fs
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val A = 10.0.pow(gainDb / 40.0)
        val alpha = sinW0 / (2.0 * qv)
        val b0: Double; val b1: Double; val b2: Double
        val a0: Double; val a1: Double; val a2: Double
        when (type) {
            BiquadType.PEAKING -> {
                b0 = 1.0 + alpha * A; b1 = -2.0 * cosW0; b2 = 1.0 - alpha * A
                a0 = 1.0 + alpha / A; a1 = -2.0 * cosW0; a2 = 1.0 - alpha / A
            }
            BiquadType.LOW_SHELF -> {
                val t = 2.0 * sqrt(A) * alpha
                b0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + t)
                b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0)
                b2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - t)
                a0 = (A + 1.0) + (A - 1.0) * cosW0 + t
                a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0)
                a2 = (A + 1.0) + (A - 1.0) * cosW0 - t
            }
            BiquadType.HIGH_SHELF -> {
                val t = 2.0 * sqrt(A) * alpha
                b0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + t)
                b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0)
                b2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - t)
                a0 = (A + 1.0) - (A - 1.0) * cosW0 + t
                a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0)
                a2 = (A + 1.0) - (A - 1.0) * cosW0 - t
            }
            BiquadType.HIGH_PASS -> {
                b0 = (1.0 + cosW0) / 2.0; b1 = -(1.0 + cosW0); b2 = (1.0 + cosW0) / 2.0
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha
            }
            BiquadType.LOW_PASS -> {
                b0 = (1.0 - cosW0) / 2.0; b1 = 1.0 - cosW0; b2 = (1.0 - cosW0) / 2.0
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha
            }
        }
        return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    fun magDbAt(f: Double, fs: Double = 48000.0): Double {
        val c = rbjCoeffs(fs)
        val w = 2.0 * PI * f / fs
        val cw = cos(w); val sw = sin(w)
        val c2w = cos(2.0 * w); val s2w = sin(2.0 * w)
        val nr = c[0] + c[1] * cw + c[2] * c2w
        val ni = -c[1] * sw - c[2] * s2w
        val dr = 1.0 + c[3] * cw + c[4] * c2w
        val di = -c[3] * sw - c[4] * s2w
        val mag2 = (nr * nr + ni * ni) / max(dr * dr + di * di, 1e-18)
        return 10.0 * log10(max(mag2, 1e-18))
    }

    fun scaled(intensity: Double, erbSmoothHf: Boolean): BiquadSpec {
        val g = gainDb * intensity
        // Regularized ERB-smoothed HF target (>4 kHz): prevents generic 5128 narrowband peaks
        // from colliding with individual human eardrum/pinna notches (Welti/Olive AES 9658; Hirai 2024).
        if (erbSmoothHf && freq >= 4000.0 && type == BiquadType.PEAKING && q > 1.35) {
            val erbQ = min(q, 1.35)
            // Preserve equivalent spectral energy when widening Q
            val energyPreservingGain = g * sqrt(erbQ / q)
            return copy(gainDb = energyPreservingGain, q = erbQ)
        }
        return copy(gainDb = g)
    }
}

enum class CupAcoustics { NONE, OPEN_ANGLED_WIDE, ELECTROSTATIC_OPEN, ZELKOVA_WOOD }

enum class HeadphonePreset(
    val displayName: String,
    val tag: String,
    val desc: String,
    val filters: List<BiquadSpec>,
    val cupAcoustics: CupAcoustics = CupAcoustics.NONE,
    val nativeWidthPct: Int = 100,
    val tubeDriveDb: Double = -120.0,
    val isOpenBack: Boolean = true
) {
    HD800S(
        "Sennheiser HD 800 S", "Oratory1990 GRAS 实测 · RMS 0.17dB",
        "实测低频滚降 + 1.7kHz/3.4kHz 凹 + 5.7kHz 亮峰 + 斜置大耳罩宽场微反射",
        listOf(
            BiquadSpec(BiquadType.PEAKING, 20.0, -2.56, 1.45),
            BiquadSpec(BiquadType.LOW_SHELF, 91.3, -5.49, 0.74),
            BiquadSpec(BiquadType.PEAKING, 218.3, +2.02, 0.87),
            BiquadSpec(BiquadType.PEAKING, 1718.0, -3.01, 1.75),
            BiquadSpec(BiquadType.PEAKING, 3449.4, -1.80, 2.30),
            BiquadSpec(BiquadType.PEAKING, 5655.4, +2.50, 2.54),
            BiquadSpec(BiquadType.PEAKING, 6950.7, +1.03, 1.76),
            BiquadSpec(BiquadType.HIGH_SHELF, 8200.0, +3.44, 0.82),
            BiquadSpec(BiquadType.PEAKING, 8898.1, -6.39, 2.51)
        ),
        cupAcoustics = CupAcoustics.OPEN_ANGLED_WIDE,
        nativeWidthPct = 114,
        tubeDriveDb = -120.0,
        isOpenBack = true
    ),
    HE90(
        "Sennheiser HE 90 (大奥一代)", "Oratory1990 GRAS 实测 · RMS 0.24dB",
        "实测开放静电低频自然滚降 + 3kHz 通透耳廓增益 + 5kHz 顺滑柔化 + HEV 90 胆味",
        listOf(
            BiquadSpec(BiquadType.PEAKING, 20.8, -2.79, 0.95),
            BiquadSpec(BiquadType.LOW_SHELF, 83.9, -5.94, 0.70),
            BiquadSpec(BiquadType.PEAKING, 100.6, -1.40, 2.01),
            BiquadSpec(BiquadType.PEAKING, 588.2, -1.10, 1.63),
            BiquadSpec(BiquadType.PEAKING, 1838.1, -2.14, 2.63),
            BiquadSpec(BiquadType.PEAKING, 2724.5, +0.69, 2.75),
            BiquadSpec(BiquadType.PEAKING, 3048.3, +2.36, 2.41),
            BiquadSpec(BiquadType.PEAKING, 4997.9, -2.27, 2.41),
            BiquadSpec(BiquadType.HIGH_SHELF, 9994.6, -2.51, 1.20)
        ),
        cupAcoustics = CupAcoustics.ELECTROSTATIC_OPEN,
        nativeWidthPct = 112,
        tubeDriveDb = -30.0,
        isOpenBack = true
    ),
    HE1(
        "Sennheiser HE 1 (大奥二代)", "Oratory1990 GRAS 实测 · RMS 0.25dB",
        "实测极度贴近 Harman 2018 参考 + 2.9kHz 华丽解析 + 静电空气感与极微暖胆味",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 74.6, -2.68, 0.64),
            BiquadSpec(BiquadType.PEAKING, 1074.6, +0.83, 3.36),
            BiquadSpec(BiquadType.PEAKING, 1576.7, -2.94, 1.78),
            BiquadSpec(BiquadType.PEAKING, 2018.9, -1.14, 3.73),
            BiquadSpec(BiquadType.PEAKING, 2925.3, +1.59, 2.57),
            BiquadSpec(BiquadType.PEAKING, 4357.8, -1.37, 2.53),
            BiquadSpec(BiquadType.PEAKING, 6141.2, +0.93, 3.27),
            BiquadSpec(BiquadType.HIGH_SHELF, 9266.4, +3.17, 0.71),
            BiquadSpec(BiquadType.PEAKING, 9272.4, -2.88, 2.79)
        ),
        cupAcoustics = CupAcoustics.ELECTROSTATIC_OPEN,
        nativeWidthPct = 110,
        tubeDriveDb = -38.0,
        isOpenBack = true
    ),
    MDR_R10(
        "Sony MDR-R10 (实测版)", "Oratory1990 GRAS 实测 · RMS 0.12dB",
        "实测强烈低频滚降 + 1.6kHz 突出中频 + 3.3kHz 深度退远凹 + 榉木腔体微共鸣",
        listOf(
            BiquadSpec(BiquadType.PEAKING, 25.0, -2.21, 1.08),
            BiquadSpec(BiquadType.PEAKING, 49.5, -3.12, 1.36),
            BiquadSpec(BiquadType.LOW_SHELF, 85.0, -11.45, 0.69),
            BiquadSpec(BiquadType.PEAKING, 446.6, -2.34, 1.01),
            BiquadSpec(BiquadType.PEAKING, 1585.3, +1.86, 1.52),
            BiquadSpec(BiquadType.PEAKING, 3310.2, -7.71, 1.51),
            BiquadSpec(BiquadType.PEAKING, 4416.8, -1.32, 3.50),
            BiquadSpec(BiquadType.PEAKING, 10068.8, -4.02, 3.22),
            BiquadSpec(BiquadType.HIGH_SHELF, 11800.0, -3.67, 0.82)
        ),
        cupAcoustics = CupAcoustics.ZELKOVA_WOOD,
        nativeWidthPct = 108,
        tubeDriveDb = -120.0,
        isOpenBack = false
    ),
    NEUTRAL(
        "AirPods Pro 3 纯净参考", "SoundGuys 5128 → JM-1 Harman",
        "按 SoundGuys B&K 5128 实测拉平至 JM-1 Harman 中性基准 (RMS 0.12dB)",
        emptyList(),
        cupAcoustics = CupAcoustics.NONE,
        nativeWidthPct = 100,
        tubeDriveDb = -120.0,
        isOpenBack = false
    )
}

enum class StudioSpeaker(val displayName: String, val onAxis: List<BiquadSpec>, val offAxisCut: Double) {
    GENELEC_8351B(
        "Genelec 8351B (同轴三分频)",
        listOf(
            BiquadSpec(BiquadType.HIGH_PASS, 34.0, 0.0, 0.71),
            BiquadSpec(BiquadType.PEAKING, 55.0, +0.4, 1.4),
            BiquadSpec(BiquadType.PEAKING, 3200.0, -0.3, 2.0)
        ),
        6800.0
    ),
    NEUMANN_KH120II(
        "Neumann KH 120 II (近场)",
        listOf(
            BiquadSpec(BiquadType.HIGH_PASS, 42.0, 0.0, 0.78),
            BiquadSpec(BiquadType.PEAKING, 75.0, +0.5, 1.3),
            BiquadSpec(BiquadType.PEAKING, 1800.0, +0.3, 1.8)
        ),
        5600.0
    ),
    YAMAHA_NS10M(
        "Yamaha NS-10M (白盆监听)",
        listOf(
            BiquadSpec(BiquadType.HIGH_PASS, 62.0, 0.0, 0.58),
            BiquadSpec(BiquadType.LOW_SHELF, 120.0, -3.5, 0.75),
            BiquadSpec(BiquadType.PEAKING, 1550.0, +5.0, 1.15),
            BiquadSpec(BiquadType.PEAKING, 3600.0, +1.8, 1.8),
            BiquadSpec(BiquadType.HIGH_SHELF, 10500.0, -3.0, 0.8)
        ),
        4200.0
    ),
    ATC_SCM25A(
        "ATC SCM25A Pro (球顶中音)",
        listOf(
            BiquadSpec(BiquadType.HIGH_PASS, 44.0, 0.0, 0.71),
            BiquadSpec(BiquadType.PEAKING, 95.0, +1.5, 1.1),
            BiquadSpec(BiquadType.PEAKING, 900.0, +1.2, 1.2),
            BiquadSpec(BiquadType.PEAKING, 2800.0, +0.6, 1.6),
            BiquadSpec(BiquadType.HIGH_SHELF, 11000.0, -0.8, 0.8)
        ),
        6000.0
    )
}

enum class RoomTreatment(
    val displayName: String,
    val f: Double, val b: Double, val l: Double, val r: Double, val fl: Double, val ce: Double, val diff: Double
) {
    PRO_MASTERING("重度声学母带室 (RT60≈0.2s)", 0.55, 0.41, 0.53, 0.53, 0.27, 0.55, 0.55),
    MIXING_CONTROL("LEDE 混音控制室 (RT60≈0.3s)", 0.44, 0.33, 0.43, 0.43, 0.23, 0.45, 0.40),
    HIFI_LIVING("发烧友听音客厅 (RT60≈0.5s)", 0.25, 0.29, 0.25, 0.25, 0.29, 0.16, 0.30)
}

data class DSPConfig(
    var mode: AudioMode = AudioMode.HEADPHONE,
    var bypass: Boolean = false,
    var app3Comp: Boolean = true,
    var headphonePreset: HeadphonePreset = HeadphonePreset.HD800S,
    var characterIntensityPct: Int = 100,
    var erbSmoothHf: Boolean = true,
    var fecPinnaCouplingPct: Int = 65,
    var hrirMode: HrirMode = HrirMode.KEMAR,
    var speaker: StudioSpeaker = StudioSpeaker.GENELEC_8351B,
    var treatment: RoomTreatment = RoomTreatment.PRO_MASTERING,
    var roomLength: Double = 5.4,
    var roomWidth: Double = 4.2,
    var roomHeight: Double = 2.9,
    var headYawDeg: Double = 0.0,
    var stereoWidthPct: Int = 100,
    var earPeak1Freq: Double = 7800.0,
    var earPeak1GainDb: Double = 0.0,
    var earPeak1Q: Double = 4.5,
    var earPeak2Freq: Double = 10600.0,
    var earPeak2GainDb: Double = 0.0,
    var earPeak2Q: Double = 3.0
) {
    fun activeFilters(): List<BiquadSpec> {
        val list = mutableListOf<BiquadSpec>()
        if (app3Comp) list.addAll(APP3_TO_DF)

        val intensity = characterIntensityPct / 100.0
        if (mode == AudioMode.HEADPHONE) {
            for (flt in headphonePreset.filters) {
                list.add(flt.scaled(intensity, erbSmoothHf))
            }
            if (headphonePreset.isOpenBack && fecPinnaCouplingPct > 0) {
                val fec = fecPinnaCouplingPct / 100.0
                list.add(BiquadSpec(BiquadType.PEAKING, 4600.0, +2.0 * fec, 1.35))
                list.add(BiquadSpec(BiquadType.PEAKING, 7500.0, -3.0 * fec, 2.20))
                list.add(BiquadSpec(BiquadType.HIGH_SHELF, 11800.0, +1.8 * fec, 0.75))
            }
        } else {
            list.addAll(speaker.onAxis)
        }

        if (abs(earPeak1GainDb) >= 0.05) {
            list.add(BiquadSpec(BiquadType.PEAKING, earPeak1Freq, earPeak1GainDb, earPeak1Q))
        }
        if (abs(earPeak2GainDb) >= 0.05) {
            list.add(BiquadSpec(BiquadType.PEAKING, earPeak2Freq, earPeak2GainDb, earPeak2Q))
        }
        return list
    }

    fun computePreampDb(filters: List<BiquadSpec> = activeFilters()): Double {
        var maxDb = 0.0
        for (i in 0 until 120) {
            val f = 20.0 * 1000.0.pow(i / 119.0)
            var sum = 0.0
            for (flt in filters) sum += flt.magDbAt(f)
            if (sum > maxDb) maxDb = sum
        }
        return -((maxDb + 0.5) * 100.0).roundToInt() / 100.0
    }

    companion object {
        // Fitted from SoundGuys B&K 5128 AirPods Pro 3rd Gen lab data -> B&K 5128 JM-1 with Harman filters (RMS = 0.12 dB)
        val APP3_TO_DF = listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 51.4, -0.55, 1.20),
            BiquadSpec(BiquadType.PEAKING, 128.9, +2.08, 1.29),
            BiquadSpec(BiquadType.PEAKING, 302.5, -1.38, 1.13),
            BiquadSpec(BiquadType.PEAKING, 1429.5, +1.50, 2.58),
            BiquadSpec(BiquadType.PEAKING, 2942.3, +0.82, 3.82),
            BiquadSpec(BiquadType.PEAKING, 3594.5, +4.61, 2.15),
            BiquadSpec(BiquadType.PEAKING, 6141.2, -2.62, 2.20),
            BiquadSpec(BiquadType.HIGH_SHELF, 7866.8, -1.10, 0.79),
            BiquadSpec(BiquadType.PEAKING, 9272.4, +2.03, 2.86)
        )
    }
}
