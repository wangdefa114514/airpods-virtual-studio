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
            "hd800s", "Sennheiser HD 800 S", "开放式声场之王 · 斜置单元",
            "真实低频滚降(-5.2dB) + 2kHz 纵深凹(-4.5dB) + 5.8kHz 厅堂解析峰 + 斜置大耳罩宽场",
            new[]
            {
                new BiquadSpec(BiquadType.LowShelf, 58.0, -5.2, 0.68),
                new BiquadSpec(BiquadType.Peaking, 125.0, +1.8, 0.95),
                new BiquadSpec(BiquadType.Peaking, 1950.0, -4.5, 1.35),
                new BiquadSpec(BiquadType.Peaking, 3500.0, +1.6, 1.60),
                new BiquadSpec(BiquadType.Peaking, 5800.0, +4.8, 2.80),
                new BiquadSpec(BiquadType.HighShelf, 10500.0, +3.2, 0.72)
            },
            CupAcoustics.OpenAngledWide, 116, -120.0, true
        ),
        new(
            "he90", "Sennheiser HE 90 (大奥一代)", "传奇静电 + HEV 90 胆放",
            "温暖丝滑胆味中低频(+3.2dB) + 柔和顺滑上中频 + 飘逸静电空气感 + 可闻胆放偶次谐波",
            new[]
            {
                new BiquadSpec(BiquadType.LowShelf, 70.0, -1.8, 0.70),
                new BiquadSpec(BiquadType.Peaking, 220.0, +3.2, 0.85),
                new BiquadSpec(BiquadType.Peaking, 1450.0, -2.4, 1.25),
                new BiquadSpec(BiquadType.Peaking, 2900.0, +1.4, 1.50),
                new BiquadSpec(BiquadType.Peaking, 6200.0, -2.6, 1.85),
                new BiquadSpec(BiquadType.HighShelf, 11000.0, +4.5, 0.72)
            },
            CupAcoustics.ElectrostaticOpen, 112, -30.0, true
        ),
        new(
            "he1", "Sennheiser HE 1 (大奥二代)", "终极旗舰 · 20Hz 权威极低频",
            "20Hz 权威平直深潜(+4.5dB) + 极净贵气中高频 + 宏大静电透明声场 + 极微暖胆味",
            new[]
            {
                new BiquadSpec(BiquadType.LowShelf, 85.0, +4.5, 0.68),
                new BiquadSpec(BiquadType.Peaking, 210.0, +0.9, 1.00),
                new BiquadSpec(BiquadType.Peaking, 2150.0, -2.0, 1.40),
                new BiquadSpec(BiquadType.Peaking, 4200.0, +1.8, 1.75),
                new BiquadSpec(BiquadType.HighShelf, 10200.0, +3.8, 0.75)
            },
            CupAcoustics.ElectrostaticOpen, 110, -38.0, true
        ),
        new(
            "r10_light", "Sony MDR-R10 (少低频版)", "动圈之王 · 榉木毒人中频",
            "强烈低频滚降(-6.8dB) + 850–2100Hz 传奇榉木人声光泽(+5.0dB) + 可闻木碗腔体微共鸣",
            new[]
            {
                new BiquadSpec(BiquadType.LowShelf, 82.0, -6.8, 0.72),
                new BiquadSpec(BiquadType.Peaking, 210.0, +1.5, 1.00),
                new BiquadSpec(BiquadType.Peaking, 900.0, +5.0, 1.05),
                new BiquadSpec(BiquadType.Peaking, 2200.0, +2.8, 1.45),
                new BiquadSpec(BiquadType.Peaking, 4700.0, -4.2, 1.80),
                new BiquadSpec(BiquadType.HighShelf, 9600.0, +3.2, 0.80)
            },
            CupAcoustics.ZelkovaWood, 108, -120.0, false
        ),
        new(
            "r10_heavy", "Sony MDR-R10 (多低频版)", "后期版 · 丰润木味厅堂",
            "丰润弹性低频(+4.2dB) + 经典榉木醇厚中频(+4.2dB) + 左右不对称榉木腔体微共鸣",
            new[]
            {
                new BiquadSpec(BiquadType.LowShelf, 95.0, +4.2, 0.70),
                new BiquadSpec(BiquadType.Peaking, 200.0, +2.2, 1.00),
                new BiquadSpec(BiquadType.Peaking, 920.0, +4.2, 1.10),
                new BiquadSpec(BiquadType.Peaking, 2200.0, +2.4, 1.45),
                new BiquadSpec(BiquadType.Peaking, 4900.0, -3.5, 1.80),
                new BiquadSpec(BiquadType.HighShelf, 9800.0, +3.0, 0.80)
            },
            CupAcoustics.ZelkovaWood, 108, -120.0, false
        ),
        new(
            "neutral", "AirPods Pro 3 纯净参考", "B&K 5128 扩散场拉平",
            "干净中性直出基准 · 用于 A/B 对比各款传奇旗舰耳机",
            new[] { new BiquadSpec(BiquadType.LowShelf, 105.0, +1.0, 0.71) },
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

    public static readonly BiquadSpec[] App3ToDf =
    {
        new(BiquadType.LowShelf, 82.0, -2.6, 0.71),
        new(BiquadType.Peaking, 170.0, -1.4, 1.15),
        new(BiquadType.Peaking, 450.0, +0.6, 1.30),
        new(BiquadType.Peaking, 2900.0, +1.1, 1.70),
        new(BiquadType.Peaking, 5800.0, -1.5, 2.80),
        new(BiquadType.Peaking, 8400.0, +1.2, 2.40),
        new(BiquadType.HighShelf, 12000.0, +0.4, 0.80)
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
