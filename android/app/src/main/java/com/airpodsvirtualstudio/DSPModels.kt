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
}

enum class HeadphonePreset(
    val displayName: String,
    val tag: String,
    val desc: String,
    val filters: List<BiquadSpec>,
    val hasWoodCup: Boolean = false,
    val tubeDb: Double = -120.0
) {
    HD800S(
        "Sennheiser HD 800 S", "开放式声场参考",
        "2kHz 纵深凹 + 5.6kHz 解析峰 + 飘逸高频延伸",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 65.0, -1.6, 0.75),
            BiquadSpec(BiquadType.PEAKING, 120.0, +1.0, 1.00),
            BiquadSpec(BiquadType.PEAKING, 1950.0, -2.8, 1.45),
            BiquadSpec(BiquadType.PEAKING, 3400.0, +1.0, 1.80),
            BiquadSpec(BiquadType.PEAKING, 5600.0, +2.8, 3.00),
            BiquadSpec(BiquadType.HIGH_SHELF, 10500.0, +2.0, 0.75)
        )
    ),
    HE90(
        "Sennheiser HE 90 (大奥一代)", "传奇静电 + 胆放",
        "温润丝滑中频 + 飘逸静电空气感 + HEV 90 -62dB 胆味",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 75.0, +0.8, 0.72),
            BiquadSpec(BiquadType.PEAKING, 240.0, +1.0, 1.05),
            BiquadSpec(BiquadType.PEAKING, 1650.0, -1.2, 1.40),
            BiquadSpec(BiquadType.PEAKING, 3100.0, +0.6, 1.70),
            BiquadSpec(BiquadType.PEAKING, 6200.0, -0.8, 2.20),
            BiquadSpec(BiquadType.HIGH_SHELF, 11000.0, +2.4, 0.75)
        ),
        tubeDb = -62.0
    ),
    HE1(
        "Sennheiser HE 1 (大奥二代)", "终极参考旗舰",
        "20Hz 平直极低频 + 贵气上中频 + -68dB 极净微暖",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 90.0, +2.2, 0.71),
            BiquadSpec(BiquadType.PEAKING, 210.0, +0.4, 1.10),
            BiquadSpec(BiquadType.PEAKING, 2200.0, -1.1, 1.50),
            BiquadSpec(BiquadType.PEAKING, 4200.0, +0.7, 2.00),
            BiquadSpec(BiquadType.HIGH_SHELF, 10000.0, +2.0, 0.78)
        ),
        tubeDb = -68.0
    ),
    R10_LIGHT(
        "Sony MDR-R10 (少低频版)", "动圈之王 · 榉木腔体",
        "空灵毒人中频 + 左右不对称榉木木碗微反射 (1.3–4.3ms)",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 80.0, -2.8, 0.75),
            BiquadSpec(BiquadType.PEAKING, 180.0, +0.8, 1.10),
            BiquadSpec(BiquadType.PEAKING, 850.0, +2.1, 1.25),
            BiquadSpec(BiquadType.PEAKING, 2100.0, +1.3, 1.55),
            BiquadSpec(BiquadType.PEAKING, 4800.0, -1.6, 2.10),
            BiquadSpec(BiquadType.HIGH_SHELF, 9500.0, +1.8, 0.85)
        ),
        hasWoodCup = true
    ),
    R10_HEAVY(
        "Sony MDR-R10 (多低频版)", "后期版 · 丰润木味",
        "保留传奇榉木厅堂中频光泽 + 丰润温厚低频",
        listOf(
            BiquadSpec(BiquadType.LOW_SHELF, 95.0, +2.4, 0.72),
            BiquadSpec(BiquadType.PEAKING, 190.0, +1.3, 1.05),
            BiquadSpec(BiquadType.PEAKING, 880.0, +1.9, 1.25),
            BiquadSpec(BiquadType.PEAKING, 2150.0, +1.2, 1.55),
            BiquadSpec(BiquadType.PEAKING, 5000.0, -1.4, 2.00),
            BiquadSpec(BiquadType.HIGH_SHELF, 9800.0, +1.8, 0.85)
        ),
        hasWoodCup = true
    ),
    NEUTRAL(
        "AirPods Pro 3 纯净参考", "B&K 5128 扩散场拉平",
        "100% 保留原生声场宽度，仅做干净中性频响校准",
        listOf(BiquadSpec(BiquadType.LOW_SHELF, 105.0, +1.4, 0.71))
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
            BiquadSpec(BiquadType.LOW_SHELF, 120.0, -2.8, 0.75),
            BiquadSpec(BiquadType.PEAKING, 1550.0, +4.2, 1.15),
            BiquadSpec(BiquadType.PEAKING, 3600.0, +1.5, 1.8),
            BiquadSpec(BiquadType.HIGH_SHELF, 10500.0, -2.5, 0.8)
        ),
        4200.0
    ),
    ATC_SCM25A(
        "ATC SCM25A Pro (球顶中音)",
        listOf(
            BiquadSpec(BiquadType.HIGH_PASS, 44.0, 0.0, 0.71),
            BiquadSpec(BiquadType.PEAKING, 95.0, +1.1, 1.1),
            BiquadSpec(BiquadType.PEAKING, 900.0, +0.8, 1.2),
            BiquadSpec(BiquadType.PEAKING, 2800.0, +0.4, 1.6),
            BiquadSpec(BiquadType.HIGH_SHELF, 11000.0, -0.7, 0.8)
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
    var hrirMode: HrirMode = HrirMode.KEMAR,
    var speaker: StudioSpeaker = StudioSpeaker.GENELEC_8351B,
    var treatment: RoomTreatment = RoomTreatment.PRO_MASTERING,
    var roomLength: Double = 5.4,
    var roomWidth: Double = 4.2,
    var roomHeight: Double = 2.9,
    var headYawDeg: Double = 0.0,
    var stereoWidthPct: Int = 100,
    var cal6kDb: Double = 0.0,
    var cal8kDb: Double = 0.0,
    var cal10kDb: Double = 0.0
) {
    fun activeFilters(): List<BiquadSpec> {
        val list = mutableListOf<BiquadSpec>()
        if (app3Comp) list.addAll(APP3_TO_DF)
        if (mode == AudioMode.HEADPHONE) list.addAll(headphonePreset.filters)
        else list.addAll(speaker.onAxis)
        if (abs(cal6kDb) >= 0.05) list.add(BiquadSpec(BiquadType.PEAKING, 6000.0, cal6kDb, 3.0))
        if (abs(cal8kDb) >= 0.05) list.add(BiquadSpec(BiquadType.PEAKING, 8000.0, cal8kDb, 3.0))
        if (abs(cal10kDb) >= 0.05) list.add(BiquadSpec(BiquadType.PEAKING, 10000.0, cal10kDb, 3.0))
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
