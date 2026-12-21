using System;
using System.Collections.Generic;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;

namespace AirPodsVirtualStudio;

public enum WinSourceKind { Demo, PinkNoise, SweepTone, LocalFile, VirtualCable }

public sealed record AudioDeviceItem(string Id, string FriendlyName)
{
    public override string ToString() => FriendlyName;
}

/// <summary>
/// Native Windows WASAPI 48 kHz Stereo Audio Engine powered by NAudio:
/// - Built-in Demo / Pink Noise / 4-14 kHz Ear-Canal Sweep Finder / Local File (MP3/WAV/FLAC/M4A)
/// - Live Virtual Cable / Capture Input -> RealtimeDSPEngine -> AirPods Pro 3 (Spotify full DSP!)
/// </summary>
public sealed class WindowsAudioEngine : IDisposable
{
    private const int SampleRate = 48000;
    private readonly RealtimeDSPEngine _dsp;

    public bool IsPlaying { get; private set; }
    public WinSourceKind SourceKind { get; private set; } = WinSourceKind.Demo;
    public float MasterVolume { get; set; } = 0.85f;
    public double SweepFreqHz { get; set; } = 7800.0;
    public bool SweepUseNarrowNoise { get; set; } = false;
    public string? LocalFilePath { get; private set; }
    public string StatusMessage { get; private set; } = "就绪";

    private WasapiOut? _wasapiOut;
    private WasapiCapture? _wasapiIn;
    private AudioFileReader? _fileReader;
    private BufferedWaveProvider? _cableBuffer;
    private readonly Lazy<float[]> _demoPcm;

    public WindowsAudioEngine(RealtimeDSPEngine dsp)
    {
        _dsp = dsp;
        _demoPcm = new Lazy<float[]>(GenerateDemoPcm);
    }

    public static List<AudioDeviceItem> ListOutputDevices()
    {
        var list = new List<AudioDeviceItem>();
        try
        {
            using var en = new MMDeviceEnumerator();
            foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
                list.Add(new AudioDeviceItem(d.ID, d.FriendlyName));
        }
        catch { }
        return list;
    }

    public static List<AudioDeviceItem> ListInputDevices()
    {
        var list = new List<AudioDeviceItem>();
        try
        {
            using var en = new MMDeviceEnumerator();
            foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active))
                list.Add(new AudioDeviceItem(d.ID, d.FriendlyName));
        }
        catch { }
        return list;
    }

    public void SetLocalFile(string path, string? outputDeviceId)
    {
        LocalFilePath = path;
        SourceKind = WinSourceKind.LocalFile;
        Start(outputDeviceId, null);
    }

    public void SelectSource(WinSourceKind kind, string? outputDeviceId, string? inputDeviceId = null)
    {
        SourceKind = kind;
        if (IsPlaying) Start(outputDeviceId, inputDeviceId);
    }

    public void Start(string? outputDeviceId, string? inputDeviceId)
    {
        Stop();
        try
        {
            using var en = new MMDeviceEnumerator();
            MMDevice outDev = !string.IsNullOrEmpty(outputDeviceId)
                ? en.GetDevice(outputDeviceId)
                : en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);

            ISampleProvider sourceProvider;
            if (SourceKind == WinSourceKind.VirtualCable)
            {
                MMDevice inDev = !string.IsNullOrEmpty(inputDeviceId)
                    ? en.GetDevice(inputDeviceId)
                    : en.GetDefaultAudioEndpoint(DataFlow.Capture, Role.Multimedia);

                _wasapiIn = new WasapiCapture(inDev, true, 25);
                var capFmt = _wasapiIn.WaveFormat;
                _cableBuffer = new BufferedWaveProvider(capFmt)
                {
                    DiscardOnBufferOverflow = true,
                    BufferDuration = TimeSpan.FromMilliseconds(160)
                };
                _wasapiIn.DataAvailable += (_, e) => _cableBuffer.AddSamples(e.Buffer, 0, e.BytesRecorded);
                _wasapiIn.StartRecording();

                ISampleProvider sp = _cableBuffer.ToSampleProvider();
                if (sp.WaveFormat.Channels == 1) sp = new MonoToStereoSampleProvider(sp);
                if (sp.WaveFormat.SampleRate != SampleRate) sp = new WdlResamplingSampleProvider(sp, SampleRate);
                sourceProvider = sp;
                StatusMessage = $"实时直通中: {inDev.FriendlyName} → DSP → {outDev.FriendlyName}";
            }
            else if (SourceKind == WinSourceKind.LocalFile && !string.IsNullOrEmpty(LocalFilePath))
            {
                _fileReader = new AudioFileReader(LocalFilePath);
                ISampleProvider sp = new LoopingFileProvider(_fileReader);
                if (sp.WaveFormat.Channels == 1) sp = new MonoToStereoSampleProvider(sp);
                if (sp.WaveFormat.SampleRate != SampleRate) sp = new WdlResamplingSampleProvider(sp, SampleRate);
                sourceProvider = sp;
                StatusMessage = $"播放本地音频 → {outDev.FriendlyName}";
            }
            else if (SourceKind == WinSourceKind.PinkNoise)
            {
                sourceProvider = new PinkNoiseProvider(SampleRate);
                StatusMessage = $"粉红噪声校准 → {outDev.FriendlyName}";
            }
            else if (SourceKind == WinSourceKind.SweepTone)
            {
                sourceProvider = new SweepToneProvider(SampleRate, () => SweepFreqHz, () => SweepUseNarrowNoise);
                StatusMessage = $"4–14 kHz 扫频寻峰 → {outDev.FriendlyName}";
            }
            else
            {
                sourceProvider = new DemoLoopProvider(SampleRate, _demoPcm.Value);
                StatusMessage = $"内置电钢鼓组试听 → {outDev.FriendlyName}";
            }

            var dspProvider = new DspSampleProvider(sourceProvider, _dsp, () => MasterVolume);
            _wasapiOut = new WasapiOut(outDev, AudioClientShareMode.Shared, true, 45);
            _wasapiOut.Init(dspProvider);
            _wasapiOut.Play();
            IsPlaying = true;
        }
        catch (Exception ex)
        {
            Stop();
            StatusMessage = $"音频启动失败: {ex.Message}";
        }
    }

    public void Stop()
    {
        IsPlaying = false;
        try { _wasapiIn?.StopRecording(); } catch { }
        try { _wasapiIn?.Dispose(); } catch { }
        _wasapiIn = null;
        _cableBuffer = null;

        try { _wasapiOut?.Stop(); } catch { }
        try { _wasapiOut?.Dispose(); } catch { }
        _wasapiOut = null;

        try { _fileReader?.Dispose(); } catch { }
        _fileReader = null;
    }

    public void Dispose() => Stop();

    private sealed class DspSampleProvider : ISampleProvider
    {
        private readonly ISampleProvider _src;
        private readonly RealtimeDSPEngine _dsp;
        private readonly Func<float> _vol;
        public WaveFormat WaveFormat => _src.WaveFormat;

        public DspSampleProvider(ISampleProvider src, RealtimeDSPEngine dsp, Func<float> vol)
        {
            _src = src; _dsp = dsp; _vol = vol;
        }

        public int Read(float[] buffer, int offset, int count)
        {
            int read = _src.Read(buffer, offset, count);
            if (read <= 0) return read;
            int frames = read / 2;
            _dsp.ProcessInterleaved(buffer, offset, frames);
            float v = _vol();
            int end = offset + frames * 2;
            for (int i = offset; i < end; i++) buffer[i] *= v;
            return frames * 2;
        }
    }

    private sealed class LoopingFileProvider : ISampleProvider
    {
        private readonly AudioFileReader _reader;
        public WaveFormat WaveFormat => _reader.WaveFormat;
        public LoopingFileProvider(AudioFileReader reader) => _reader = reader;
        public int Read(float[] buffer, int offset, int count)
        {
            int total = 0;
            while (total < count)
            {
                int r = _reader.Read(buffer, offset + total, count - total);
                if (r == 0)
                {
                    _reader.Position = 0;
                    r = _reader.Read(buffer, offset + total, count - total);
                    if (r == 0) break;
                }
                total += r;
            }
            return total;
        }
    }

    private sealed class DemoLoopProvider : ISampleProvider
    {
        private readonly float[] _pcm;
        private int _pos;
        public WaveFormat WaveFormat { get; }
        public DemoLoopProvider(int sr, float[] pcm)
        {
            WaveFormat = WaveFormat.CreateIeeeFloatWaveFormat(sr, 2);
            _pcm = pcm;
        }
        public int Read(float[] buffer, int offset, int count)
        {
            int len = _pcm.Length;
            for (int i = 0; i < count; i++)
            {
                buffer[offset + i] = _pcm[_pos++];
                if (_pos >= len) _pos = 0;
            }
            return count;
        }
    }

    private sealed class PinkNoiseProvider : ISampleProvider
    {
        private float b0L, b1L, b2L, b3L, b4L, b5L, b6L;
        private float b0R, b1R, b2R, b3R, b4R, b5R, b6R;
        private uint _seed = 987654321u;
        public WaveFormat WaveFormat { get; }
        public PinkNoiseProvider(int sr) => WaveFormat = WaveFormat.CreateIeeeFloatWaveFormat(sr, 2);
        private float Rnd() { _seed = _seed * 1664525u + 1013904223u; return (_seed / 4294967296f) * 2f - 1f; }
        public int Read(float[] buffer, int offset, int count)
        {
            int frames = count / 2;
            for (int i = 0; i < frames; i++)
            {
                float wL = Rnd();
                b0L = 0.99886f * b0L + wL * 0.0555179f; b1L = 0.99332f * b1L + wL * 0.0750759f;
                b2L = 0.96900f * b2L + wL * 0.1538520f; b3L = 0.86650f * b3L + wL * 0.3104856f;
                b4L = 0.55000f * b4L + wL * 0.5329522f; b5L = -0.7616f * b5L - wL * 0.0168980f;
                buffer[offset + i * 2] = (b0L + b1L + b2L + b3L + b4L + b5L + b6L + wL * 0.5362f) * 0.045f;
                b6L = wL * 0.115926f;

                float wR = Rnd();
                b0R = 0.99886f * b0R + wR * 0.0555179f; b1R = 0.99332f * b1R + wR * 0.0750759f;
                b2R = 0.96900f * b2R + wR * 0.1538520f; b3R = 0.86650f * b3R + wR * 0.3104856f;
                b4R = 0.55000f * b4R + wR * 0.5329522f; b5R = -0.7616f * b5R - wR * 0.0168980f;
                buffer[offset + i * 2 + 1] = (b0R + b1R + b2R + b3R + b4R + b5R + b6R + wR * 0.5362f) * 0.045f;
                b6R = wR * 0.115926f;
            }
            return frames * 2;
        }
    }

    private sealed class SweepToneProvider : ISampleProvider
    {
        private readonly int _sr;
        private readonly Func<double> _freq;
        private readonly Func<bool> _useNoise;
        private double _phase, _smoothFreq = 7800.0;
        private double _z1A, _z2A, _z1B, _z2B;
        private uint _seed = 246813579u;
        public WaveFormat WaveFormat { get; }
        public SweepToneProvider(int sr, Func<double> freq, Func<bool> useNoise)
        {
            _sr = sr; _freq = freq; _useNoise = useNoise;
            WaveFormat = WaveFormat.CreateIeeeFloatWaveFormat(sr, 2);
        }
        private double Rnd() { _seed = _seed * 1664525u + 1013904223u; return (_seed / 4294967296.0) * 2.0 - 1.0; }
        public int Read(float[] buffer, int offset, int count)
        {
            int frames = count / 2;
            double target = Math.Clamp(_freq(), 1000.0, 16000.0);
            bool noise = _useNoise();
            double w0 = 2.0 * Math.PI * _smoothFreq / _sr;
            double alpha = Math.Sin(w0) / (2.0 * 8.65);
            double a0 = 1.0 + alpha;
            double b0 = alpha / a0, a1 = (-2.0 * Math.Cos(w0)) / a0, a2 = (1.0 - alpha) / a0;
            for (int i = 0; i < frames; i++)
            {
                _smoothFreq += (target - _smoothFreq) * 0.0025;
                float s;
                if (!noise)
                {
                    _phase += 2.0 * Math.PI * _smoothFreq / _sr;
                    if (_phase >= 2.0 * Math.PI) _phase -= 2.0 * Math.PI;
                    s = (float)(Math.Sin(_phase) * 0.16);
                }
                else
                {
                    double x = Rnd();
                    double yA = b0 * x + _z1A; _z1A = -a1 * yA + _z2A; _z2A = -b0 * x - a2 * yA;
                    double yB = b0 * yA + _z1B; _z1B = -a1 * yB + _z2B; _z2B = -b0 * yA - a2 * yB;
                    s = Math.Clamp((float)(yB * 1.15), -0.45f, 0.45f);
                }
                buffer[offset + i * 2] = s;
                buffer[offset + i * 2 + 1] = s;
            }
            return frames * 2;
        }
    }

    private static float[] GenerateDemoPcm()
    {
        int n = 8 * SampleRate;
        var outArr = new float[n * 2];
        (double s, double e, double[] notes)[] chords =
        {
            (0.0, 2.0, new[] { 130.81, 196.00, 246.94, 293.66, 329.63 }),
            (2.0, 4.0, new[] { 110.00, 164.81, 246.94, 261.63, 329.63 }),
            (4.0, 6.0, new[] { 87.31, 174.61, 220.00, 261.63, 329.63 }),
            (6.0, 8.0, new[] { 98.00, 196.00, 246.94, 293.66, 392.00 })
        };
        foreach (var (s, e, notes) in chords)
        {
            int i0 = (int)(s * SampleRate), i1 = (int)(e * SampleRate);
            for (int i = i0; i < i1; i++)
            {
                double lt = (i - i0) / (double)SampleRate;
                double env = Math.Min(lt / 0.025, 1.0) * Math.Exp(-lt * 0.72);
                double lSum = 0, rSum = 0;
                for (int k = 0; k < notes.Length; k++)
                {
                    double f = notes[k];
                    double pan = -0.85 + 1.70 * k / (notes.Length - 1);
                    double v = (0.68 * Math.Sin(2 * Math.PI * f * lt) +
                                0.22 * Math.Sin(4 * Math.PI * f * lt) * Math.Exp(-lt * 1.4) +
                                0.08 * Math.Sin(6 * Math.PI * f * lt) * Math.Exp(-lt * 2.6)) * env * 0.14;
                    lSum += v * Math.Sqrt(0.5 * (1.0 - pan));
                    rSum += v * Math.Sqrt(0.5 * (1.0 + pan));
                }
                outArr[i * 2] += (float)lSum;
                outArr[i * 2 + 1] += (float)rSum;
            }
        }
        uint seed = 12345u;
        double Rnd() { seed = seed * 1664525u + 1013904223u; return (seed / 4294967296.0) * 2.0 - 1.0; }
        for (int beat = 0; beat < 16; beat++)
        {
            int bIdx = (int)(beat * 0.5 * SampleRate);
            if (beat % 2 == 0)
            {
                double phase = 0;
                int kLen = (int)(0.18 * SampleRate);
                for (int j = 0; j < kLen && bIdx + j < n; j++)
                {
                    double kt = j / (double)SampleRate;
                    phase += 2 * Math.PI * (46.0 + 98.0 * Math.Exp(-kt * 28.0)) / SampleRate;
                    float kick = (float)(Math.Sin(phase) * Math.Exp(-kt * 15.0) * 0.34);
                    outArr[(bIdx + j) * 2] += kick;
                    outArr[(bIdx + j) * 2 + 1] += kick;
                }
            }
            int hLen = (int)(0.055 * SampleRate);
            double prev = 0;
            double lP = beat % 2 == 0 ? 0.92 : 0.14, rP = beat % 2 == 0 ? 0.14 : 0.92;
            for (int j = 0; j < hLen && bIdx + j < n; j++)
            {
                double cur = Rnd();
                double hp = (cur - prev) * 0.5 * Math.Exp(-(j / (double)SampleRate) * 55.0) * 0.14;
                prev = cur;
                outArr[(bIdx + j) * 2] += (float)(hp * lP);
                outArr[(bIdx + j) * 2 + 1] += (float)(hp * rP);
            }
        }
        return outArr;
    }
}
