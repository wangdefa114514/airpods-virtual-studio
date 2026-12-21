using System;
using System.Numerics;

namespace AirPodsVirtualStudio;

/// <summary>
/// Real-time 48 kHz Windows DSP Engine (zero GC on audio callback):
/// - Cascaded double-precision RBJ Biquads
/// - True-Stereo 2x2 Partitioned Overlap-Add FFT Convolver (block=512, FFT=1024)
/// - Open-Back Angled-Driver / Electrostatic / Zelkova Wood-Cup Micro-Reflections (zero mono-izing crossfeed)
/// - Vacuum-Tube 2nd-Order Harmonic Warmth + DC Blocker (HE 90 / HE 1)
/// - M/S Native Open-Back Stereo Width + Soft Brickwall Limiter
/// </summary>
public sealed class RealtimeDSPEngine
{
    private readonly KemarHrirEngine _hrir;
    private readonly double _fs;
    private readonly object _lock = new();

    private DSPConfig _config = new();
    private int _numBiquads;
    private double[] _b0 = Array.Empty<double>(), _b1 = Array.Empty<double>(), _b2 = Array.Empty<double>();
    private double[] _a1 = Array.Empty<double>(), _a2 = Array.Empty<double>();
    private double[] _z1L = Array.Empty<double>(), _z2L = Array.Empty<double>();
    private double[] _z1R = Array.Empty<double>(), _z2R = Array.Empty<double>();

    private float _preampLin = 0.72f;
    private float _bypassMatchLin = 0.72f;
    private float _tubeK;
    private float _dcStateL, _dcStateR, _dcPrevInL, _dcPrevInR;

    private CupAcoustics _cupAcoustics = CupAcoustics.None;
    private float _cupWet;
    private readonly float[] _cupRingL = new float[512];
    private readonly float[] _cupRingR = new float[512];
    private int _cupPos;
    private float _woodLpL, _woodLpR;

    private const int BlockSize = 512;
    private const int FftSize = 1024;
    private int _numParts;
    private float[][] _hLLRe = Array.Empty<float[]>(), _hLLIm = Array.Empty<float[]>();
    private float[][] _hLRRe = Array.Empty<float[]>(), _hLRIm = Array.Empty<float[]>();
    private float[][] _hRLRe = Array.Empty<float[]>(), _hRLIm = Array.Empty<float[]>();
    private float[][] _hRRRe = Array.Empty<float[]>(), _hRRIm = Array.Empty<float[]>();
    private float[][] _fdlLRe = Array.Empty<float[]>(), _fdlLIm = Array.Empty<float[]>();
    private float[][] _fdlRRe = Array.Empty<float[]>(), _fdlRIm = Array.Empty<float[]>();
    private int _fdlIdx;

    private readonly float[] _inAccL = new float[BlockSize];
    private readonly float[] _inAccR = new float[BlockSize];
    private int _inPos;
    private readonly float[] _outBlkL = new float[BlockSize];
    private readonly float[] _outBlkR = new float[BlockSize];
    private readonly float[] _ovlL = new float[BlockSize];
    private readonly float[] _ovlR = new float[BlockSize];

    private readonly float[] _accLRe = new float[FftSize], _accLIm = new float[FftSize];
    private readonly float[] _accRRe = new float[FftSize], _accRIm = new float[FftSize];

    private readonly float[] _cosTable = new float[FftSize / 2];
    private readonly float[] _sinTable = new float[FftSize / 2];
    private readonly int[] _bitRev = new int[FftSize];

    public TrueStereoBRIR? LastBrir { get; private set; }

    public RealtimeDSPEngine(KemarHrirEngine hrir, double fs = 48000.0)
    {
        _hrir = hrir;
        _fs = fs;
        for (int i = 0; i < FftSize / 2; i++)
        {
            double ang = -2.0 * Math.PI * i / FftSize;
            _cosTable[i] = (float)Math.Cos(ang);
            _sinTable[i] = (float)Math.Sin(ang);
        }
        int bits = BitOperations.TrailingZeroCount(FftSize);
        for (int i = 0; i < FftSize; i++)
        {
            int rev = 0, x = i;
            for (int b = 0; b < bits; b++) { rev = (rev << 1) | (x & 1); x >>= 1; }
            _bitRev[i] = rev;
        }
        ApplyConfig(new DSPConfig(), rebuildBrir: true);
    }

    public void ApplyConfig(DSPConfig newCfg, bool rebuildBrir)
    {
        var copy = newCfg.Clone();
        var filters = copy.ActiveFilters();
        int n = filters.Count;
        var nb0 = new double[n]; var nb1 = new double[n]; var nb2 = new double[n];
        var na1 = new double[n]; var na2 = new double[n];
        for (int i = 0; i < n; i++)
        {
            var c = filters[i].RbjCoeffs(_fs);
            nb0[i] = c[0]; nb1[i] = c[1]; nb2[i] = c[2]; na1[i] = c[3]; na2[i] = c[4];
        }
        double preDb = copy.ComputePreampDb(filters);
        float preLin = (float)Math.Pow(10.0, preDb / 20.0);
        float bypLin = (float)Math.Pow(10.0, Math.Min(preDb, -3.5) / 20.0);
        double intensity = Math.Clamp(copy.CharacterIntensityPct / 100.0, 0.4, 1.6);
        float newTubeK = (copy.Mode == AudioMode.Headphone && copy.HeadphonePreset.TubeDriveDb > -110.0)
            ? (float)Math.Min(2.2 * Math.Pow(10.0, copy.HeadphonePreset.TubeDriveDb / 20.0) * intensity, 0.28)
            : 0f;
        var newCup = copy.Mode == AudioMode.Headphone ? copy.HeadphonePreset.CupAcoustics : CupAcoustics.None;
        double fecScale = copy.HeadphonePreset.IsOpenBack ? (0.40 + 0.60 * copy.FecPinnaCouplingPct / 100.0) : 1.0;
        float newCupWet = (float)Math.Clamp(intensity * fecScale, 0.0, 1.5);

        float[][][]? newParts = null;
        int newNParts = 0;
        if (copy.Mode == AudioMode.Studio && (rebuildBrir || _numParts == 0))
        {
            var brir = StudioBrirEngine.Generate(copy, _hrir, _fs);
            LastBrir = brir;
            int np = (brir.LL.Length + BlockSize - 1) / BlockSize;
            newNParts = np;

            (float[][] re, float[][] im) Partition(float[] ir)
            {
                var reArr = new float[np][];
                var imArr = new float[np][];
                for (int p = 0; p < np; p++)
                {
                    reArr[p] = new float[FftSize];
                    imArr[p] = new float[FftSize];
                    int start = p * BlockSize;
                    int cnt = Math.Min(BlockSize, ir.Length - start);
                    Array.Copy(ir, start, reArr[p], 0, cnt);
                    FftInPlace(reArr[p], imArr[p], false);
                }
                return (reArr, imArr);
            }

            var (llR, llI) = Partition(brir.LL);
            var (lrR, lrI) = Partition(brir.LR);
            var (rlR, rlI) = Partition(brir.RL);
            var (rrR, rrI) = Partition(brir.RR);
            newParts = new[] { llR, llI, lrR, lrI, rlR, rlI, rrR, rrI };
        }

        lock (_lock)
        {
            _config = copy;
            _numBiquads = n;
            _b0 = nb0; _b1 = nb1; _b2 = nb2; _a1 = na1; _a2 = na2;
            if (_z1L.Length != n)
            {
                _z1L = new double[n]; _z2L = new double[n];
                _z1R = new double[n]; _z2R = new double[n];
            }
            _preampLin = preLin;
            _bypassMatchLin = bypLin;
            _tubeK = newTubeK;
            _cupAcoustics = newCup;
            _cupWet = newCupWet;

            if (newParts != null)
            {
                _numParts = newNParts;
                _hLLRe = newParts[0]; _hLLIm = newParts[1];
                _hLRRe = newParts[2]; _hLRIm = newParts[3];
                _hRLRe = newParts[4]; _hRLIm = newParts[5];
                _hRRRe = newParts[6]; _hRRIm = newParts[7];
                _fdlLRe = new float[newNParts][]; _fdlLIm = new float[newNParts][];
                _fdlRRe = new float[newNParts][]; _fdlRIm = new float[newNParts][];
                for (int p = 0; p < newNParts; p++)
                {
                    _fdlLRe[p] = new float[FftSize]; _fdlLIm[p] = new float[FftSize];
                    _fdlRRe[p] = new float[FftSize]; _fdlRIm[p] = new float[FftSize];
                }
                _fdlIdx = 0; _inPos = 0;
                Array.Clear(_ovlL); Array.Clear(_ovlR);
                Array.Clear(_outBlkL); Array.Clear(_outBlkR);
            }
        }
    }

    public void ProcessInterleaved(float[] buf, int offset, int frameCount)
    {
        lock (_lock)
        {
            if (_config.Bypass)
            {
                float g = _bypassMatchLin;
                int end = offset + frameCount * 2;
                for (int i = offset; i < end; i++) buf[i] *= g;
                return;
            }

            float pre = _preampLin;
            bool isStudio = _config.Mode == AudioMode.Studio && _numParts > 0;
            int nb = _numBiquads;
            float presetWidth = _config.Mode == AudioMode.Headphone
                ? (100f + (_config.HeadphonePreset.NativeWidthPct - 100) * (_config.CharacterIntensityPct / 100f)) / 100f
                : 1f;
            float wRatio = (_config.StereoWidthPct / 100f) * presetWidth;
            bool doWidth = Math.Abs(wRatio - 1f) > 0.01f;
            float midG = doWidth ? (float)(1.0 / Math.Sqrt(0.5 + 0.5 * wRatio * wRatio)) : 1f;
            float sideG = wRatio * midG;
            var cupMode = _cupAcoustics;
            float cw = _cupWet;

            for (int i = 0; i < frameCount; i++)
            {
                float l = buf[offset + i * 2] * pre;
                float r = buf[offset + i * 2 + 1] * pre;

                if (isStudio)
                {
                    _inAccL[_inPos] = l;
                    _inAccR[_inPos] = r;
                    l = _outBlkL[_inPos];
                    r = _outBlkR[_inPos];
                    _inPos++;
                    if (_inPos == BlockSize)
                    {
                        _inPos = 0;
                        RunPartitionedBlock();
                    }
                }

                double dl = l, dr = r;
                for (int k = 0; k < nb; k++)
                {
                    double yl = _b0[k] * dl + _z1L[k];
                    _z1L[k] = _b1[k] * dl - _a1[k] * yl + _z2L[k];
                    _z2L[k] = _b2[k] * dl - _a2[k] * yl;
                    dl = yl;

                    double yr = _b0[k] * dr + _z1R[k];
                    _z1R[k] = _b1[k] * dr - _a1[k] * yr + _z2R[k];
                    _z2R[k] = _b2[k] * dr - _a2[k] * yr;
                    dr = yr;
                }
                l = (float)dl; r = (float)dr;

                if (cupMode != CupAcoustics.None && cw > 0.01f)
                {
                    _cupRingL[_cupPos] = l;
                    _cupRingR[_cupPos] = r;
                    switch (cupMode)
                    {
                        case CupAcoustics.OpenAngledWide:
                        {
                            float refL = 0.14f * _cupRingL[(_cupPos - 23) & 511] -
                                         0.09f * _cupRingL[(_cupPos - 59) & 511] +
                                         0.06f * _cupRingL[(_cupPos - 131) & 511] -
                                         0.05f * _cupRingR[(_cupPos - 97) & 511];
                            float refR = 0.14f * _cupRingR[(_cupPos - 29) & 511] -
                                         0.09f * _cupRingR[(_cupPos - 67) & 511] +
                                         0.06f * _cupRingR[(_cupPos - 149) & 511] -
                                         0.05f * _cupRingL[(_cupPos - 103) & 511];
                            l = (l + refL * cw) * 0.94f;
                            r = (r + refR * cw) * 0.94f;
                            break;
                        }
                        case CupAcoustics.ElectrostaticOpen:
                        {
                            float refL = 0.11f * _cupRingL[(_cupPos - 19) & 511] +
                                         0.07f * _cupRingL[(_cupPos - 73) & 511] -
                                         0.04f * _cupRingR[(_cupPos - 113) & 511];
                            float refR = 0.11f * _cupRingR[(_cupPos - 23) & 511] +
                                         0.07f * _cupRingR[(_cupPos - 79) & 511] -
                                         0.04f * _cupRingL[(_cupPos - 127) & 511];
                            l = (l + refL * cw) * 0.95f;
                            r = (r + refR * cw) * 0.95f;
                            break;
                        }
                        case CupAcoustics.ZelkovaWood:
                        {
                            float rawL = 0.22f * _cupRingL[(_cupPos - 65) & 511] -
                                         0.14f * _cupRingL[(_cupPos - 121) & 511] +
                                         0.09f * _cupRingL[(_cupPos - 187) & 511];
                            float rawR = 0.22f * _cupRingR[(_cupPos - 75) & 511] -
                                         0.14f * _cupRingR[(_cupPos - 137) & 511] +
                                         0.09f * _cupRingR[(_cupPos - 207) & 511];
                            _woodLpL += 0.34f * (rawL - _woodLpL);
                            _woodLpR += 0.34f * (rawR - _woodLpR);
                            l = (l + _woodLpL * cw) * 0.92f;
                            r = (r + _woodLpR * cw) * 0.92f;
                            break;
                        }
                    }
                    _cupPos = (_cupPos + 1) & 511;
                }

                if (_tubeK > 0f)
                {
                    float yl = l + _tubeK * l * l - 0.18f * _tubeK * l * l * l;
                    float yr = r + _tubeK * r * r - 0.18f * _tubeK * r * r * r;
                    _dcStateL = yl - _dcPrevInL + 0.9984f * _dcStateL;
                    _dcPrevInL = yl;
                    _dcStateR = yr - _dcPrevInR + 0.9984f * _dcStateR;
                    _dcPrevInR = yr;
                    l = _dcStateL; r = _dcStateR;
                }

                if (doWidth)
                {
                    float m = 0.5f * (l + r) * midG;
                    float s = 0.5f * (l - r) * sideG;
                    l = m + s; r = m - s;
                }

                buf[offset + i * 2] = SoftLimit(l);
                buf[offset + i * 2 + 1] = SoftLimit(r);
            }
        }
    }

    private static float SoftLimit(float x)
    {
        if (x > 0.92f) return 0.92f + 0.07f * MathF.Tanh((x - 0.92f) / 0.07f);
        if (x < -0.92f) return -0.92f + 0.07f * MathF.Tanh((x + 0.92f) / 0.07f);
        return x;
    }

    private void RunPartitionedBlock()
    {
        var fLRe = _fdlLRe[_fdlIdx]; var fLIm = _fdlLIm[_fdlIdx];
        var fRRe = _fdlRRe[_fdlIdx]; var fRIm = _fdlRIm[_fdlIdx];
        Array.Copy(_inAccL, 0, fLRe, 0, BlockSize);
        Array.Clear(fLRe, BlockSize, BlockSize);
        Array.Clear(fLIm, 0, FftSize);
        Array.Copy(_inAccR, 0, fRRe, 0, BlockSize);
        Array.Clear(fRRe, BlockSize, BlockSize);
        Array.Clear(fRIm, 0, FftSize);

        FftInPlace(fLRe, fLIm, false);
        FftInPlace(fRRe, fRIm, false);

        Array.Clear(_accLRe); Array.Clear(_accLIm);
        Array.Clear(_accRRe); Array.Clear(_accRIm);

        int np = _numParts;
        for (int p = 0; p < np; p++)
        {
            int idx = (_fdlIdx - p + np) % np;
            var xLRe = _fdlLRe[idx]; var xLIm = _fdlLIm[idx];
            var xRRe = _fdlRRe[idx]; var xRIm = _fdlRIm[idx];
            var llR = _hLLRe[p]; var llI = _hLLIm[p];
            var lrR = _hLRRe[p]; var lrI = _hLRIm[p];
            var rlR = _hRLRe[p]; var rlI = _hRLIm[p];
            var rrR = _hRRRe[p]; var rrI = _hRRIm[p];

            for (int k = 0; k < FftSize; k++)
            {
                float xlR = xLRe[k], xlI = xLIm[k];
                float xrR = xRRe[k], xrI = xRIm[k];
                _accLRe[k] += (xlR * llR[k] - xlI * llI[k]) + (xrR * rlR[k] - xrI * rlI[k]);
                _accLIm[k] += (xlR * llI[k] + xlI * llR[k]) + (xrR * rlI[k] + xrI * rlR[k]);
                _accRRe[k] += (xlR * lrR[k] - xlI * lrI[k]) + (xrR * rrR[k] - xrI * rrI[k]);
                _accRIm[k] += (xlR * lrI[k] + xlI * lrR[k]) + (xrR * rrI[k] + xrI * rrR[k]);
            }
        }

        FftInPlace(_accLRe, _accLIm, true);
        FftInPlace(_accRRe, _accRIm, true);

        for (int k = 0; k < BlockSize; k++)
        {
            _outBlkL[k] = _accLRe[k] + _ovlL[k];
            _outBlkR[k] = _accRRe[k] + _ovlR[k];
            _ovlL[k] = _accLRe[BlockSize + k];
            _ovlR[k] = _accRRe[BlockSize + k];
        }
        _fdlIdx = (_fdlIdx + 1) % np;
    }

    private void FftInPlace(float[] re, float[] im, bool inverse)
    {
        for (int i = 0; i < FftSize; i++)
        {
            int j = _bitRev[i];
            if (j > i)
            {
                (re[i], re[j]) = (re[j], re[i]);
                (im[i], im[j]) = (im[j], im[i]);
            }
        }
        float sign = inverse ? -1f : 1f;
        for (int size = 2; size <= FftSize; size <<= 1)
        {
            int half = size >> 1;
            int step = FftSize / size;
            for (int i = 0; i < FftSize; i += size)
            {
                int k = 0;
                for (int j = 0; j < half; j++)
                {
                    float wr = _cosTable[k];
                    float wi = _sinTable[k] * sign;
                    int u = i + j, v = u + half;
                    float tr = wr * re[v] - wi * im[v];
                    float ti = wr * im[v] + wi * re[v];
                    re[v] = re[u] - tr; im[v] = im[u] - ti;
                    re[u] += tr; im[u] += ti;
                    k += step;
                }
            }
        }
        if (inverse)
        {
            float invN = 1f / FftSize;
            for (int i = 0; i < FftSize; i++) { re[i] *= invN; im[i] *= invN; }
        }
    }
}
