using System;
using System.Collections.Generic;

namespace AirPodsVirtualStudio;

public enum AudioMode { Headphone, Studio }
public enum HrirMode { Kemar, BrownDuda }
public enum BiquadType { Peaking, LowShelf, HighShelf, HighPass, LowPass }
public enum CupAcoustics { None, OpenAngledWide, ElectrostaticOpen, ZelkovaWood }

public sealed record BiquadSpec(BiquadType Type, double Freq, double GainDb = 0.0, double Q = 0.7071)
{
    public double[] RbjCoeffs(double fs = 48000.0)
    {
        double f0 = Math.Clamp(Freq, 10.0, fs * 0.49);
        double qv = Math.Max(Q, 0.1);
        double w0 = 2.0 * Math.PI * f0 / fs;
        double cosW0 = Math.Cos(w0);
        double sinW0 = Math.Sin(w0);
        double a = Math.Pow(10.0, GainDb / 40.0);
        double alpha = sinW0 / (2.0 * qv);
        double b0, b1, b2, a0, a1, a2;

        switch (Type)
        {
            case BiquadType.Peaking:
                b0 = 1.0 + alpha * a; b1 = -2.0 * cosW0; b2 = 1.0 - alpha * a;
                a0 = 1.0 + alpha / a; a1 = -2.0 * cosW0; a2 = 1.0 - alpha / a;
                break;
            case BiquadType.LowShelf:
            {
                double t = 2.0 * Math.Sqrt(a) * alpha;
                b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + t);
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0);
                b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - t);
                a0 = (a + 1.0) + (a - 1.0) * cosW0 + t;
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0);
                a2 = (a + 1.0) + (a - 1.0) * cosW0 - t;
                break;
            }
            case BiquadType.HighShelf:
            {
                double t = 2.0 * Math.Sqrt(a) * alpha;
                b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + t);
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0);
                b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - t);
                a0 = (a + 1.0) - (a - 1.0) * cosW0 + t;
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0);
                a2 = (a + 1.0) - (a - 1.0) * cosW0 - t;
                break;
            }
            case BiquadType.HighPass:
                b0 = (1.0 + cosW0) / 2.0; b1 = -(1.0 + cosW0); b2 = (1.0 + cosW0) / 2.0;
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha;
                break;
            default: // LowPass
                b0 = (1.0 - cosW0) / 2.0; b1 = 1.0 - cosW0; b2 = (1.0 - cosW0) / 2.0;
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha;
                break;
        }
        return new[] { b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0 };
    }

    public double MagDbAt(double f, double fs = 48000.0)
    {
        var c = RbjCoeffs(fs);
        double w = 2.0 * Math.PI * f / fs;
        double cw = Math.Cos(w), sw = Math.Sin(w);
        double c2w = Math.Cos(2.0 * w), s2w = Math.Sin(2.0 * w);
        double nr = c[0] + c[1] * cw + c[2] * c2w;
        double ni = -c[1] * sw - c[2] * s2w;
        double dr = 1.0 + c[3] * cw + c[4] * c2w;
        double di = -c[3] * sw - c[4] * s2w;
        double mag2 = (nr * nr + ni * ni) / Math.Max(dr * dr + di * di, 1e-18);
        return 10.0 * Math.Log10(Math.Max(mag2, 1e-18));
    }

    public BiquadSpec Scaled(double intensity, bool erbSmoothHf)
    {
        double g = GainDb * intensity;
        if (erbSmoothHf && Freq >= 4000.0 && Type == BiquadType.Peaking && Q > 1.35)
        {
            double erbQ = Math.Min(Q, 1.35);
            double energyGain = g * Math.Sqrt(erbQ / Q);
            return this with { GainDb = energyGain, Q = erbQ };
        }
        return this with { GainDb = g };
    }
}

public sealed record HeadphonePreset(
    string Id,
    string DisplayName,
    string Tag,
    string Desc,
    BiquadSpec[] Filters,
    CupAcoustics CupAcoustics,
    int NativeWidthPct,
    double TubeDriveDb,
    bool IsOpenBack
)
{
    public static readonly HeadphonePreset[] All =
    {
        new(
            "hd800s", "Sennheiser HD 800 S", "Oratory1990 GRAS 实测 · RMS 0.17dB",
            "实测低频滚降 + 1.7kHz/3.4kHz 凹 + 5.7kHz 亮峰 + 斜置大耳罩宽场微反射",
            new[]
            {
                new BiquadSpec(BiquadType.Peaking, 20.0, -2.56, 1.45),
                new BiquadSpec(BiquadType.LowShelf, 91.3, -5.49, 0.74),
                new BiquadSpec(BiquadType.Peaking, 218.3, +2.02, 0.87),
                new BiquadSpec(BiquadType.Peaking, 1718.0, -3.01, 1.75),
                new BiquadSpec(BiquadType.Peaking, 3449.4, -1.80, 2.30),
                new BiquadSpec(BiquadType.Peaking, 5655.4, +2.50, 2.54),
                new BiquadSpec(BiquadType.Peaking, 6950.7, +1.03, 1.76),
                new BiquadSpec(BiquadType.HighShelf, 8200.0, +3.44, 0.82),
                new BiquadSpec(BiquadType.Peaking, 8898.1, -6.39, 2.51)
            },
            CupAcoustics.OpenAngledWide, 114, -120.0, true
        ),
        new(
            "he90", "Sennheiser HE 90 (大奥一代)", "Oratory1990 GRAS 实测 · RMS 0.24dB",
            "实测开放静电低频自然滚降 + 3kHz 通透耳廓增益 + 5kHz 顺滑柔化 + HEV 90 胆味",
            new[]
            {
                new BiquadSpec(BiquadType.Peaking, 20.8, -2.79, 0.95),
                new BiquadSpec(BiquadType.LowShelf, 83.9, -5.94, 0.70),
                new BiquadSpec(BiquadType.Peaking, 100.6, -1.40, 2.01),
                new BiquadSpec(BiquadType.Peaking, 588.2, -1.10, 1.63),
                new BiquadSpec(BiquadType.Peaking, 1838.1, -2.14, 2.63),
                new BiquadSpec(BiquadType.Peaking, 2724.5, +0.69, 2.75),
                new BiquadSpec(BiquadType.Peaking, 3048.3, +2.36, 2.41),
                new BiquadSpec(BiquadType.Peaking, 4997.9, -2.27, 2.41),
                new BiquadSpec(BiquadType.HighShelf, 9994.6, -2.51, 1.20)
            },
            CupAcoustics.ElectrostaticOpen, 112, -30.0, true
        ),
        new(
            "he1", "Sennheiser HE 1 (大奥二代)", "Oratory1990 GRAS 实测 · RMS 0.25dB",
            "实测极度贴近 Harman 2018 参考 + 2.9kHz 华丽解析 + 静电空气感与极微暖胆味",
            new[]
            {
                new BiquadSpec(BiquadType.LowShelf, 74.6, -2.68, 0.64),
                new BiquadSpec(BiquadType.Peaking, 1074.6, +0.83, 3.36),
                new BiquadSpec(BiquadType.Peaking, 1576.7, -2.94, 1.78),
                new BiquadSpec(BiquadType.Peaking, 2018.9, -1.14, 3.73),
                new BiquadSpec(BiquadType.Peaking, 2925.3, +1.59, 2.57),
                new BiquadSpec(BiquadType.Peaking, 4357.8, -1.37, 2.53),
                new BiquadSpec(BiquadType.Peaking, 6141.2, +0.93, 3.27),
                new BiquadSpec(BiquadType.HighShelf, 9266.4, +3.17, 0.71),
                new BiquadSpec(BiquadType.Peaking, 9272.4, -2.88, 2.79)
            },
            CupAcoustics.ElectrostaticOpen, 110, -38.0, true
        ),
        new(
            "mdr_r10", "Sony MDR-R10 (实测版)", "Oratory1990 GRAS 实测 · RMS 0.12dB",
            "实测强烈低频滚降 + 1.6kHz 突出中频 + 3.3kHz 深度退远凹 + 榉木腔体微共鸣",
            new[]
            {
                new BiquadSpec(BiquadType.Peaking, 25.0, -2.21, 1.08),
                new BiquadSpec(BiquadType.Peaking, 49.5, -3.12, 1.36),
                new BiquadSpec(BiquadType.LowShelf, 85.0, -11.45, 0.69),
                new BiquadSpec(BiquadType.Peaking, 446.6, -2.34, 1.01),
                new BiquadSpec(BiquadType.Peaking, 1585.3, +1.86, 1.52),
                new BiquadSpec(BiquadType.Peaking, 3310.2, -7.71, 1.51),
                new BiquadSpec(BiquadType.Peaking, 4416.8, -1.32, 3.50),
                new BiquadSpec(BiquadType.Peaking, 10068.8, -4.02, 3.22),
                new BiquadSpec(BiquadType.HighShelf, 11800.0, -3.67, 0.82)
            },
            CupAcoustics.ZelkovaWood, 108, -120.0, false
        ),
        new(
            "neutral", "AirPods Pro 3 纯净参考", "SoundGuys 5128 → JM-1 Harman",
            "按 SoundGuys B&K 5128 实测拉平至 JM-1 Harman 中性基准 (RMS 0.12dB)",
            Array.Empty<BiquadSpec>(),
            CupAcoustics.None, 100, -120.0, false
        )
    };
}

public sealed record StudioSpeaker(string Id, string DisplayName, BiquadSpec[] OnAxis, double OffAxisCut)
{
    public static readonly StudioSpeaker[] All =
    {
        new("genelec", "Genelec 8351B (同轴三分频)", new[]
        {
            new BiquadSpec(BiquadType.HighPass, 34.0, 0.0, 0.71),
            new BiquadSpec(BiquadType.Peaking, 55.0, +0.4, 1.4),
            new BiquadSpec(BiquadType.Peaking, 3200.0, -0.3, 2.0)
        }, 6800.0),
        new("neumann", "Neumann KH 120 II (近场)", new[]
        {
            new BiquadSpec(BiquadType.HighPass, 42.0, 0.0, 0.78),
            new BiquadSpec(BiquadType.Peaking, 75.0, +0.5, 1.3),
            new BiquadSpec(BiquadType.Peaking, 1800.0, +0.3, 1.8)
        }, 5600.0),
        new("ns10m", "Yamaha NS-10M (白盆监听)", new[]
        {
            new BiquadSpec(BiquadType.HighPass, 62.0, 0.0, 0.58),
            new BiquadSpec(BiquadType.LowShelf, 120.0, -3.5, 0.75),
            new BiquadSpec(BiquadType.Peaking, 1550.0, +5.0, 1.15),
            new BiquadSpec(BiquadType.Peaking, 3600.0, +1.8, 1.8),
            new BiquadSpec(BiquadType.HighShelf, 10500.0, -3.0, 0.8)
        }, 4200.0),
        new("atc", "ATC SCM25A Pro (球顶中音)", new[]
        {
            new BiquadSpec(BiquadType.HighPass, 44.0, 0.0, 0.71),
            new BiquadSpec(BiquadType.Peaking, 95.0, +1.5, 1.1),
            new BiquadSpec(BiquadType.Peaking, 900.0, +1.2, 1.2),
            new BiquadSpec(BiquadType.Peaking, 2800.0, +0.6, 1.6),
            new BiquadSpec(BiquadType.HighShelf, 11000.0, -0.8, 0.8)
        }, 6000.0)
    };
}

public sealed record RoomTreatment(string DisplayName, double F, double B, double L, double R, double Fl, double Ce, double Diff)
{
    public static readonly RoomTreatment[] All =
    {
        new("重度声学母带室 (RT60≈0.2s)", 0.55, 0.41, 0.53, 0.53, 0.27, 0.55, 0.55),
        new("LEDE 混音控制室 (RT60≈0.3s)", 0.44, 0.33, 0.43, 0.43, 0.23, 0.45, 0.40),
        new("发烧友听音客厅 (RT60≈0.5s)", 0.25, 0.29, 0.25, 0.25, 0.29, 0.16, 0.30)
    };
}

public sealed class DSPConfig
{
    public AudioMode Mode { get; set; } = AudioMode.Headphone;
    public bool Bypass { get; set; } = false;
    public bool App3Comp { get; set; } = true;
    public HeadphonePreset HeadphonePreset { get; set; } = HeadphonePreset.All[0];
    public int CharacterIntensityPct { get; set; } = 100;
    public bool ErbSmoothHf { get; set; } = true;
    public int FecPinnaCouplingPct { get; set; } = 65;
    public HrirMode HrirMode { get; set; } = HrirMode.Kemar;
    public StudioSpeaker Speaker { get; set; } = StudioSpeaker.All[0];
    public RoomTreatment Treatment { get; set; } = RoomTreatment.All[0];
    public double RoomLength { get; set; } = 5.4;
    public double RoomWidth { get; set; } = 4.2;
    public double RoomHeight { get; set; } = 2.9;
    public double HeadYawDeg { get; set; } = 0.0;
    public int StereoWidthPct { get; set; } = 100;
    public double EarPeak1Freq { get; set; } = 7800.0;
    public double EarPeak1GainDb { get; set; } = 0.0;
    public double EarPeak1Q { get; set; } = 4.5;
    public double EarPeak2Freq { get; set; } = 10600.0;
    public double EarPeak2GainDb { get; set; } = 0.0;
    public double EarPeak2Q { get; set; } = 3.0;

    // Fitted from SoundGuys B&K 5128 AirPods Pro 3rd Gen lab data -> B&K 5128 JM-1 with Harman filters (RMS = 0.12 dB)
    public static readonly BiquadSpec[] App3ToDf =
    {
        new(BiquadType.LowShelf, 51.4, -0.55, 1.20),
        new(BiquadType.Peaking, 128.9, +2.08, 1.29),
        new(BiquadType.Peaking, 302.5, -1.38, 1.13),
        new(BiquadType.Peaking, 1429.5, +1.50, 2.58),
        new(BiquadType.Peaking, 2942.3, +0.82, 3.82),
        new(BiquadType.Peaking, 3594.5, +4.61, 2.15),
        new(BiquadType.Peaking, 6141.2, -2.62, 2.20),
        new(BiquadType.HighShelf, 7866.8, -1.10, 0.79),
        new(BiquadType.Peaking, 9272.4, +2.03, 2.86)
    };

    public DSPConfig Clone() => (DSPConfig)MemberwiseClone();

    public List<BiquadSpec> ActiveFilters()
    {
        var list = new List<BiquadSpec>();
        if (App3Comp) list.AddRange(App3ToDf);

        double intensity = CharacterIntensityPct / 100.0;
        if (Mode == AudioMode.Headphone)
        {
            foreach (var flt in HeadphonePreset.Filters)
                list.Add(flt.Scaled(intensity, ErbSmoothHf));

            if (HeadphonePreset.IsOpenBack && FecPinnaCouplingPct > 0)
            {
                double fec = FecPinnaCouplingPct / 100.0;
                list.Add(new BiquadSpec(BiquadType.Peaking, 4600.0, +2.0 * fec, 1.35));
                list.Add(new BiquadSpec(BiquadType.Peaking, 7500.0, -3.0 * fec, 2.20));
                list.Add(new BiquadSpec(BiquadType.HighShelf, 11800.0, +1.8 * fec, 0.75));
            }
        }
        else
        {
            list.AddRange(Speaker.OnAxis);
        }

        if (Math.Abs(EarPeak1GainDb) >= 0.05)
            list.Add(new BiquadSpec(BiquadType.Peaking, EarPeak1Freq, EarPeak1GainDb, EarPeak1Q));
        if (Math.Abs(EarPeak2GainDb) >= 0.05)
            list.Add(new BiquadSpec(BiquadType.Peaking, EarPeak2Freq, EarPeak2GainDb, EarPeak2Q));

        return list;
    }

    public double ComputePreampDb(List<BiquadSpec>? filters = null)
    {
        filters ??= ActiveFilters();
        double maxDb = 0.0;
        for (int i = 0; i < 120; i++)
        {
            double f = 20.0 * Math.Pow(1000.0, i / 119.0);
            double sum = 0.0;
            foreach (var flt in filters) sum += flt.MagDbAt(f);
            if (sum > maxDb) maxDb = sum;
        }
        return -Math.Round((maxDb + 0.5) * 100.0) / 100.0;
    }
}
