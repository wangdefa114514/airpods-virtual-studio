import Foundation

public enum VirtualAudioMode: String, Codable, CaseIterable, Sendable {
    case headphone = "headphone"
    case studio = "studio"
}

public enum HrirEngineType: String, Codable, CaseIterable, Sendable {
    case kemar = "kemar"
    case brownDuda = "brown_duda"
}

public enum HeadphonePresetID: String, Codable, CaseIterable, Identifiable, Sendable {
    case hd800s = "hd800s"
    case he90 = "he90"
    case he1 = "he1"
    case sonyR10BassLight = "sony_r10_bass_light"
    case sonyR10BassHeavy = "sony_r10_bass_heavy"
    case neutralReference = "neutral_reference"

    public var id: String { rawValue }
}

public enum StudioSpeakerID: String, Codable, CaseIterable, Identifiable, Sendable {
    case genelec8351b = "genelec_8351b"
    case neumannKH120II = "neumann_kh120ii"
    case yamahaNS10M = "yamaha_ns10m"
    case atcSCM25A = "atc_scm25a"

    public var id: String { rawValue }

    public var displayName: String {
        switch self {
        case .genelec8351b: return "Genelec 8351B (同轴三分频)"
        case .neumannKH120II: return "Neumann KH 120 II (近场)"
        case .yamahaNS10M: return "Yamaha NS-10M (白盆)"
        case .atcSCM25A: return "ATC SCM25A Pro (球顶中音)"
        }
    }
}

public enum RoomTreatmentID: String, Codable, CaseIterable, Identifiable, Sendable {
    case proMasteringRoom = "pro_mastering_room"
    case mixingControlRoom = "mixing_control_room"
    case hifiLivingRoom = "hifi_living_room"

    public var id: String { rawValue }

    public var displayName: String {
        switch self {
        case .proMasteringRoom: return "重度声学母带室 (RT60 ≈ 0.2s)"
        case .mixingControlRoom: return "LEDE 混音控制室 (RT60 ≈ 0.3s)"
        case .hifiLivingRoom: return "发烧友听音客厅 (RT60 ≈ 0.5s)"
        }
    }
}

public struct SharedDSPConfig: Codable, Equatable, Sendable {
    public var mode: VirtualAudioMode = .headphone
    public var bypass: Bool = false
    public var airPodsPro3Comp: Bool = true
    public var headphonePreset: HeadphonePresetID = .hd800s

    // Studio parameters
    public var hrirEngine: HrirEngineType = .kemar
    public var speaker: StudioSpeakerID = .genelec8351b
    public var treatment: RoomTreatmentID = .proMasteringRoom
    public var roomLengthM: Double = 5.4
    public var roomWidthM: Double = 4.2
    public var roomHeightM: Double = 2.9
    public var headTrackingEnabled: Bool = true
    public var headYawDeg: Double = 0.0

    // Personal ear-canal HpTF calibration (dB)
    public var cal6kDb: Double = 0.0
    public var cal8kDb: Double = 0.0
    public var cal10kDb: Double = 0.0

    // M/S stereo width (default 1.0 = Olive & Welti pure native width)
    public var stereoWidth: Double = 1.0

    public init() {}
}

public enum SharedIPC {
    public static let appGroupID = "group.com.airpodsvirtualstudio.shared"
    public static let protocolID = "com.airpodsvirtualstudio.protocol.dsp"
    public static let deviceUID = "com.airpodsvirtualstudio.device.main"
    public static let configKey = "virtual_studio_dsp_config_v1"
    public static let configChangedNotification = "com.airpodsvirtualstudio.configChanged"

    public static func save(_ config: SharedDSPConfig) {
        guard let defaults = UserDefaults(suiteName: appGroupID),
              let data = try? JSONEncoder().encode(config) else { return }
        defaults.set(data, forKey: configKey)
        CFNotificationCenterPostNotification(
            CFNotificationCenterGetDarwinNotifyCenter(),
            CFNotificationName(configChangedNotification as CFString),
            nil,
            nil,
            true
        )
    }

    public static func load() -> SharedDSPConfig {
        guard let defaults = UserDefaults(suiteName: appGroupID),
              let data = defaults.data(forKey: configKey),
              let cfg = try? JSONDecoder().decode(SharedDSPConfig.self, from: data) else {
            return SharedDSPConfig()
        }
        return cfg
    }
}
