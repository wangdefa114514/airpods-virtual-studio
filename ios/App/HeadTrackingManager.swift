import CoreMotion
import Foundation
import Observation

/// Reads real-time AirPods Pro 3 IMU orientation via CMHeadphoneMotionManager.
/// Works even when iOS system Spatial Audio is turned OFF!
@MainActor
@Observable
public final class HeadTrackingManager {
    public private(set) var isAvailable: Bool = false
    public private(set) var isActive: Bool = false
    public private(set) var yawDegrees: Double = 0.0
    public private(set) var pitchDegrees: Double = 0.0

    private let manager = CMHeadphoneMotionManager()
    private var referenceAttitude: CMAttitude?
    private var lastQuantizedYaw: Double = 0.0
    public var onQuantizedYawChange: ((Double) -> Void)?

    public init() {
        self.isAvailable = manager.isDeviceMotionAvailable
    }

    public func start() {
        isAvailable = manager.isDeviceMotionAvailable
        guard isAvailable, !manager.isDeviceMotionActive else { return }
        referenceAttitude = nil
        manager.startDeviceMotionUpdates(to: .main) { [weak self] motion, _ in
            guard let self, let motion else { return }
            if self.referenceAttitude == nil {
                self.referenceAttitude = motion.attitude.copy() as? CMAttitude
            }
            let att = motion.attitude.copy() as! CMAttitude
            if let ref = self.referenceAttitude {
                att.multiply(byInverseOf: ref)
            }
            // Convert yaw to degrees (+right, -left) and clamp to [-60, +60]
            let yaw = max(-60.0, min(60.0, -att.yaw * 180.0 / Double.pi))
            let pitch = att.pitch * 180.0 / Double.pi
            self.yawDegrees = yaw
            self.pitchDegrees = pitch

            // Quantize in 5-degree steps to avoid rebuilding BRIR on micro-jitter
            let quantized = (yaw / 5.0).rounded() * 5.0
            if abs(quantized - self.lastQuantizedYaw) >= 5.0 {
                self.lastQuantizedYaw = quantized
                self.onQuantizedYawChange?(quantized)
            }
        }
        isActive = true
    }

    public func stop() {
        guard manager.isDeviceMotionActive else { return }
        manager.stopDeviceMotionUpdates()
        isActive = false
        yawDegrees = 0.0
        pitchDegrees = 0.0
        lastQuantizedYaw = 0.0
    }

    public func recenter() {
        referenceAttitude = nil
        yawDegrees = 0.0
        lastQuantizedYaw = 0.0
        onQuantizedYawChange?(0.0)
    }
}
