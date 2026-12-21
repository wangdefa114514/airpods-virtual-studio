import Accelerate
import Foundation
import os

/// Hardware-accelerated, real-time safe DSP engine using Apple Accelerate (vDSP).
/// Supports:
///   - Cascaded RBJ Parametric EQ via vDSP_biquad
///   - Vacuum-tube 2nd-order harmonic shaper with DC blocker (HE 90 / HE 1)
///   - True-Stereo 2x2 Matrix BRIR Partitioned Overlap-Add Convolution (vDSP_fft_zrip)
///   - Optional M/S stereo width (default 1.0 = bit-exact native width)
///   - Loudness-matched Bypass A/B switching
public final class RealtimeDSPEngine: @unchecked Sendable {
    private let sampleRate: Double
    private let lock = OSAllocatedUnfairLock()

    private var config: SharedDSPConfig = SharedDSPConfig()
    private var preampLinear: Float = 0.75
    private var bypassMatchLinear: Float = 0.75
    private var tubeK: Float = 0.0
    private var dcStateL: Float = 0.0, dcStateR: Float = 0.0
    private var dcPrevInL: Float = 0.0, dcPrevInR: Float = 0.0

    // vDSP cascaded biquad state (L and R)
    private var biquadSetup: vDSP_biquad_Setup?
    private var biquadDelayL: [Float] = []
    private var biquadDelayR: [Float] = []

    // Uniformly Partitioned FFT Convolver (block = 512, FFT = 1024) for True-Stereo 2x2 BRIR
    private let blockSize = 512
    private let fftSize = 1024
    private let log2n: vDSP_Length = 10
    private let fftSetup: FFTSetup
    private var numPartitions: Int = 0
    private var hLLRe: [[Float]] = [], hLLIm: [[Float]] = []
    private var hLRRe: [[Float]] = [], hLRIm: [[Float]] = []
    private var hRLRe: [[Float]] = [], hRLIm: [[Float]] = []
    private var hRRRe: [[Float]] = [], hRRIm: [[Float]] = []

    // Input/Output overlap-add ring buffers for partitioned convolution
    private var fdlLRe: [[Float]] = [], fdlLIm: [[Float]] = []
    private var fdlRRe: [[Float]] = [], fdlRIm: [[Float]] = []
    private var fdlIndex: Int = 0
    private var inAccumL: [Float] = []
    private var inAccumR: [Float] = []
    private var inAccumPos: Int = 0
    private var outQueueL: [Float] = []
    private var outQueueR: [Float] = []
    private var overlapL: [Float] = []
    private var overlapR: [Float] = []

    public init(sampleRate: Double = 48000.0) {
        self.sampleRate = sampleRate
        self.fftSetup = vDSP_create_fftsetup(log2n, FFTRadix(kFFTRadix2))!
        self.inAccumL = [Float](repeating: 0, count: blockSize)
        self.inAccumR = [Float](repeating: 0, count: blockSize)
        self.overlapL = [Float](repeating: 0, count: blockSize)
        self.overlapR = [Float](repeating: 0, count: blockSize)
        apply(config: SharedDSPConfig(), rebuildBRIR: true)
    }

    deinit {
        if let setup = biquadSetup { vDSP_biquad_DestroySetup(setup) }
        vDSP_destroy_fftsetup(fftSetup)
    }

    public func apply(config newConfig: SharedDSPConfig, rebuildBRIR: Bool) {
        let filters = HeadphoneMuseum.activeFilters(for: newConfig)
        var coeffs: [Double] = []
        coeffs.reserveCapacity(filters.count * 5)
        for flt in filters {
            coeffs.append(contentsOf: flt.rbjCoefficients(sampleRate: sampleRate))
        }
        let newSetup: vDSP_biquad_Setup? = coeffs.isEmpty
            ? nil
            : vDSP_biquad_CreateSetup(coeffs, vDSP_Length(filters.count))

        // Conservative headroom preamp (-3.0 dB) + loudness-matched bypass
        let preampLin: Float = pow(10.0, -3.0 / 20.0)
        var newTubeK: Float = 0.0
        if newConfig.mode == .headphone,
           let prof = HeadphoneMuseum.profiles[newConfig.headphonePreset],
           prof.tubeSecondHarmonicDb > -110.0 {
            newTubeK = Float(2.0 * pow(10.0, prof.tubeSecondHarmonicDb / 20.0))
        }

        // Precompute BRIR FFT partitions off the audio thread when in Studio mode
        var brirParts: (Int, [[Float]], [[Float]], [[Float]], [[Float]], [[Float]], [[Float]], [[Float]], [[Float]])? = nil
        if newConfig.mode == .studio && (rebuildBRIR || numPartitions == 0) {
            let brir = StudioBrirEngine.generateBRIR(config: newConfig, sampleRate: sampleRate)
            brirParts = partitionBRIR(brir)
        }

        lock.withLock {
            if let old = self.biquadSetup { vDSP_biquad_DestroySetup(old) }
            self.biquadSetup = newSetup
            self.biquadDelayL = [Float](repeating: 0, count: max(2 * filters.count + 2, 4))
            self.biquadDelayR = [Float](repeating: 0, count: max(2 * filters.count + 2, 4))
            self.preampLinear = preampLin
            self.bypassMatchLinear = preampLin
            self.tubeK = newTubeK
            self.config = newConfig

            if let (nP, llR, llI, lrR, lrI, rlR, rlI, rrR, rrI) = brirParts {
                self.numPartitions = nP
                self.hLLRe = llR; self.hLLIm = llI
                self.hLRRe = lrR; self.hLRIm = lrI
                self.hRLRe = rlR; self.hRLIm = rlI
                self.hRRRe = rrR; self.hRRIm = rrI
                let half = fftSize / 2
                self.fdlLRe = Array(repeating: [Float](repeating: 0, count: half), count: nP)
                self.fdlLIm = Array(repeating: [Float](repeating: 0, count: half), count: nP)
                self.fdlRRe = Array(repeating: [Float](repeating: 0, count: half), count: nP)
                self.fdlRIm = Array(repeating: [Float](repeating: 0, count: half), count: nP)
                self.fdlIndex = 0
                self.inAccumPos = 0
                self.overlapL = [Float](repeating: 0, count: blockSize)
                self.overlapR = [Float](repeating: 0, count: blockSize)
            }
        }
    }

    private func partitionBRIR(_ brir: TrueStereoBRIR) -> (Int, [[Float]], [[Float]], [[Float]], [[Float]], [[Float]], [[Float]], [[Float]], [[Float]]) {
        let nP = (brir.ll.count + blockSize - 1) / blockSize
        let half = fftSize / 2
        func transform(_ ir: [Float]) -> ([[Float]], [[Float]]) {
            var reList: [[Float]] = [], imList: [[Float]] = []
            for p in 0..<nP {
                var block = [Float](repeating: 0, count: fftSize)
                let start = p * blockSize
                let count = min(blockSize, ir.count - start)
                if count > 0 { block.replaceSubrange(0..<count, with: ir[start..<(start + count)]) }
                var re = [Float](repeating: 0, count: half)
                var im = [Float](repeating: 0, count: half)
                block.withUnsafeBytes { raw in
                    let cpx = raw.bindMemory(to: DSPComplex.self)
                    re.withUnsafeMutableBufferPointer { reBuf in
                        im.withUnsafeMutableBufferPointer { imBuf in
                            var split = DSPSplitComplex(realp: reBuf.baseAddress!, imagp: imBuf.baseAddress!)
                            vDSP_ctoz(cpx.baseAddress!, 2, &split, 1, vDSP_Length(half))
                            vDSP_fft_zrip(fftSetup, &split, 1, log2n, FFTDirection(FFT_FORWARD))
                        }
                    }
                }
                reList.append(re)
                imList.append(im)
            }
            return (reList, imList)
        }
        let (llR, llI) = transform(brir.ll)
        let (lrR, lrI) = transform(brir.lr)
        let (rlR, rlI) = transform(brir.rl)
        let (rrR, rrI) = transform(brir.rr)
        return (nP, llR, llI, lrR, lrI, rlR, rlI, rrR, rrI)
    }

    /// Process stereo non-interleaved buffers in-place (audio-thread safe).
    public func process(left: UnsafeMutablePointer<Float>, right: UnsafeMutablePointer<Float>, frameCount: Int) {
        lock.withLock {
            if config.bypass {
                var g = bypassMatchLinear
                vDSP_vsmul(left, 1, &g, left, 1, vDSP_Length(frameCount))
                vDSP_vsmul(right, 1, &g, right, 1, vDSP_Length(frameCount))
                return
            }

            // 1. Apply Preamp
            var pre = preampLinear
            vDSP_vsmul(left, 1, &pre, left, 1, vDSP_Length(frameCount))
            vDSP_vsmul(right, 1, &pre, right, 1, vDSP_Length(frameCount))

            // 2. Apply True-Stereo BRIR Partitioned Convolution in Studio Mode
            if config.mode == .studio && numPartitions > 0 {
                processPartitionedConvolution(left: left, right: right, frameCount: frameCount)
            }

            // 3. Apply Cascaded vDSP Biquad PEQ (APP3 Comp + Target Headphone / Speaker + Ear Cal)
            if let setup = biquadSetup {
                vDSP_biquad(setup, &biquadDelayL, left, 1, left, 1, vDSP_Length(frameCount))
                vDSP_biquad(setup, &biquadDelayR, right, 1, right, 1, vDSP_Length(frameCount))
            }

            // 4. Optional Vacuum-Tube 2nd-Order Harmonic Sheen (HE 90 / HE 1) + 10Hz DC Blocker
            if tubeK > 0.0 {
                let k = tubeK
                let dcR: Float = 0.9987
                for i in 0..<frameCount {
                    let xl = left[i], xr = right[i]
                    let yl = xl + k * xl * xl - 0.15 * k * xl * xl * xl
                    let yr = xr + k * xr * xr - 0.15 * k * xr * xr * xr
                    dcStateL = yl - dcPrevInL + dcR * dcStateL
                    dcPrevInL = yl
                    dcStateR = yr - dcPrevInR + dcR * dcStateR
                    dcPrevInR = yr
                    left[i] = dcStateL
                    right[i] = dcStateR
                }
            }

            // 5. Optional M/S Stereo Width (1.0 = bypassed/bit-exact per Olive & Welti AES)
            let w = Float(config.stereoWidth)
            if abs(w - 1.0) > 0.01 {
                let midG = 1.0 / sqrt(0.5 + 0.5 * w * w)
                let sideG = w * midG
                for i in 0..<frameCount {
                    let m = 0.5 * (left[i] + right[i]) * midG
                    let s = 0.5 * (left[i] - right[i]) * sideG
                    left[i] = m + s
                    right[i] = m - s
                }
            }
        }
    }

    private func processPartitionedConvolution(
        left: UnsafeMutablePointer<Float>,
        right: UnsafeMutablePointer<Float>,
        frameCount: Int
    ) {
        let half = fftSize / 2
        let invScale = 1.0 / Float(2 * fftSize)

        for i in 0..<frameCount {
            inAccumL[inAccumPos] = left[i]
            inAccumR[inAccumPos] = right[i]
            if outQueueL.count > inAccumPos {
                left[i] = outQueueL[inAccumPos]
                right[i] = outQueueR[inAccumPos]
            }
            inAccumPos += 1

            if inAccumPos == blockSize {
                inAccumPos = 0
                // Forward FFT of L and R blocks into current FDL slot
                func fwdFFT(_ src: [Float], _ dstRe: inout [Float], _ dstIm: inout [Float]) {
                    var padded = [Float](repeating: 0, count: fftSize)
                    padded.replaceSubrange(0..<blockSize, with: src)
                    padded.withUnsafeBytes { raw in
                        let cpx = raw.bindMemory(to: DSPComplex.self)
                        dstRe.withUnsafeMutableBufferPointer { rB in
                            dstIm.withUnsafeMutableBufferPointer { iB in
                                var sp = DSPSplitComplex(realp: rB.baseAddress!, imagp: iB.baseAddress!)
                                vDSP_ctoz(cpx.baseAddress!, 2, &sp, 1, vDSP_Length(half))
                                vDSP_fft_zrip(fftSetup, &sp, 1, log2n, FFTDirection(FFT_FORWARD))
                            }
                        }
                    }
                }
                fwdFFT(inAccumL, &fdlLRe[fdlIndex], &fdlLIm[fdlIndex])
                fwdFFT(inAccumR, &fdlRRe[fdlIndex], &fdlRIm[fdlIndex])

                var accLRe = [Float](repeating: 0, count: half), accLIm = [Float](repeating: 0, count: half)
                var accRRe = [Float](repeating: 0, count: half), accRIm = [Float](repeating: 0, count: half)

                // True-Stereo 2x2 Frequency-Domain Multiply-Accumulate:
                // OutL = L*LL + R*RL, OutR = L*LR + R*RR
                for p in 0..<numPartitions {
                    let slot = (fdlIndex - p + numPartitions) % numPartitions
                    let xLR = fdlLRe[slot], xLI = fdlLIm[slot]
                    let xRR = fdlRRe[slot], xRI = fdlRIm[slot]
                    let llR = hLLRe[p], llI = hLLIm[p], lrR = hLRRe[p], lrI = hLRIm[p]
                    let rlR = hRLRe[p], rlI = hRLIm[p], rrR = hRRRe[p], rrI = hRRIm[p]
                    // DC & Nyquist (packed in index 0)
                    accLRe[0] += xLR[0] * llR[0] + xRR[0] * rlR[0]
                    accLIm[0] += xLI[0] * llI[0] + xRI[0] * rlI[0]
                    accRRe[0] += xLR[0] * lrR[0] + xRR[0] * rrR[0]
                    accRIm[0] += xLI[0] * lrI[0] + xRI[0] * rrI[0]
                    for k in 1..<half {
                        accLRe[k] += (xLR[k] * llR[k] - xLI[k] * llI[k]) + (xRR[k] * rlR[k] - xRI[k] * rlI[k])
                        accLIm[k] += (xLR[k] * llI[k] + xLI[k] * llR[k]) + (xRR[k] * rlI[k] + xRI[k] * rlR[k])
                        accRRe[k] += (xLR[k] * lrR[k] - xLI[k] * lrI[k]) + (xRR[k] * rrR[k] - xRI[k] * rrI[k])
                        accRIm[k] += (xLR[k] * lrI[k] + xLI[k] * lrR[k]) + (xRR[k] * rrI[k] + xRI[k] * rrR[k])
                    }
                }

                func invFFT(_ re: inout [Float], _ im: inout [Float], _ overlap: inout [Float]) -> [Float] {
                    var timeDom = [Float](repeating: 0, count: fftSize)
                    re.withUnsafeMutableBufferPointer { rB in
                        im.withUnsafeMutableBufferPointer { iB in
                            var sp = DSPSplitComplex(realp: rB.baseAddress!, imagp: iB.baseAddress!)
                            vDSP_fft_zrip(fftSetup, &sp, 1, log2n, FFTDirection(FFT_INVERSE))
                            timeDom.withUnsafeMutableBytes { raw in
                                let cpx = raw.bindMemory(to: DSPComplex.self)
                                vDSP_ztoc(&sp, 1, cpx.baseAddress!, 2, vDSP_Length(half))
                            }
                        }
                    }
                    var outBlock = [Float](repeating: 0, count: blockSize)
                    for k in 0..<blockSize {
                        outBlock[k] = timeDom[k] * invScale + overlap[k]
                        overlap[k] = timeDom[k + blockSize] * invScale
                    }
                    return outBlock
                }

                outQueueL = invFFT(&accLRe, &accLIm, &overlapL)
                outQueueR = invFFT(&accRRe, &accRIm, &overlapR)
                fdlIndex = (fdlIndex + 1) % numPartitions
            }
        }
    }
}
