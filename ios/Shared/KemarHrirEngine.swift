import Foundation

/// Loads the bundled 48 kHz MIT KEMAR Diffuse-Field HRIR dataset (Plan B)
/// with exact Brown & Duda (1998) spherical head + 5-tap pinna structural fallback (Plan A).
public final class KemarHrirEngine: @unchecked Sendable {
    public static let shared = KemarHrirEngine()

    public private(set) var isLoaded: Bool = false
    public private(set) var taps: Int = 140
    private var elevs: [Int] = []
    private var azByEl: [Int: [Int]] = [:]
    private var table: [Int: [Int: ([Float], [Float])]] = [:]

    private struct RawDataset: Decodable {
        let sample_rate: Int
        let taps: Int
        let scale: Double
        let elevations: [String: [String: String]]
    }

    private init() {
        loadBundledKemar()
    }

    private func loadBundledKemar() {
        guard let url = Bundle.main.url(forResource: "kemar_df_48k", withExtension: "json"),
              let data = try? Data(contentsOf: url),
              let raw = try? JSONDecoder().decode(RawDataset.self, from: data) else {
            isLoaded = false
            return
        }
        self.taps = raw.taps
        let scale = Float(raw.scale)
        var parsedTable: [Int: [Int: ([Float], [Float])]] = [:]
        var parsedElevs: [Int] = []
        var parsedAzByEl: [Int: [Int]] = [:]

        for (elStr, azMap) in raw.elevations {
            guard let el = Int(elStr) else { continue }
            parsedElevs.append(el)
            var azList: [Int] = []
            var azEntries: [Int: ([Float], [Float])] = [:]
            for (azStr, b64) in azMap {
                guard let az = Int(azStr), let bytes = Data(base64Encoded: b64) else { continue }
                var L = [Float](repeating: 0, count: raw.taps)
                var R = [Float](repeating: 0, count: raw.taps)
                bytes.withUnsafeBytes { ptr in
                    let i16 = ptr.bindMemory(to: Int16.self)
                    for i in 0..<raw.taps where (i * 2 + 1) < i16.count {
                        L[i] = (Float(Int16(littleEndian: i16[i * 2])) / 32767.0) * scale
                        R[i] = (Float(Int16(littleEndian: i16[i * 2 + 1])) / 32767.0) * scale
                    }
                }
                azEntries[az] = (L, R)
                azList.append(az)
            }
            azList.sort()
            parsedAzByEl[el] = azList
            parsedTable[el] = azEntries
        }

        parsedElevs.sort()
        self.elevs = parsedElevs
        self.azByEl = parsedAzByEl
        self.table = parsedTable
        self.isLoaded = !parsedElevs.isEmpty
    }

    public func hrir(
        azimuthRad: Double,
        elevationRad: Double,
        engine: HrirEngineType,
        sampleRate fs: Double = 48000.0
    ) -> ([Float], [Float]) {
        if engine == .kemar && isLoaded {
            return lookupKemar(azimuthRad: azimuthRad, elevationRad: elevationRad)
        }
        return brownDudaStructuralHrir(azimuthRad: azimuthRad, elevationRad: elevationRad, fs: fs)
    }

    private func lookupKemar(azimuthRad: Double, elevationRad: Double) -> ([Float], [Float]) {
        let azDeg = atan2(sin(azimuthRad), cos(azimuthRad)) * 180.0 / Double.pi
        let absAz = abs(azDeg)
        let elDeg = max(Double(elevs.first ?? -30), min(Double(elevs.last ?? 60), elevationRad * 180.0 / Double.pi))

        func lookupEl(_ el: Int) -> ([Float], [Float]) {
            guard let list = azByEl[el], let map = table[el] else {
                return ([Float](repeating: 0, count: taps), [Float](repeating: 0, count: taps))
            }
            if absAz <= Double(list[0]) { return map[list[0]]! }
            if absAz >= Double(list[list.count - 1]) { return map[list[list.count - 1]]! }
            var hi = 1
            while hi < list.count && Double(list[hi]) < absAz { hi += 1 }
            let loAz = list[hi - 1], hiAz = list[hi]
            let w = Float((absAz - Double(loAz)) / max(Double(hiAz - loAz), 1e-6))
            let (l0, r0) = map[loAz]!
            let (l1, r1) = map[hiAz]!
            var L = [Float](repeating: 0, count: taps)
            var R = [Float](repeating: 0, count: taps)
            for i in 0..<taps {
                L[i] = (1.0 - w) * l0[i] + w * l1[i]
                R[i] = (1.0 - w) * r0[i] + w * r1[i]
            }
            return (L, R)
        }

        let hl, hr: [Float]
        if elDeg <= Double(elevs[0]) {
            (hl, hr) = lookupEl(elevs[0])
        } else if elDeg >= Double(elevs[elevs.count - 1]) {
            (hl, hr) = lookupEl(elevs[elevs.count - 1])
        } else {
            var hi = 1
            while hi < elevs.count && Double(elevs[hi]) < elDeg { hi += 1 }
            let loEl = elevs[hi - 1], hiEl = elevs[hi]
            let we = Float((elDeg - Double(loEl)) / max(Double(hiEl - loEl), 1e-6))
            let (l0, r0) = lookupEl(loEl)
            let (l1, r1) = lookupEl(hiEl)
            var L = [Float](repeating: 0, count: taps)
            var R = [Float](repeating: 0, count: taps)
            for i in 0..<taps {
                L[i] = (1.0 - we) * l0[i] + we * l1[i]
                R[i] = (1.0 - we) * r0[i] + we * r1[i]
            }
            (hl, hr) = (L, R)
        }
        return azDeg < 0 ? (hr, hl) : (hl, hr)
    }

    /// Fallback (Plan A): Brown & Duda (1998) 1st-order pole-zero spherical head diffraction + 5-tap pinna echoes.
    public func brownDudaStructuralHrir(
        azimuthRad: Double,
        elevationRad: Double,
        fs: Double = 48000.0
    ) -> ([Float], [Float]) {
        let c = 343.0, headR = 0.0875
        let az = atan2(sin(azimuthRad), cos(azimuthRad))
        let absAz = abs(az)
        let itdMag = absAz <= Double.pi / 2.0
            ? (headR / c) * (absAz + sin(absAz))
            : (headR / c) * (Double.pi - absAz + sin(absAz))
        let itd = az >= 0 ? itdMag : -itdMag
        let dL = 22.0 + (itd > 0 ? itd * fs : 0.0)
        let dR = 22.0 + (itd < 0 ? -itd * fs : 0.0)

        func makeEar(_ delaySamp: Double, _ thetaRad: Double) -> [Float] {
            var x = [Double](repeating: 0, count: taps)
            var sum = 0.0
            for n in 0..<taps {
                let u = Double(n) - delaySamp
                let s = abs(u) < 1e-9 ? 1.0 : sin(Double.pi * u) / (Double.pi * u)
                let w = 0.5 - 0.5 * cos(2.0 * Double.pi * Double(n) / Double(taps - 1))
                x[n] = s * w
                sum += x[n]
            }
            if abs(sum) > 1e-9 { for n in 0..<taps { x[n] /= sum } }

            let alphaMin = 0.1
            let thetaMin = 150.0 * Double.pi / 180.0
            let alpha = max(alphaMin, min(2.0, (1.0 + alphaMin / 2.0) + (1.0 - alphaMin / 2.0) * cos(min(thetaRad, Double.pi) / thetaMin * Double.pi)))
            let w0 = c / headR
            let cf = 2.0 * fs
            let b0 = (cf * alpha + w0) / (cf + w0)
            let b1 = (w0 - cf * alpha) / (cf + w0)
            let a1 = (w0 - cf) / (cf + w0)

            var y = [Double](repeating: 0, count: taps)
            for n in 0..<taps {
                y[n] = b0 * x[n] + (n > 0 ? b1 * x[n - 1] - a1 * y[n - 1] : 0.0)
            }

            let elN = max(-1.0, min(1.0, elevationRad / (Double.pi / 2.0)))
            let echoes: [(Double, Double)] = [
                (0.11 + 0.04 * elN, 0.30),
                (0.19 - 0.03 * cos(az), -0.24),
                (0.29 + 0.05 * elN, 0.16),
                (0.41 - 0.04 * elN, -0.12),
                (0.54, 0.08),
            ]
            var out = y.map { Float($0) }
            for (dMs, amp) in echoes {
                let dIdx = Int((dMs / 1000.0 * fs).rounded())
                if dIdx >= 1 && dIdx < taps {
                    for n in dIdx..<taps {
                        out[n] += Float(y[n - dIdx] * amp * 0.52)
                    }
                }
            }
            return out
        }

        let dotR = max(-1.0, min(1.0, sin(az) * cos(elevationRad)))
        return (makeEar(dL, acos(-dotR)), makeEar(dR, acos(dotR)))
    }
}
