import Foundation

public enum BiquadType: String, Sendable {
    case peaking
    case lowShelf
    case highShelf
    case highPass
    case lowPass
}

public struct BiquadSpec: Sendable {
    public let type: BiquadType
    public let freq: Double
    public let gainDb: Double
    public let q: Double

    public init(_ type: BiquadType, _ freq: Double, _ gainDb: Double = 0.0, _ q: Double = 0.7071) {
        self.type = type
        self.freq = freq
        self.gainDb = gainDb
        self.q = q
    }

    /// Returns normalized RBJ coefficients [b0, b1, b2, a1, a2] for vDSP_biquad_CreateSetup.
    public func rbjCoefficients(sampleRate fs: Double = 48000.0) -> [Double] {
        let f0 = min(max(freq, 10.0), fs * 0.49)
        let qVal = max(q, 0.1)
        let w0 = 2.0 * Double.pi * f0 / fs
        let cosW0 = cos(w0)
        let sinW0 = sin(w0)
        let A = pow(10.0, gainDb / 40.0)
        let alpha = sinW0 / (2.0 * qVal)

        let b0, b1, b2, a0, a1, a2: Double
        switch type {
        case .peaking:
            b0 = 1.0 + alpha * A
            b1 = -2.0 * cosW0
            b2 = 1.0 - alpha * A
            a0 = 1.0 + alpha / A
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha / A
        case .lowShelf:
            let t = 2.0 * sqrt(A) * alpha
            b0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + t)
            b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0)
            b2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - t)
            a0 = (A + 1.0) + (A - 1.0) * cosW0 + t
            a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0)
            a2 = (A + 1.0) + (A - 1.0) * cosW0 - t
        case .highShelf:
            let t = 2.0 * sqrt(A) * alpha
            b0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + t)
            b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0)
            b2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - t)
            a0 = (A + 1.0) - (A - 1.0) * cosW0 + t
            a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0)
            a2 = (A + 1.0) - (A - 1.0) * cosW0 - t
        case .highPass:
            b0 = (1.0 + cosW0) / 2.0
            b1 = -(1.0 + cosW0)
            b2 = (1.0 + cosW0) / 2.0
            a0 = 1.0 + alpha
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha
        case .lowPass:
            b0 = (1.0 - cosW0) / 2.0
            b1 = 1.0 - cosW0
            b2 = (1.0 - cosW0) / 2.0
            a0 = 1.0 + alpha
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha
        }
        return [b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0]
    }
}

public struct HeadphoneProfileSpec: Sendable {
    public let id: HeadphonePresetID
    public let name: String
    public let subtitle: String
    public let filters: [BiquadSpec]
    public let hasWoodCupIR: Bool
    public let tubeSecondHarmonicDb: Double // <= -110 disables
}

public enum HeadphoneMuseum {
    /// AirPods Pro 3 (ANC On, B&K 5128 primed) inverse neutralization to Diffuse Field flat.
    public static let airPodsPro3ToDiffuseField: [BiquadSpec] = [
        BiquadSpec(.lowShelf,  82.0,    -2.6, 0.71),
        BiquadSpec(.peaking,   170.0,   -1.4, 1.15),
        BiquadSpec(.peaking,   450.0,   +0.6, 1.30),
        BiquadSpec(.peaking,   2900.0,  +1.1, 1.70),
        BiquadSpec(.peaking,   5800.0,  -1.5, 2.80),
        BiquadSpec(.peaking,   8400.0,  +1.2, 2.40),
        BiquadSpec(.highShelf, 12000.0, +0.4, 0.80),
    ]

    public static let profiles: [HeadphonePresetID: HeadphoneProfileSpec] = [
        .hd800s: HeadphoneProfileSpec(
            id: .hd800s,
            name: "Sennheiser HD 800 S",
            subtitle: "开放式声场参考 · 2kHz 纵深凹 + 5.6kHz 解析峰",
            filters: [
                BiquadSpec(.lowShelf,  65.0,    -1.6, 0.75),
                BiquadSpec(.peaking,   120.0,   +1.0, 1.00),
                BiquadSpec(.peaking,   1950.0,  -2.8, 1.45),
                BiquadSpec(.peaking,   3400.0,  +1.0, 1.80),
                BiquadSpec(.peaking,   5600.0,  +2.8, 3.00),
                BiquadSpec(.highShelf, 10500.0, +2.0, 0.75),
            ],
            hasWoodCupIR: false,
            tubeSecondHarmonicDb: -120.0
        ),
        .he90: HeadphoneProfileSpec(
            id: .he90,
            name: "Sennheiser HE 90 (大奥一代)",
            subtitle: "传奇静电 + HEV 90 胆放 (-62 dB 偶次谐波)",
            filters: [
                BiquadSpec(.lowShelf,  75.0,    +0.8, 0.72),
                BiquadSpec(.peaking,   240.0,   +1.0, 1.05),
                BiquadSpec(.peaking,   1650.0,  -1.2, 1.40),
                BiquadSpec(.peaking,   3100.0,  +0.6, 1.70),
                BiquadSpec(.peaking,   6200.0,  -0.8, 2.20),
                BiquadSpec(.highShelf, 11000.0, +2.4, 0.75),
            ],
            hasWoodCupIR: false,
            tubeSecondHarmonicDb: -62.0
        ),
        .he1: HeadphoneProfileSpec(
            id: .he1,
            name: "Sennheiser HE 1 (大奥二代)",
            subtitle: "20 Hz 平直极低频 · 贵气上中频 · -68 dB 微胆味",
            filters: [
                BiquadSpec(.lowShelf,  90.0,    +2.2, 0.71),
                BiquadSpec(.peaking,   210.0,   +0.4, 1.10),
                BiquadSpec(.peaking,   2200.0,  -1.1, 1.50),
                BiquadSpec(.peaking,   4200.0,  +0.7, 2.00),
                BiquadSpec(.highShelf, 10000.0, +2.0, 0.78),
            ],
            hasWoodCupIR: false,
            tubeSecondHarmonicDb: -68.0
        ),
        .sonyR10BassLight: HeadphoneProfileSpec(
            id: .sonyR10BassLight,
            name: "Sony MDR-R10 (少低频版)",
            subtitle: "动圈之王 · 榉木腔体微反射 · 空灵毒人中频",
            filters: [
                BiquadSpec(.lowShelf,  80.0,   -2.8, 0.75),
                BiquadSpec(.peaking,   180.0,  +0.8, 1.10),
                BiquadSpec(.peaking,   850.0,  +2.1, 1.25),
                BiquadSpec(.peaking,   2100.0, +1.3, 1.55),
                BiquadSpec(.peaking,   4800.0, -1.6, 2.10),
                BiquadSpec(.highShelf, 9500.0, +1.8, 0.85),
            ],
            hasWoodCupIR: true,
            tubeSecondHarmonicDb: -120.0
        ),
        .sonyR10BassHeavy: HeadphoneProfileSpec(
            id: .sonyR10BassHeavy,
            name: "Sony MDR-R10 (多低频版)",
            subtitle: "后期版 · 丰润低频 + 榉木厅堂中频光泽",
            filters: [
                BiquadSpec(.lowShelf,  95.0,   +2.4, 0.72),
                BiquadSpec(.peaking,   190.0,  +1.3, 1.05),
                BiquadSpec(.peaking,   880.0,  +1.9, 1.25),
                BiquadSpec(.peaking,   2150.0, +1.2, 1.55),
                BiquadSpec(.peaking,   5000.0, -1.4, 2.00),
                BiquadSpec(.highShelf, 9800.0, +1.8, 0.85),
            ],
            hasWoodCupIR: true,
            tubeSecondHarmonicDb: -120.0
        ),
        .neutralReference: HeadphoneProfileSpec(
            id: .neutralReference,
            name: "AirPods Pro 3 纯净参考",
            subtitle: "B&K 5128 扩散场拉平 · 零染色",
            filters: [BiquadSpec(.lowShelf, 105.0, +1.4, 0.71)],
            hasWoodCupIR: false,
            tubeSecondHarmonicDb: -120.0
        ),
    ]

    public static func activeFilters(for config: SharedDSPConfig) -> [BiquadSpec] {
        var list: [BiquadSpec] = []
        if config.airPodsPro3Comp {
            list.append(contentsOf: airPodsPro3ToDiffuseField)
        }
        if config.mode == .headphone, let profile = profiles[config.headphonePreset] {
            list.append(contentsOf: profile.filters)
        } else if config.mode == .studio {
            list.append(contentsOf: StudioBrirEngine.speakerOnAxisFilters(config.speaker))
        }
        if abs(config.cal6kDb) >= 0.05  { list.append(BiquadSpec(.peaking, 6000.0,  config.cal6kDb,  3.0)) }
        if abs(config.cal8kDb) >= 0.05  { list.append(BiquadSpec(.peaking, 8000.0,  config.cal8kDb,  3.0)) }
        if abs(config.cal10kDb) >= 0.05 { list.append(BiquadSpec(.peaking, 10000.0, config.cal10kDb, 3.0)) }
        return list
    }
}
