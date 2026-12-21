import AVKit
import SwiftUI

struct ContentView: View {
    @State private var config: SharedDSPConfig = SharedIPC.load()
    @State private var headTracker = HeadTrackingManager()

    var body: some View {
        NavigationStack {
            Form {
                // MARK: - System Routing Banner (Spotify / Apple Music)
                Section {
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("iOS 27 全局音频路由")
                                .font(.headline)
                            Text("在控制中心或下方按钮中选择「AirPods Virtual Studio」，即可接管 Spotify / Apple Music。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        SystemRoutePickerView()
                            .frame(width: 36, height: 36)
                    }

                    Toggle("DSP 处理开关 (关闭 = 等响度原声对比)", isOn: Binding(
                        get: { !config.bypass },
                        set: { config.bypass = !$0; syncConfig() }
                    ))
                    Toggle("AirPods Pro 3 逆向补偿 (B&K 5128)", isOn: $config.airPodsPro3Comp)
                        .onChange(of: config.airPodsPro3Comp) { _, _ in syncConfig() }
                } header: {
                    Text("系统路由与总控")
                } footer: {
                    Text("提示：使用 Spotify 时请先在 Spotify 设置中关闭 Canvas（动态背景短视频）并重启 Spotify；同时关闭系统空间音频与 AirPods 自定义 3 段 EQ。")
                }

                // MARK: - Mode Picker
                Section("模式选择") {
                    Picker("音频引擎模式", selection: $config.mode) {
                        Text("🏛️ 传奇耳机博物馆").tag(VirtualAudioMode.headphone)
                        Text("🎛️ 定制声学录音室").tag(VirtualAudioMode.studio)
                    }
                    .pickerStyle(.segmented)
                    .onChange(of: config.mode) { _, _ in syncConfig() }
                }

                // MARK: - Mode A: Legendary Headphone Museum
                if config.mode == .headphone {
                    Section("传奇耳机库 (Olive & Welti AES 纯频响迁移)") {
                        ForEach(HeadphonePresetID.allCases) { presetID in
                            if let profile = HeadphoneMuseum.profiles[presetID] {
                                Button {
                                    config.headphonePreset = presetID
                                    syncConfig()
                                } label: {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(profile.name)
                                                .font(.subheadline.weight(.semibold))
                                                .foregroundStyle(.primary)
                                            Text(profile.subtitle)
                                                .font(.caption)
                                                .foregroundStyle(.secondary)
                                        }
                                        Spacer()
                                        if config.headphonePreset == presetID {
                                            Image(systemName: "checkmark.circle.fill")
                                                .foregroundStyle(.blue)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // MARK: - Mode B: Parametric Virtual Studio (MIT KEMAR + IMU)
                if config.mode == .studio {
                    Section("双耳 HRIR 与监听音箱") {
                        Picker("HRIR 引擎", selection: $config.hrirEngine) {
                            Text("MIT KEMAR 实测人工头").tag(HrirEngineType.kemar)
                            Text("Brown & Duda 1998 (Fallback)").tag(HrirEngineType.brownDuda)
                        }
                        .onChange(of: config.hrirEngine) { _, _ in syncConfig() }

                        Picker("监听音箱 (Spinorama)", selection: $config.speaker) {
                            ForEach(StudioSpeakerID.allCases) { spk in
                                Text(spk.displayName).tag(spk)
                            }
                        }
                        .onChange(of: config.speaker) { _, _ in syncConfig() }

                        Picker("声学装修方案", selection: $config.treatment) {
                            ForEach(RoomTreatmentID.allCases) { tr in
                                Text(tr.displayName).tag(tr)
                            }
                        }
                        .onChange(of: config.treatment) { _, _ in syncConfig() }
                    }

                    Section("房间三维尺寸 (\(String(format: "%.1f", config.roomLengthM * config.roomWidthM)) m²)") {
                        sliderRow("长度", value: $config.roomLengthM, range: 3.0...9.0, unit: "m")
                        sliderRow("宽度", value: $config.roomWidthM, range: 2.5...7.5, unit: "m")
                        sliderRow("层高", value: $config.roomHeightM, range: 2.2...4.5, unit: "m")
                    }

                    Section("AirPods Pro 3 陀螺仪头部追踪 (IMU)") {
                        Toggle("启用实时头部追踪", isOn: $config.headTrackingEnabled)
                            .onChange(of: config.headTrackingEnabled) { _, enabled in
                                if enabled { headTracker.start() } else { headTracker.stop() }
                                syncConfig()
                            }

                        HStack {
                            Text("当前头部偏航角 (Yaw)")
                            Spacer()
                            Text(String(format: "%+.0f°", headTracker.isActive ? headTracker.yawDegrees : config.headYawDeg))
                                .monospacedDigit()
                                .foregroundStyle(.secondary)
                        }

                        if headTracker.isActive {
                            Button("重置正前方基准 (Recenter)") {
                                headTracker.recenter()
                            }
                        } else {
                            sliderRow("手动模拟转头", value: $config.headYawDeg, range: -60...60, unit: "°")
                        }
                    }
                }

                // MARK: - Personal Ear-Canal Calibration (HpTF)
                Section("个人耳道共振微调 (HpTF · 6k / 8k / 10kHz)") {
                    sliderRow("6 kHz", value: $config.cal6kDb, range: -6...6, unit: "dB")
                    sliderRow("8 kHz", value: $config.cal8kDb, range: -6...6, unit: "dB")
                    sliderRow("10 kHz", value: $config.cal10kDb, range: -6...6, unit: "dB")
                    Button("重置耳道校准", role: .destructive) {
                        config.cal6kDb = 0; config.cal8kDb = 0; config.cal10kDb = 0
                        syncConfig()
                    }
                }
            }
            .navigationTitle("Virtual Studio")
            .onAppear {
                headTracker.onQuantizedYawChange = { yaw in
                    config.headYawDeg = yaw
                    syncConfig()
                }
                if config.mode == .studio && config.headTrackingEnabled {
                    headTracker.start()
                }
            }
        }
    }

    private func sliderRow(_ title: String, value: Binding<Double>, range: ClosedRange<Double>, unit: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(title).font(.subheadline)
                Spacer()
                Text("\(String(format: "%.1f", value.wrappedValue)) \(unit)")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)
            }
            Slider(value: value, in: range, step: unit == "°" ? 5.0 : (unit == "dB" ? 0.5 : 0.1))
                .onChange(of: value.wrappedValue) { _, _ in syncConfig() }
        }
    }

    private func syncConfig() {
        SharedIPC.save(config)
    }
}

/// Wraps AVRoutePickerView so users can switch iOS 27 audio routing directly inside the app.
struct SystemRoutePickerView: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        picker.prioritizesVideoDevices = false
        return picker
    }

    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}
}
