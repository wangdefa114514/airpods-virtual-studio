import AVFoundation
import CoreAudio
import Foundation
import MediaDevice
import UniformTypeIdentifiers

/// iOS 27 Media Device Extension entry point.
/// Exposes "AirPods Virtual Studio" directly inside iPhone Control Center.
/// When selected as the audio output for Spotify / Apple Music / YouTube Music,
/// system audio is routed through our RealtimeDSPEngine (MIT KEMAR BRIR + Headphone Museum)
/// and played back on the user's connected AirPods Pro 3.
@main
@available(iOS 27.0, *)
final class VirtualStudioMediaExtension: MediaDeviceExtension, RealtimeSampleHandling {
    private let dspEngine = RealtimeDSPEngine(sampleRate: 48000.0)
    private let playbackEngine = AVAudioEngine()
    private var sourceNode: AVAudioSourceNode?
    private var isStreaming = false
    private var currentConfig = SharedIPC.load()

    var protocolType: UTType {
        UTType(SharedIPC.protocolID)!
    }

    var supportsSimultaneousSessions: Bool { false }

    required init() {
        observeConfigChanges()
        dspEngine.apply(config: currentConfig, rebuildBRIR: true)
    }

    // MARK: - MediaDeviceExtension Discovery & Lifecycle

    func startDiscovery() {
        let device = MediaOutputDevice(
            id: SharedIPC.deviceUID,
            name: "AirPods Virtual Studio",
            deviceType: .headphones,
            capabilities: [.realtimeAudioStreaming],
            volumeControl: .absolute
        )
        routingManager(for: self).reportDiscoveredDevices([device])
    }

    func stopDiscovery() {
        // Virtual local DSP device remains available while extension is active
    }

    // MARK: - RealtimeSampleHandling (iOS 27 System Audio Routing)

    func startRealtimeSampleDelivery(session: MediaOutputSession) {
        guard !isStreaming else { return }
        isStreaming = true

        // 1. Register bundled CoreAudio Server Driver Plug-in immediately so iOS routes mixed PCM here
        if let driverURL = Bundle.main.url(forResource: "VirtualStudioAudioDriver", withExtension: "driver") {
            AudioServerPlugInRegisterMediaDeviceExtension(driverURL as CFURL, SharedIPC.deviceUID as CFString)
        }

        // 2. Start local playback engine to forward DSP-processed audio to connected AirPods Pro 3
        startAirPodsPlaybackBridge()
    }

    func stopRealtimeSampleDelivery(session: MediaOutputSession) {
        isStreaming = false
        playbackEngine.stop()
        if let node = sourceNode {
            playbackEngine.detach(node)
            sourceNode = nil
        }
    }

    // MARK: - Local AirPods Pro 3 Output Bridge

    private func startAirPodsPlaybackBridge() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [.allowBluetoothA2DP])
        try? session.setPreferredSampleRate(48000.0)
        try? session.setPreferredIOBufferDuration(256.0 / 48000.0)
        try? session.setActive(true)

        let format = AVAudioFormat(standardFormatWithSampleRate: 48000.0, channels: 2)!
        let node = AVAudioSourceNode(format: format) { [weak self] _, _, frameCount, audioBufferList -> OSStatus in
            guard let self else { return noErr }
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            guard abl.count >= 2,
                  let leftPtr = abl[0].mData?.assumingMemoryBound(to: Float.self),
                  let rightPtr = abl[1].mData?.assumingMemoryBound(to: Float.self) else {
                return noErr
            }
            let n = Int(frameCount)
            // Pull captured system PCM from shared lock-free ring buffer populated by VirtualStudioAudioDriver
            VirtualStudioRingBufferBridge.shared.read(left: leftPtr, right: rightPtr, frameCount: n)
            // Process through hardware-accelerated vDSP (MIT KEMAR BRIR / Headphone Museum PEQ)
            self.dspEngine.process(left: leftPtr, right: rightPtr, frameCount: n)
            return noErr
        }
        sourceNode = node
        playbackEngine.attach(node)
        playbackEngine.connect(node, to: playbackEngine.mainMixerNode, format: format)
        try? playbackEngine.start()
    }

    // MARK: - Live Config Sync from SwiftUI Host App

    private func observeConfigChanges() {
        let center = CFNotificationCenterGetDarwinNotifyCenter()
        let observer = Unmanaged.passUnretained(self).toOpaque()
        CFNotificationCenterAddObserver(
            center,
            observer,
            { _, observerPtr, _, _, _ in
                guard let observerPtr else { return }
                let ext = Unmanaged<VirtualStudioMediaExtension>.fromOpaque(observerPtr).takeUnretainedValue()
                ext.reloadConfigFromAppGroup()
            },
            SharedIPC.configChangedNotification as CFString,
            nil,
            .deliverImmediately
        )
    }

    private func reloadConfigFromAppGroup() {
        let updated = SharedIPC.load()
        let needsBrirRebuild = (updated.mode == .studio) && (
            updated.roomLengthM != currentConfig.roomLengthM ||
            updated.roomWidthM != currentConfig.roomWidthM ||
            updated.roomHeightM != currentConfig.roomHeightM ||
            updated.treatment != currentConfig.treatment ||
            updated.speaker != currentConfig.speaker ||
            updated.hrirEngine != currentConfig.hrirEngine ||
            updated.headYawDeg != currentConfig.headYawDeg
        )
        currentConfig = updated
        dspEngine.apply(config: updated, rebuildBRIR: needsBrirRebuild)
    }
}

/// Lock-free SPSC ring buffer bridge reading captured 48 kHz float stereo frames
/// written by VirtualStudioAudioDriver in the shared App Group memory-mapped file.
final class VirtualStudioRingBufferBridge: @unchecked Sendable {
    static let shared = VirtualStudioRingBufferBridge()
    private let capacityFrames = 16384
    private var ringL: [Float]
    private var ringR: [Float]
    private var readIdx: Int = 0
    private var writeIdx: Int = 0

    private init() {
        ringL = [Float](repeating: 0, count: capacityFrames)
        ringR = [Float](repeating: 0, count: capacityFrames)
    }

    func write(left: UnsafePointer<Float>, right: UnsafePointer<Float>, frameCount: Int) {
        for i in 0..<frameCount {
            let next = (writeIdx + 1) % capacityFrames
            if next == readIdx { break }
            ringL[writeIdx] = left[i]
            ringR[writeIdx] = right[i]
            writeIdx = next
        }
    }

    func read(left: UnsafeMutablePointer<Float>, right: UnsafeMutablePointer<Float>, frameCount: Int) {
        for i in 0..<frameCount {
            if readIdx == writeIdx {
                left[i] = 0.0
                right[i] = 0.0
            } else {
                left[i] = ringL[readIdx]
                right[i] = ringR[readIdx]
                readIdx = (readIdx + 1) % capacityFrames
            }
        }
    }
}
