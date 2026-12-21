# AirPods Virtual Studio — iOS 27 Native App (Media Device Extension)

Native iOS 27 SwiftUI + Accelerate (`vDSP`) + CoreAudio Media Device Extension project that routes **Spotify / Apple Music / YouTube Music** audio system-wide on iPhone 17 through:
- **MIT KEMAR 48 kHz Real Measured Diffuse-Field HRIRs** (Primary, Plan B) + **Brown & Duda (1998)** structural pole-zero + 5-tap pinna fallback (Plan A)
- **3D Shoebox ISM + Eyring RT60 + Li et al. (2018)** contralateral externalization Virtual Studio
- **AirPods Pro 3 Real-Time IMU Head Tracking** (`CMHeadphoneMotionManager`)
- **Legendary Headphone Museum** (Olive & Welti AES pure FR standard: HD 800 S, Orpheus HE 90 / HE 1, Sony MDR-R10 Bass-Light & Bass-Heavy)

## Prerequisites (Mac + iPhone 17 on iOS 27)

1. **Xcode 18+** with **iOS 27 SDK**
2. **XcodeGen**: `brew install xcodegen`
3. An **Apple Developer account** (to register the App Group and Media Device Extension protocol identifier)

## Build & Install on iPhone 17

1. **Configure Team & Bundle IDs** in `ios/project.yml`:
   - Replace `DEVELOPMENT_TEAM: YOUR_APPLE_TEAM_ID` with your 10-character Apple Team ID.
   - Change `bundleIdPrefix` if needed, and ensure the 3 places using `com.airpodsvirtualstudio.protocol.dsp` match:
     - `MediaExtension/VirtualStudioMediaExtension.entitlements` (must remain a 1-element array!)
     - `MediaExtension/Info.plist` (`UTExportedTypeDeclarations -> UTTypeIdentifier`)
     - `Shared/DSPConfig.swift` (`SharedIPC.protocolID`)
   - Enable the same App Group (`group.com.airpodsvirtualstudio.shared`) on all three App IDs in the Apple Developer Portal.

2. **Generate the Xcode project**:
   ```bash
   cd ios
   xcodegen generate
   open AirPodsVirtualStudio.xcodeproj
   ```

3. **Run on your iPhone 17**:
   - Select the `AirPodsVirtualStudio` scheme and your connected iPhone 17 (iOS 27), then press **⌘R**.

## Using with Spotify on iPhone 17

1. In **Spotify → Settings → Playback**, turn **Canvas OFF** and restart Spotify (prevents iOS from classifying tracks as video sessions).
2. Put on **AirPods Pro 3** (ANC On, built-in EQ = Recommended, System Spatial Audio = OFF).
3. Start playing in Spotify, then open **Control Center** (or tap the route picker inside the app) and select **AirPods Virtual Studio**.
