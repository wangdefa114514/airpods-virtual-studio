using System;
using System.Globalization;
using System.IO;
using System.Text;
using NAudio.Wave;

namespace AirPodsVirtualStudio;

/// <summary>
/// Live zero-latency Equalizer APO integration for Windows:
/// Automatically writes Parametric EQ + True-Stereo 2x2 32-bit float BRIR WAVs
/// into Equalizer APO's config directory so Spotify, NetEase, Chrome, and Games
/// receive instant system-wide DSP with ZERO latency and ZERO double audio.
/// </summary>
public sealed class EqualizerApoSync
{
    public string ConfigDir { get; set; } = @"C:\Program Files\EqualizerAPO\config";
    public bool IsEnabled { get; private set; }
    public string StatusText { get; private set; } = "未开启（检测到 Equalizer APO 后可一键零延迟接管全系统）";

    private const string IncludeFileName = "airpods_virtual_studio.txt";
    private const string IncludeLine = "Include: airpods_virtual_studio.txt";

    public bool IsApoInstalled() => Directory.Exists(ConfigDir);

    public bool SetEnabled(bool enable, DSPConfig cfg, KemarHrirEngine hrir)
    {
        if (!enable)
        {
            IsEnabled = false;
            RemoveIncludeLineQuietly();
            StatusText = "已关闭 Equalizer APO 全局联动（已从 config.txt 移除）";
            return true;
        }
        if (!IsApoInstalled())
        {
            IsEnabled = false;
            StatusText = $"未找到目录: {ConfigDir}（请先安装 Equalizer APO 或手动指定目录）";
            return false;
        }
        IsEnabled = true;
        return SyncNow(cfg, hrir, rebuildBrir: true);
    }

    public bool SyncNow(DSPConfig cfg, KemarHrirEngine hrir, bool rebuildBrir)
    {
        if (!IsEnabled) return false;
        try
        {
            var sb = new StringBuilder();
            sb.AppendLine("# Generated live by AirPods Pro 3 Virtual Studio (Windows)");
            if (cfg.Bypass)
            {
                sb.AppendLine("Preamp: -3.5 dB");
            }
            else
            {
                var filters = cfg.ActiveFilters();
                double preamp = cfg.ComputePreampDb(filters);
                sb.AppendLine(string.Format(CultureInfo.InvariantCulture, "Preamp: {0:F2} dB", preamp));

                if (cfg.Mode == AudioMode.Studio)
                {
                    string irDir = Path.Combine(ConfigDir, "virtual_studio_ir");
                    Directory.CreateDirectory(irDir);
                    if (rebuildBrir || !File.Exists(Path.Combine(irDir, "vs_ll.wav")))
                    {
                        var brir = StudioBrirEngine.Generate(cfg, hrir, 48000.0);
                        WriteMonoFloatWav(Path.Combine(irDir, "vs_ll.wav"), brir.LL, 48000);
                        WriteMonoFloatWav(Path.Combine(irDir, "vs_lr.wav"), brir.LR, 48000);
                        WriteMonoFloatWav(Path.Combine(irDir, "vs_rl.wav"), brir.RL, 48000);
                        WriteMonoFloatWav(Path.Combine(irDir, "vs_rr.wav"), brir.RR, 48000);
                    }
                    // True-Stereo 2x2 Matrix Convolution inside Equalizer APO
                    sb.AppendLine("Copy: L1=L R1=R");
                    sb.AppendLine("Channel: L");
                    sb.AppendLine(@"Convolution: virtual_studio_ir\vs_ll.wav");
                    sb.AppendLine("Channel: R");
                    sb.AppendLine(@"Convolution: virtual_studio_ir\vs_rr.wav");
                    sb.AppendLine("Channel: L1");
                    sb.AppendLine(@"Convolution: virtual_studio_ir\vs_lr.wav");
                    sb.AppendLine("Channel: R1");
                    sb.AppendLine(@"Convolution: virtual_studio_ir\vs_rl.wav");
                    sb.AppendLine("Copy: L=L+R1 R=R+L1");
                    sb.AppendLine("Channel: L R");
                }

                int idx = 1;
                foreach (var f in filters)
                {
                    string typeCode = f.Type switch
                    {
                        BiquadType.Peaking => "PK",
                        BiquadType.LowShelf => "LSC",
                        BiquadType.HighShelf => "HSC",
                        BiquadType.HighPass => "HPQ",
                        _ => "LPQ"
                    };
                    if (f.Type == BiquadType.HighPass || f.Type == BiquadType.LowPass)
                    {
                        sb.AppendLine(string.Format(
                            CultureInfo.InvariantCulture,
                            "Filter {0}: ON {1} Fc {2:F1} Hz Q {3:F3}",
                            idx++, typeCode, f.Freq, f.Q));
                    }
                    else
                    {
                        sb.AppendLine(string.Format(
                            CultureInfo.InvariantCulture,
                            "Filter {0}: ON {1} Fc {2:F1} Hz Gain {3:F2} dB Q {4:F3}",
                            idx++, typeCode, f.Freq, f.GainDb, f.Q));
                    }
                }
            }

            File.WriteAllText(Path.Combine(ConfigDir, IncludeFileName), sb.ToString(), Encoding.UTF8);
            EnsureIncludeLine();

            string modeTag = cfg.Bypass ? "直通 Bypass" : (cfg.Mode == AudioMode.Studio ? "MIT KEMAR 2×2 True-Stereo 录音室" : cfg.HeadphonePreset.DisplayName);
            StatusText = $"Equalizer APO 全局生效中 · {modeTag} (Spotify / 网易云 / 浏览器零延迟同步)";
            return true;
        }
        catch (UnauthorizedAccessException)
        {
            IsEnabled = false;
            StatusText = "无写入权限：请右键「以管理员身份运行」本软件，或放开 EqualizerAPO\\config 写权限";
            return false;
        }
        catch (Exception ex)
        {
            IsEnabled = false;
            StatusText = $"APO 同步失败: {ex.Message}";
            return false;
        }
    }

    private void EnsureIncludeLine()
    {
        string cfgPath = Path.Combine(ConfigDir, "config.txt");
        string existing = File.Exists(cfgPath) ? File.ReadAllText(cfgPath, Encoding.UTF8) : "";
        if (!existing.Contains(IncludeLine, StringComparison.OrdinalIgnoreCase))
        {
            string updated = string.IsNullOrWhiteSpace(existing)
                ? IncludeLine + Environment.NewLine
                : existing.TrimEnd() + Environment.NewLine + IncludeLine + Environment.NewLine;
            File.WriteAllText(cfgPath, updated, Encoding.UTF8);
        }
    }

    private void RemoveIncludeLineQuietly()
    {
        try
        {
            string cfgPath = Path.Combine(ConfigDir, "config.txt");
            if (!File.Exists(cfgPath)) return;
            var lines = File.ReadAllLines(cfgPath, Encoding.UTF8);
            var sb = new StringBuilder();
            foreach (var line in lines)
            {
                if (!line.Trim().Equals(IncludeLine, StringComparison.OrdinalIgnoreCase))
                    sb.AppendLine(line);
            }
            File.WriteAllText(cfgPath, sb.ToString(), Encoding.UTF8);
        }
        catch { }
    }

    private static void WriteMonoFloatWav(string path, float[] samples, int sampleRate)
    {
        using var writer = new WaveFileWriter(path, WaveFormat.CreateIeeeFloatWaveFormat(sampleRate, 1));
        writer.WriteSamples(samples, 0, samples.Length);
    }
}
