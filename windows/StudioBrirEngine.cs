using System;

namespace AirPodsVirtualStudio;

public sealed record TrueStereoBRIR(float[] LL, float[] LR, float[] RL, float[] RR, double Rt60);

public static class StudioBrirEngine
{
    public static double ComputeRt60(DSPConfig cfg)
    {
        double l = cfg.RoomLength, w = cfg.RoomWidth, h = cfg.RoomHeight;
        var tr = cfg.Treatment;
        double v = l * w * h;
        double[] areas = { w * h, w * h, l * h, l * h, l * w, l * w };
        double[] alphas = { tr.F, tr.B, tr.L, tr.R, tr.Fl, tr.Ce };
        double s = 0.0, aBar = 0.0;
        for (int i = 0; i < 6; i++) { s += areas[i]; aBar += areas[i] * alphas[i]; }
        aBar = Math.Clamp(aBar / s, 0.05, 0.92);
        return (0.161 * v) / Math.Max(-s * Math.Log(1.0 - aBar) + 4.0 * 0.0012 * v, 1e-5);
    }

    public static TrueStereoBRIR Generate(DSPConfig cfg, KemarHrirEngine hrirEngine, double fs = 48000.0)
    {
        double L = cfg.RoomLength, W = cfg.RoomWidth, H = cfg.RoomHeight;
        var tr = cfg.Treatment;
        double rt60 = ComputeRt60(cfg);
        int irLen = Math.Clamp((int)Math.Round((rt60 * 1.25 + 0.08) * fs), 8192, 16384);
        double earZ = Math.Min(1.22, H * 0.45);
        double lisX = W * 0.5, lisY = L * 0.62;
        double tri = Math.Min(Math.Min(W * 0.54, L * 0.40), 2.35);
        double spkY = Math.Max(0.55, lisY - tri * 0.78);
        double spkLX = Math.Max(0.35, W * 0.5 - tri * 0.52);
        double spkRX = Math.Min(W - 0.35, W * 0.5 + tri * 0.52);
        double yawRad = cfg.HeadYawDeg * Math.PI / 180.0;
        const double c = 343.0;
        const int orderMax = 3;
        double offAxisCut = cfg.Speaker.OffAxisCut;

        void InjectHrir(double[] dest, float[] hrir, double exactDelay, double gain, double lpfHz)
        {
            int idx0 = (int)Math.Floor(exactDelay);
            double frac = exactDelay - idx0;
            int nTaps = hrir.Length;
            if (idx0 < 0 || idx0 + nTaps + 2 >= irLen) return;
            bool useLp = lpfHz < fs * 0.42;
            double p = useLp ? Math.Exp(-1.0 / (fs / (2.0 * Math.PI * Math.Max(600.0, lpfHz)))) : 0.0;
            double yState = 0.0;
            for (int k = 0; k < nTaps; k++)
            {
                double sVal = hrir[k] * gain;
                if (useLp) { yState = (1.0 - p) * sVal + p * yState; sVal = yState; }
                dest[idx0 + k] += sVal * (1.0 - frac);
                dest[idx0 + k + 1] += sVal * frac;
            }
        }

        double rxL = Math.Sqrt(1.0 - tr.L), rxR = Math.Sqrt(1.0 - tr.R);
        double ryF = Math.Sqrt(1.0 - tr.F), ryB = Math.Sqrt(1.0 - tr.B);
        double rzFl = Math.Sqrt(1.0 - tr.Fl), rzCe = Math.Sqrt(1.0 - tr.Ce);

        (double[] EarL, double[] EarR) RenderSpeaker(double sx, double sy, double sz, bool isLeftSpk)
        {
            var eL = new double[irLen];
            var eR = new double[irLen];
            double dist0 = Math.Sqrt((sx - lisX) * (sx - lisX) + (sy - lisY) * (sy - lisY) + (sz - earZ) * (sz - earZ));

            for (int nx = -orderMax; nx <= orderMax; nx++)
            for (int ny = -orderMax; ny <= orderMax; ny++)
            for (int nz = -orderMax; nz <= orderMax; nz++)
            {
                int ord = Math.Abs(nx) + Math.Abs(ny) + Math.Abs(nz);
                if (ord > orderMax) continue;

                double ix = (nx & 1) == 0 ? nx * W + sx : (nx + 1) * W - sx;
                double iy = (ny & 1) == 0 ? ny * L + sy : (ny + 1) * L - sy;
                double iz = (nz & 1) == 0 ? nz * H + sz : (nz + 1) * H - sz;

                double dx = ix - lisX, dy = iy - lisY, dz = iz - earZ;
                double dist = Math.Sqrt(dx * dx + dy * dy + dz * dz);
                if (dist < 0.25) continue;

                double relDelay = ((dist - dist0) / c) * fs + 24.0;
                if (relDelay < 0 || relDelay >= irLen - 200) continue;

                int nL = (Math.Abs(nx) + (nx < 0 ? 1 : 0)) / 2;
                int nR = Math.Abs(nx) - nL;
                int nF = (Math.Abs(ny) + (ny < 0 ? 1 : 0)) / 2;
                int nB = Math.Abs(ny) - nF;
                int nFl = (Math.Abs(nz) + (nz < 0 ? 1 : 0)) / 2;
                int nCe = Math.Abs(nz) - nFl;

                double refl = Math.Pow(rxL, nL) * Math.Pow(rxR, nR) *
                              Math.Pow(ryF, nF) * Math.Pow(ryB, nB) *
                              Math.Pow(rzFl, nFl) * Math.Pow(rzCe, nCe);
                double atten = (dist0 / dist) * refl * Math.Exp(-0.0007 * dist);
                if (ord > 0) atten *= (1.0 - 0.12 * tr.Diff * ord);

                double az = Math.Atan2(dx, -dy) - yawRad;
                double el = Math.Atan2(dz, Math.Max(1e-6, Math.Sqrt(dx * dx + dy * dy)));
                var (hL, hR) = hrirEngine.GetHrir(az, el, cfg.HrirMode, fs);

                double lpf = ord == 0 ? fs * 0.48 : Math.Max(1400.0, offAxisCut * Math.Pow(0.76, ord));
                // Li et al. (2018) contralateral early-reflection boost for natural externalization
                double boostL = (ord >= 1 && !isLeftSpk) ? 1.18 : 1.0;
                double boostR = (ord >= 1 && isLeftSpk) ? 1.18 : 1.0;

                InjectHrir(eL, hL, relDelay, atten * boostL, lpf);
                InjectHrir(eR, hR, relDelay, atten * boostR, lpf);
            }

            // Diffuse FDN-like late reverb tail (Eyring RT60, decorrelated L/R)
            int tailStart = (int)(0.022 * fs);
            double decayRate = 6.907755 / Math.Max(rt60, 0.12);
            double tailScale = 0.058 * (1.0 - 0.45 * tr.Diff);
            uint seedL = isLeftSpk ? 114514u : 223344u;
            uint seedR = isLeftSpk ? 1919810u : 556677u;
            double lpL = 0.0, lpR = 0.0;
            for (int i = tailStart; i < irLen; i++)
            {
                double t = (i - tailStart) / fs;
                double env = Math.Min(t / 0.018, 1.0) * Math.Exp(-decayRate * t) * tailScale;
                seedL = seedL * 1664525u + 1013904223u;
                seedR = seedR * 1664525u + 1013904223u;
                double wL = (seedL / 4294967296.0) * 2.0 - 1.0;
                double wR = (seedR / 4294967296.0) * 2.0 - 1.0;
                lpL += 0.22 * (wL - lpL);
                lpR += 0.22 * (wR - lpR);
                eL[i] += lpL * env;
                eR[i] += lpR * env;
            }
            return (eL, eR);
        }

        var (ll, lr) = RenderSpeaker(spkLX, spkY, earZ, true);
        var (rl, rr) = RenderSpeaker(spkRX, spkY, earZ, false);

        double eSum = 0.0;
        for (int i = 0; i < irLen; i++)
            eSum += ll[i] * ll[i] + lr[i] * lr[i] + rl[i] * rl[i] + rr[i] * rr[i];
        float norm = (float)(1.0 / Math.Sqrt(Math.Max(eSum * 0.5, 1e-12)));

        var fLL = new float[irLen]; var fLR = new float[irLen];
        var fRL = new float[irLen]; var fRR = new float[irLen];
        for (int i = 0; i < irLen; i++)
        {
            fLL[i] = (float)(ll[i] * norm);
            fLR[i] = (float)(lr[i] * norm);
            fRL[i] = (float)(rl[i] * norm);
            fRR[i] = (float)(rr[i] * norm);
        }
        return new TrueStereoBRIR(fLL, fLR, fRL, fRR, rt60);
    }
}
