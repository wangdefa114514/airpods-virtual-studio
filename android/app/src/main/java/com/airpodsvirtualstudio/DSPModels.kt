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
        "Sennheiser HD 800 S", "开放式声场之王 · 斜置单元",
        "真实低频自然滚降 + 2kHz 纵深退远凹(-4.5dB) + 5.8kHz 厅堂解析峰 + 斜置大耳罩宽场",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 58.0, -5.2, 0.68),
            BiquadSpec(BiquadType.PEAKING, 125.0, +1.8, 0.95),
            BiquadSpec(BiquadType.PEAKING, 1950.0, -4.5, 1.35),
            BiquadSpec(BiquadType.PEAKING, 3500.0, +1.6, 1.60),
            BiquadSpec(BiquadType.PEAKING, 5800.0, +4.8, 2.80),
            BiquadSpec(BiquadType.HIGH_SHELF, 10500.0, +3.2, 0.72)
        ),
        cupAcoustics = CupAcoustics.OPEN_ANGLED_WIDE,
        nativeWidthPct = 116,
        tubeDriveDb = -120.0,
        isOpenBack = true
    ),
    HE90(
        "Sennheiser HE 90 (大奥一代)", "传奇静电 + HEV 90 胆放",
        "温暖丝滑胆味中低频(+3.2dB) + 柔和不刺耳上中频 + 飘逸静电空气感 + 可闻胆放偶次谐波",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 70.0, -1.8, 0.70),
            BiquadSpec(BiquadType.PEAKING, 220.0, +3.2, 0.85),
            BiquadSpec(BiquadType.PEAKING, 1450.0, -2.4, 1.25),
            BiquadSpec(BiquadType.PEAKING, 2900.0, +1.4, 1.50),
            BiquadSpec(BiquadType.PEAKING, 6200.0, -2.6, 1.85),
            BiquadSpec(BiquadType.HIGH_SHELF, 11000.0, +4.5, 0.72)
        ),
        cupAcoustics = CupAcoustics.ELECTROSTATIC_OPEN,
        nativeWidthPct = 112,
        tubeDriveDb = -30.0, // Audible warm triode 2nd-harmonic sheen (~3.1% at 0dBFS, ~0.8% normal music)
        isOpenBack = true
    ),
    HE1(
        "Sennheiser HE 1 (大奥二代)", "终极旗舰 · 20Hz 权威极低频",
        "20Hz 权威平直深潜(+4.5dB) + 极净贵气中高频 + 宏大静电透明声场 + 极微暖胆味",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 85.0, +4.5, 0.68),
            BiquadSpec(BiquadType.PEAKING, 210.0, +0.9, 1.00),
            BiquadSpec(BiquadType.PEAKING, 2150.0, -2.0, 1.40),
            BiquadSpec(BiquadType.PEAKING, 4200.0, +1.8, 1.75),
            BiquadSpec(BiquadType.HIGH_SHELF, 10200.0, +3.8, 0.75)
        ),
        cupAcoustics = CupAcoustics.ELECTROSTATIC_OPEN,
        nativeWidthPct = 110,
        tubeDriveDb = -38.0, // Subtle ultra-clean Class-A tube warmth
        isOpenBack = true
    ),
    R10_LIGHT(
        "Sony MDR-R10 (少低频版)", "动圈之王 · 榉木毒人中频",
        "强烈低频滚降(-6.8dB) + 850–2100Hz 传奇榉木人声光泽(+5.0dB) + 可闻木碗腔体微共鸣",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 82.0, -6.8, 0.72),
            BiquadSpec(BiquadType.PEAKING, 210.0, +1.5, 1.00),
            BiquadSpec(BiquadType.PEAKING, 900.0, +5.0, 1.05),
            BiquadSpec(BiquadType.PEAKING, 2200.0, +2.8, 1.45),
            BiquadSpec(BiquadType.PEAKING, 4700.0, -4.2, 1.80),
            BiquadSpec(BiquadType.HIGH_SHELF, 9600.0, +3.2, 0.80)
        ),
        cupAcoustics = CupAcoustics.ZELKOVA_WOOD,
        nativeWidthPct = 108,
        tubeDriveDb = -120.0,
        isOpenBack = false
    ),
    R10_HEAVY(
        "Sony MDR-R10 (多低频版)", "后期版 · 丰润木味厅堂",
        "丰润弹性低频(+4.2dB) + 经典榉木醇厚中频(+4.2dB) + 左右不对称榉木腔体微共鸣",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 95.0, +4.2, 0.70),
            BiquadSpec(BiquadType.PEAKING, 200.0, +2.2, 1.00),
            BiquadSpec(BiquadType.PEAKING, 920.0, +4.2, 1.10),
            BiquadSpec(BiquadType.PEAKING, 2200.0, +2.4, 1.45),
            BiquadSpec(BiquadType.PEAKING, 4900.0, -3.5, 1.80),
            BiquadSpec(BiquadType.HIGH_SHELF, 9800.0, +3.0, 0.80)
        ),
        cupAcoustics = CupAcoustics.ZELKOVA_WOOD,
        nativeWidthPct = 108,
        tubeDriveDb = -120.0,
        isOpenBack = false
    ),
    NEUTRAL(
        "AirPods Pro 3 纯净参考", "B&K 5128 扩散场拉平",
        "干净中性直出基准 · 用于 A/B 对比各款传奇旗舰耳机",
        listOf(BiquadSpec(BiquadType.LOW_SHELF, 105.0, +1.0, 0.71)),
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
    var characterIntensityPct: Int = 100,   // 50%..150% headphone character strength
    var erbSmoothHf: Boolean = true,        // Regularized ERB-smoothed HF target (>4 kHz)
    var fecPinnaCouplingPct: Int = 65,      // 0%..100% Open-back FEC-PRTF pinna coupling compensation
    var hrirMode: HrirMode = HrirMode.KEMAR,
    var speaker: StudioSpeaker = StudioSpeaker.GENELEC_8351B,
    var treatment: RoomTreatment = RoomTreatment.PRO_MASTERING,
    var roomLength: Double = 5.4,
    var roomWidth: Double = 4.2,
    var roomHeight: Double = 2.9,
    var headYawDeg: Double = 0.0,
    var stereoWidthPct: Int = 100,
    // 4-14 kHz Individual Ear-Canal Sweep Peak/Notch Calibrator (Hirai 2024 / ECTF)
    var earPeak1Freq: Double = 7800.0,      // Primary occluded ear-canal standing wave peak (4000..14000 Hz)
    var earPeak1GainDb: Double = 0.0,       // -12.0..+6.0 dB
    var earPeak1Q: Double = 4.5,            // 1.5..10.0
    var earPeak2Freq: Double = 10600.0,     // Secondary pinna/canal dip or peak (4000..14000 Hz)
    var earPeak2GainDb: Double = 0.0,       // -12.0..+8.0 dB
    var earPeak2Q: Double = 3.0             // 1.5..10.0
) {
    fun activeFilters(): List<BiquadSpec> {
        val list = mutableListOf<BiquadSpec>()
        if (app3Comp) list.addAll(APP3_TO_DF)

        val intensity = characterIntensityPct / 100.0
        if (mode == AudioMode.HEADPHONE) {
            for (flt in headphonePreset.filters) {
                list.add(flt.scaled(intensity, erbSmoothHf))
            }
            // Open-Back FEC-PRTF Coupling Compensation (Møller / Lindau / Brinkmann):
            // Compensates the missing outer-pinna concha resonance (~4.8 kHz) & pinna notch (~7.6 kHz)
            // + open-air diffuse shimmer (~11.5 kHz) when simulating FEC open-back headphones on an IEM.
            if (headphonePreset.isOpenBack && fecPinnaCouplingPct > 0) {
                val fec = fecPinnaCouplingPct / 100.0
                list.add(BiquadSpec(BiquadType.PEAKING, 4600.0, +2.0 * fec, 1.35))
                list.add(BiquadSpec(BiquadType.PEAKING, 7500.0, -3.0 * fec, 2.20))
                list.add(BiquadSpec(BiquadType.HIGH_SHELF, 11800.0, +1.8 * fec, 0.75))
            }
        } else {
            list.addAll(speaker.onAxis)
        }

        // Individual 4-14 kHz Ear-Canal Resonance Calibration (applied LAST, never ERB-smoothed!)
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
        val APP3_TO_DF = listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 82.0, -2.6, 0.71),
            BiquadSpec(BiquadType.PEAKING, 170.0, -1.4, 1.15),
            BiquadSpec(BiquadType.PEAKING, 450.0, +0.6, 1.30),
            BiquadSpec(BiquadType.PEAKING, 2900.0, +1.1, 1.70),
            BiquadSpec(BiquadType.PEAKING, 5800.0, -1.5, 2.80),
            BiquadSpec(BiquadType.PEAKING, 8400.0, +1.2, 2.40),
            BiquadSpec(BiquadType.HIGH_SHELF, 12000.0, +0.4, 0.80)
        )
    }
}
