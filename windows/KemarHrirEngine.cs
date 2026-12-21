using System;
using System.Collections.Generic;
using System.IO;
using System.Reflection;
using System.Text.Json;

namespace AirPodsVirtualStudio;

/// <summary>
/// Loads embedded 48 kHz MIT KEMAR Diffuse-Field HRIRs (Gardner & Martin, 1994)
/// with Brown & Duda (1998) pole-zero spherical head + 5-tap pinna structural fallback.
/// </summary>
public sealed class KemarHrirEngine
{
    public bool IsLoaded { get; }
    public int Taps { get; } = 140;
    public int PairCount { get; }

    private readonly int[] _elevs = Array.Empty<int>();
    private readonly Dictionary<int, int[]> _azByEl = new();
    private readonly Dictionary<int, Dictionary<int, (float[] L, float[] R)>> _table = new();

    public KemarHrirEngine()
    {
        try
        {
            var asm = Assembly.GetExecutingAssembly();
            using var stream = asm.GetManifestResourceStream("AirPodsVirtualStudio.kemar_df_48k.json");
            if (stream == null) return;
            using var doc = JsonDocument.Parse(stream);
            var root = doc.RootElement;
            Taps = root.GetProperty("taps").GetInt32();
            float scale = (float)root.GetProperty("scale").GetDouble();
            var elevObj = root.GetProperty("elevations");

            var elList = new List<int>();
            int count = 0;
            foreach (var elProp in elevObj.EnumerateObject())
            {
                int el = int.Parse(elProp.Name);
                elList.Add(el);
                var azList = new List<int>();
                var azMap = new Dictionary<int, (float[], float[])>();
                foreach (var azProp in elProp.Value.EnumerateObject())
                {
                    int az = int.Parse(azProp.Name);
                    azList.Add(az);
                    byte[] bytes = Convert.FromBase64String(azProp.Value.GetString() ?? "");
                    var lArr = new float[Taps];
                    var rArr = new float[Taps];
                    for (int i = 0; i < Taps; i++)
                    {
                        short sl = BitConverter.ToInt16(bytes, i * 4);
                        short sr = BitConverter.ToInt16(bytes, i * 4 + 2);
                        lArr[i] = (sl / 32767f) * scale;
                        rArr[i] = (sr / 32767f) * scale;
                    }
                    azMap[az] = (lArr, rArr);
                    count++;
                }
                azList.Sort();
                _azByEl[el] = azList.ToArray();
                _table[el] = azMap;
            }
            elList.Sort();
            _elevs = elList.ToArray();
            PairCount = count;
            IsLoaded = _elevs.Length > 0;
        }
        catch
        {
            IsLoaded = false;
        }
    }

    public (float[] L, float[] R) GetHrir(double azRad, double elRad, HrirMode mode, double fs = 48000.0)
    {
        return (mode == HrirMode.Kemar && IsLoaded)
            ? LookupKemar(azRad, elRad)
            : SynthesizeBrownDuda(azRad, elRad, fs);
    }

    private (float[] L, float[] R) LookupKemar(double azRad, double elRad)
    {
        double azDeg = ((azRad * 180.0 / Math.PI) % 360.0 + 360.0) % 360.0;
        double elDeg = Math.Clamp(elRad * 180.0 / Math.PI, _elevs[0], _elevs[^1]);

        int e0 = _elevs[0], e1 = _elevs[^1];
        for (int i = 0; i < _elevs.Length - 1; i++)
        {
            if (elDeg >= _elevs[i] && elDeg <= _elevs[i + 1])
            {
                e0 = _elevs[i]; e1 = _elevs[i + 1];
                break;
            }
        }
        double te = (e1 == e0) ? 0.0 : (elDeg - e0) / (e1 - e0);
        var (l0, r0) = InterpAz(e0, azDeg);
        if (te < 1e-4) return (l0, r0);
        var (l1, r1) = InterpAz(e1, azDeg);
        var lOut = new float[Taps];
        var rOut = new float[Taps];
        float w0 = (float)(1.0 - te), w1 = (float)te;
        for (int i = 0; i < Taps; i++)
        {
            lOut[i] = l0[i] * w0 + l1[i] * w1;
            rOut[i] = r0[i] * w0 + r1[i] * w1;
        }
        return (lOut, rOut);
    }

    private (float[] L, float[] R) InterpAz(int el, double azDeg)
    {
        bool mirror = azDeg > 180.0;
        double qAz = mirror ? (360.0 - azDeg) : azDeg;
        var azs = _azByEl[el];
        var map = _table[el];

        int a0 = azs[0], a1 = azs[^1];
        for (int i = 0; i < azs.Length - 1; i++)
        {
            if (qAz >= azs[i] && qAz <= azs[i + 1])
            {
                a0 = azs[i]; a1 = azs[i + 1];
                break;
            }
        }
        double ta = (a1 == a0) ? 0.0 : (qAz - a0) / (a1 - a0);
        var p0 = map[a0];
        var p1 = map[a1];
        var l = new float[Taps];
        var r = new float[Taps];
        float w0 = (float)(1.0 - ta), w1 = (float)ta;
        for (int i = 0; i < Taps; i++)
        {
            l[i] = p0.L[i] * w0 + p1.L[i] * w1;
            r[i] = p0.R[i] * w0 + p1.R[i] * w1;
        }
        return mirror ? (r, l) : (l, r);
    }

    private (float[] L, float[] R) SynthesizeBrownDuda(double azRad, double elRad, double fs)
    {
        const int n = 128;
        const double aHead = 0.0875, c = 343.0;
        double sinAz = Math.Sin(azRad);
        double absAz = Math.Abs(Math.Atan2(Math.Sin(azRad), Math.Cos(azRad)));
        double itdSec = (aHead / c) * (absAz + Math.Sin(absAz)) * (sinAz >= 0 ? 1.0 : -1.0);
        double dL = Math.Max(0.0, itdSec * fs);
        double dR = Math.Max(0.0, -itdSec * fs);

        float[] EarHrir(double theta, double delaySamp)
        {
            double alpha = (1.0 + 0.05) / 2.0 + (1.0 - 0.05) / 2.0 * Math.Cos(theta / (150.0 * Math.PI / 180.0) * Math.PI);
            alpha = Math.Clamp(alpha, 0.05, 1.0);
            double beta = 2.0 * c / aHead;
            double b0 = (2.0 * alpha * fs + beta) / (2.0 * fs + beta);
            double b1 = (-2.0 * alpha * fs + beta) / (2.0 * fs + beta);
            double a1 = (-2.0 * fs + beta) / (2.0 * fs + beta);

            var tmp = new double[n];
            double yPrev = 0.0, xPrev = 0.0;
            int d0 = (int)Math.Floor(delaySamp);
            double frac = delaySamp - d0;
            for (int i = 0; i < n; i++)
            {
                double x = (i == d0) ? (1.0 - frac) : (i == d0 + 1 ? frac : 0.0);
                double y = b0 * x + b1 * xPrev - a1 * yPrev;
                tmp[i] = y; xPrev = x; yPrev = y;
            }
            // 5-tap pinna reflection model (Brown & Duda 1998)
            double[] rho = { 0.5, -0.45, 0.35, -0.25, 0.18 };
            double[] aP = { 1.0, 2.0, 3.0, 4.5, 6.0 };
            double[] bP = { 2.0, 4.0, 7.0, 11.0, 13.0 };
            var outArr = new float[n];
            for (int i = 0; i < n; i++) outArr[i] = (float)tmp[i];
            for (int k = 0; k < 5; k++)
            {
                double tauMs = aP[k] * Math.Cos(theta * 0.5) * Math.Sin(0.5 * (Math.PI / 2.0 - elRad)) + bP[k] * 0.04;
                int dPinna = (int)Math.Round(Math.Max(1.0, tauMs * 0.08 * fs / 1000.0));
                float g = (float)(rho[k] * 0.22);
                for (int i = dPinna; i < n; i++) outArr[i] += g * (float)tmp[i - dPinna];
            }
            return outArr;
        }

        double thetaL = Math.Acos(Math.Clamp(-Math.Sin(azRad) * Math.Cos(elRad), -1.0, 1.0));
        double thetaR = Math.Acos(Math.Clamp(Math.Sin(azRad) * Math.Cos(elRad), -1.0, 1.0));
        return (EarHrir(thetaL, dL), EarHrir(thetaR, dR));
    }
}
