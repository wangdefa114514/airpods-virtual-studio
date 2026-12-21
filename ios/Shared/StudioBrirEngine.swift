import Foundation

public struct TrueStereoBRIR: Sendable {
    public let ll: [Float]
    public let lr: [Float]
    public let rl: [Float]
    public let rr: [Float]
    public let sampleRate: Double
    public let rt60_1kHz: Double
}

/// Paper-grade Parametric Virtual Studio BRIR Generator:
/// - MIT KEMAR 48 kHz Diffuse-Field HRIRs (Primary) / Brown & Duda 1998 (Fallback)
/// - 3D Shoebox Image Source Method (up to 3rd order) + Eyring RT60 diffuse tail
/// - Li et al. (2018) / PMC13451706 contralateral 1st-order early-reflection externalization
public enum StudioBrirEngine {
    public static func speakerOnAxisFilters(_ speaker: StudioSpeakerID) -> [BiquadSpec] {
        switch speaker {
        case .genelec8351b:
            return [
                BiquadSpec(.highPass, 34.0, 0.0, 0.71),
                BiquadSpec(.peaking,  55.0, +0.4, 1.40),
                BiquadSpec(.peaking,  3200.0, -0.3, 2.00),
            ]
        case .neumannKH120II:
            return [
                BiquadSpec(.highPass, 42.0, 0.0, 0.78),
                BiquadSpec(.peaking,  75.0, +0.5, 1.30),
                BiquadSpec(.peaking,  1800.0, +0.3, 1.80),
            ]
        case .yamahaNS10M:
            return [
                BiquadSpec(.highPass,  62.0, 0.0, 0.58),
                BiquadSpec(.lowShelf,  120.0, -2.8, 0.75),
                BiquadSpec(.peaking,   1550.0, +4.2, 1.15),
                BiquadSpec(.peaking,   3600.0, +1.5, 1.80),
                BiquadSpec(.highShelf, 10500.0, -2.5, 0.80),
            ]
        case .atcSCM25A:
            return [
                BiquadSpec(.highPass,  44.0, 0.0, 0.71),
                BiquadSpec(.peaking,   95.0, +1.1, 1.10),
                BiquadSpec(.peaking,   900.0, +0.8, 1.20),
                BiquadSpec(.peaking,   2800.0, +0.4, 1.60),
                BiquadSpec(.highShelf, 11000.0, -0.7, 0.80),
            ]
        }
    }

    private static func speakerOffAxisCutoff(_ speaker: StudioSpeakerID) -> Double {
        switch speaker {
        case .genelec8351b: return 6800.0
        case .neumannKH120II: return 5600.0
        case .yamahaNS10M: return 4200.0
        case .atcSCM25A: return 6000.0
        }
    }

    private static func treatmentAlphas(_ t: RoomTreatmentID) -> (f: Double, b: Double, l: Double, r: Double, fl: Double, ce: Double, diff: Double) {
        switch t {
        case .proMasteringRoom:  return (0.55, 0.41, 0.53, 0.53, 0.27, 0.55, 0.55)
        case .mixingControlRoom: return (0.44, 0.33, 0.43, 0.43, 0.23, 0.45, 0.40)
        case .hifiLivingRoom:    return (0.25, 0.29, 0.25, 0.25, 0.29, 0.16, 0.30)
        }
    }

    public static func generateBRIR(config: SharedDSPConfig, sampleRate fs: Double = 48000.0) -> TrueStereoBRIR {
        let L = config.roomLengthM, W = config.roomWidthM, H = config.roomHeightM
        let tr = treatmentAlphas(config.treatment)
        let V = L * W * H
        let areas = [W * H, W * H, L * H, L * H, L * W, L * W]
        let S = areas.reduce(0.0, +)
        let alphas = [tr.f, tr.b, tr.l, tr.r, tr.fl, tr.ce]
        let aBar = min(max(zip(areas, alphas).map(*).reduce(0.0, +) / S, 0.05), 0.92)
        let rt60_1k = (0.161 * V) / max(-S * log(1.0 - aBar) + 4.0 * 0.0012 * V, 1e-5)

        // Cap IR length at 16384 samples (~341 ms) for ultra-low-CPU real-time convolution on iOS
        let irLen = min(16384, max(8192, Int((rt60_1k * 1.35 + 0.08) * fs)))
        let earZ = min(1.22, H * 0.45)
        let lis = (x: W * 0.5, y: L * 0.62, z: earZ)
        let tri = min(W * 0.54, L * 0.40, 2.35)
        let spkY = max(0.55, lis.y - tri * 0.78)
        let spkL = (x: max(0.35, W * 0.5 - tri * 0.52), y: spkY, z: earZ)
        let spkR = (x: min(W - 0.35, W * 0.5 + tri * 0.52), y: spkY, z: earZ)
        let yawRad = config.headYawDeg * Double.pi / 180.0
        let c = 343.0
        let orderMax = 3
        let offAxisCut = speakerOffAxisCutoff(config.speaker)
        let hrirBank = KemarHrirEngine.shared

        func injectHrir(_ dest: inout [Double], _ hrir: [Float], _ exactDelay: Double, _ gain: Double, _ lpfHz: Double) {
            let idx0 = Int(floor(exactDelay))
            let frac = exactDelay - Double(idx0)
            let nTaps = hrir.count
            guard idx0 >= 0 && idx0 + nTaps + 2 < irLen else { return }
            let useLp = lpfHz < fs * 0.42
            let p = useLp ? exp(-1.0 / (fs / (2.0 * Double.pi * max(600.0, lpfHz)))) : 0.0
            var stLp = 0.0
            for k in 0..<nTaps {
                var v = Double(hrir[k]) * gain
                if useLp { stLp = (1.0 - p) * v + p * stLp; v = stLp }
                dest[idx0 + k] += v * (1.0 - frac)
                dest[idx0 + k + 1] += v * frac
            }
        }

        func renderOne(_ spkPos: (x: Double, y: Double, z: Double), isLeftSpk: Bool, seedInit: UInt32) -> ([Double], [Double]) {
            var earL = [Double](repeating: 0.0, count: irLen)
            var earR = [Double](repeating: 0.0, count: irLen)
            let dDist = sqrt(pow(spkPos.x - lis.x, 2) + pow(spkPos.y - lis.y, 2) + pow(spkPos.z - lis.z, 2))
            let tRef = dDist / c

            for ix in -orderMax...orderMax {
                for iy in -orderMax...orderMax {
                    for iz in -orderMax...orderMax {
                        let ord = abs(ix) + abs(iy) + abs(iz)
                        if ord > orderMax { continue }
                        let imgX = Double(ix) * W + (ix % 2 != 0 ? (W - spkPos.x) : spkPos.x)
                        let imgY = Double(iy) * L + (iy % 2 != 0 ? (L - spkPos.y) : spkPos.y)
                        let imgZ = Double(iz) * H + (iz % 2 != 0 ? (H - spkPos.z) : spkPos.z)
                        let vx = imgX - lis.x, vy = imgY - lis.y, vz = imgZ - lis.z
                        let dist = sqrt(vx * vx + vy * vy + vz * vz)
                        if dist < 0.2 { continue }
                        let delayS = dist / c - tRef + 0.002
                        if delayS < 0 { continue }

                        let az = atan2(vx, -vy) - yawRad
                        let el = atan2(vz, max(hypot(vx, vy), 1e-6))
                        let (hl, hr) = hrirBank.hrir(azimuthRad: az, elevationRad: el, engine: config.hrirEngine, sampleRate: fs)

                        var gain = dDist / dist
                        var wallCut = 22000.0
                        if ord > 0 {
                            let hf = abs(iy) / 2 + ((iy < 0 && abs(iy) % 2 == 1) ? 1 : 0)
                            let hb = abs(iy) - hf
                            let hlW = abs(ix) / 2 + ((ix < 0 && abs(ix) % 2 == 1) ? 1 : 0)
                            let hrW = abs(ix) - hlW
                            let hfl = abs(iz) / 2 + ((iz < 0 && abs(iz) % 2 == 1) ? 1 : 0)
                            let hce = abs(iz) - hfl
                            gain *= pow(sqrt(1.0 - tr.f), Double(hf))
                                  * pow(sqrt(1.0 - tr.b), Double(hb))
                                  * pow(sqrt(1.0 - tr.l), Double(hlW))
                                  * pow(sqrt(1.0 - tr.r), Double(hrW))
                                  * pow(sqrt(1.0 - tr.fl), Double(hfl))
                                  * pow(sqrt(1.0 - tr.ce), Double(hce))
                                  * pow(1.0 - 0.14 * tr.diff, Double(ord))
                            wallCut = min(offAxisCut, 14500.0 * pow(0.78, Double(ord)))
                        }

                        // Li et al. (2018) contralateral early-reflection externalization balance
                        let cL = (ord == 1 && !isLeftSpk) ? 1.25 : 1.0
                        let cR = (ord == 1 && isLeftSpk) ? 1.25 : 1.0
                        let sign = (ord % 2 == 1) ? -1.0 : 1.0
                        injectHrir(&earL, hl, delayS * fs, sign * gain * cL, wallCut)
                        injectHrir(&earR, hr, delayS * fs, sign * gain * cR, wallCut)
                    }
                }
            }

            // Direct L2 energy for invariant DRR late diffuse reverb scaling
            var dirE = 0.0
            for i in 0..<min(2048, irLen) { dirE += earL[i] * earL[i] + earR[i] * earR[i] }
            dirE = sqrt(0.5 * dirE) + 1e-12
            let tailTargetE = dirE * min(max(0.24 * sqrt(rt60_1k / 0.22), 0.10), 0.52)

            var s = seedInit
            func nextRand() -> Double {
                s = s &* 1664525 &+ 1013904223
                return (Double(s) / 4294967296.0) * 2.0 - 1.0
            }
            let onsetS = 0.042
            let tau = max(rt60_1k / 6.907755, 0.025)

            func addTail(_ ear: inout [Double]) {
                var tail = [Double](repeating: 0.0, count: irLen)
                var lp = 0.0, tE = 0.0
                for i in 0..<irLen {
                    let t = Double(i) / fs
                    if t < onsetS { continue }
                    let envIn = min((t - onsetS) / 0.025, 1.0)
                    lp = lp * 0.58 + nextRand() * 0.42
                    let v = lp * envIn * envIn * exp(-(t - onsetS) / tau)
                    tail[i] = v
                    tE += v * v
                }
                let scale = tailTargetE / (sqrt(tE) + 1e-12)
                for i in 0..<irLen { ear[i] += tail[i] * scale }
            }
            addTail(&earL)
            addTail(&earR)
            return (earL, earR)
        }

        let (ll, lr) = renderOne(spkL, isLeftSpk: true, seedInit: 42)
        let (rl, rr) = renderOne(spkR, isLeftSpk: false, seedInit: 142)

        var eL = 0.0, eR = 0.0
        for i in 0..<irLen {
            eL += ll[i] * ll[i] + rl[i] * rl[i]
            eR += lr[i] * lr[i] + rr[i] * rr[i]
        }
        let norm = 0.86 / max(0.5 * (sqrt(eL) + sqrt(eR)), 1e-9)
        let fadeN = min(Int(0.02 * fs), irLen / 10)

        var fLL = [Float](repeating: 0, count: irLen)
        var fLR = [Float](repeating: 0, count: irLen)
        var fRL = [Float](repeating: 0, count: irLen)
        var fRR = [Float](repeating: 0, count: irLen)
        for i in 0..<irLen {
            var g = norm
            if i >= irLen - fadeN {
                let x = Double(i - (irLen - fadeN)) / Double(fadeN)
                g *= 0.5 * (1.0 + cos(Double.pi * x))
            }
            fLL[i] = Float(ll[i] * g)
            fLR[i] = Float(lr[i] * g)
            fRL[i] = Float(rl[i] * g)
            fRR[i] = Float(rr[i] * g)
        }

        return TrueStereoBRIR(ll: fLL, lr: fLR, rl: fRL, rr: fRR, sampleRate: fs, rt60_1kHz: rt60_1k)
    }
}
