"""Core audiophile DSP engine for AirPods Pro 3 Virtual Studio & Headphone Museum.

Implements:
- RBJ Audio EQ Cookbook parametric biquad filters (PK, LS, HS, LP, HP)
- Cascaded frequency response evaluation & automatic anti-clipping preamp calculation
- Minimum-phase FIR / biquad impulse response generation
- Subtle vacuum-tube even-order harmonic saturation with DC blocking
- True-Stereo 2x2 matrix FFT convolution (LL, LR, RL, RR -> 4ch 48kHz WAV)
- 24-bit/48kHz WAV audio I/O with automatic resampling and soft-clip safety
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Iterable, List, Optional, Sequence, Tuple
import math
import numpy as np
from scipy import signal
import soundfile as sf

DEFAULT_SR = 48000


@dataclass(frozen=True)
class BiquadFilter:
    """Parametric EQ biquad specification."""
    ftype: str  # 'PK', 'LS', 'HS', 'LP', 'HP'
    freq: float  # Hz
    gain_db: float = 0.0  # dB (ignored for LP/HP)
    q: float = 0.7071  # Q factor (or slope S for shelves if converted)

    def coefficients(self, fs: int = DEFAULT_SR) -> Tuple[np.ndarray, np.ndarray]:
        """Compute RBJ biquad (b, a) normalized coefficients."""
        ftype = self.ftype.upper()
        f0 = float(np.clip(self.freq, 10.0, fs * 0.49))
        q = max(float(self.q), 0.1)
        w0 = 2.0 * math.pi * f0 / fs
        cos_w0 = math.cos(w0)
        sin_w0 = math.sin(w0)
        A = 10.0 ** (self.gain_db / 40.0)

        if ftype == "PK":
            alpha = sin_w0 / (2.0 * q)
            b0 = 1.0 + alpha * A
            b1 = -2.0 * cos_w0
            b2 = 1.0 - alpha * A
            a0 = 1.0 + alpha / A
            a1 = -2.0 * cos_w0
            a2 = 1.0 - alpha / A
        elif ftype == "LS":
            # RBJ low shelf using Q parameterization
            alpha = sin_w0 / (2.0 * q)
            two_sqrt_a_alpha = 2.0 * math.sqrt(A) * alpha
            b0 = A * ((A + 1.0) - (A - 1.0) * cos_w0 + two_sqrt_a_alpha)
            b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cos_w0)
            b2 = A * ((A + 1.0) - (A - 1.0) * cos_w0 - two_sqrt_a_alpha)
            a0 = (A + 1.0) + (A - 1.0) * cos_w0 + two_sqrt_a_alpha
            a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cos_w0)
            a2 = (A + 1.0) + (A - 1.0) * cos_w0 - two_sqrt_a_alpha
        elif ftype == "HS":
            alpha = sin_w0 / (2.0 * q)
            two_sqrt_a_alpha = 2.0 * math.sqrt(A) * alpha
            b0 = A * ((A + 1.0) + (A - 1.0) * cos_w0 + two_sqrt_a_alpha)
            b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cos_w0)
            b2 = A * ((A + 1.0) + (A - 1.0) * cos_w0 - two_sqrt_a_alpha)
            a0 = (A + 1.0) - (A - 1.0) * cos_w0 + two_sqrt_a_alpha
            a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cos_w0)
            a2 = (A + 1.0) - (A - 1.0) * cos_w0 - two_sqrt_a_alpha
        elif ftype == "LP":
            alpha = sin_w0 / (2.0 * q)
            b0 = (1.0 - cos_w0) / 2.0
            b1 = 1.0 - cos_w0
            b2 = (1.0 - cos_w0) / 2.0
            a0 = 1.0 + alpha
            a1 = -2.0 * cos_w0
            a2 = 1.0 - alpha
        elif ftype == "HP":
            alpha = sin_w0 / (2.0 * q)
            b0 = (1.0 + cos_w0) / 2.0
            b1 = -(1.0 + cos_w0)
            b2 = (1.0 + cos_w0) / 2.0
            a0 = 1.0 + alpha
            a1 = -2.0 * cos_w0
            a2 = 1.0 - alpha
        else:
            raise ValueError(f"Unsupported biquad filter type: {self.ftype}")

        b = np.array([b0 / a0, b1 / a0, b2 / a0], dtype=np.float64)
        a = np.array([1.0, a1 / a0, a2 / a0], dtype=np.float64)
        return b, a

    def to_sos_row(self, fs: int = DEFAULT_SR) -> np.ndarray:
        b, a = self.coefficients(fs)
        return np.concatenate([b, a])


def filters_to_sos(filters: Sequence[BiquadFilter], fs: int = DEFAULT_SR) -> np.ndarray:
    """Convert a sequence of BiquadFilters to a scipy SOS matrix."""
    if not filters:
        return np.array([[1.0, 0.0, 0.0, 1.0, 0.0, 0.0]], dtype=np.float64)
    return np.vstack([f.to_sos_row(fs) for f in filters])


def compute_peq_response_db(
    filters: Sequence[BiquadFilter],
    fs: int = DEFAULT_SR,
    freqs: Optional[np.ndarray] = None,
) -> Tuple[np.ndarray, np.ndarray]:
    """Evaluate combined magnitude response in dB across log-spaced frequencies."""
    if freqs is None:
        freqs = np.geomspace(20.0, min(20000.0, fs * 0.48), 2048)
    if not filters:
        return freqs, np.zeros_like(freqs)
    sos = filters_to_sos(filters, fs)
    _, h = signal.sosfreqz(sos, worN=freqs, fs=fs)
    mag_db = 20.0 * np.log10(np.maximum(np.abs(h), 1e-12))
    return freqs, mag_db


def compute_preamp_db(
    filters: Sequence[BiquadFilter],
    fs: int = DEFAULT_SR,
    headroom_db: float = 0.5,
) -> float:
    """Compute anti-clipping negative preamp gain based on worst-case boost."""
    _, mag_db = compute_peq_response_db(filters, fs=fs)
    peak_boost = float(np.max(mag_db))
    if peak_boost <= 0.0:
        return round(-headroom_db, 2)
    return round(-(peak_boost + headroom_db), 2)


def apply_peq(
    audio: np.ndarray,
    filters: Sequence[BiquadFilter],
    fs: int = DEFAULT_SR,
    preamp_db: Optional[float] = None,
) -> np.ndarray:
    """Apply cascaded biquad PEQ to mono (N,) or stereo (N, C) audio."""
    if preamp_db is None:
        preamp_db = compute_preamp_db(filters, fs=fs)
    gain = 10.0 ** (preamp_db / 20.0)
    out = np.asarray(audio, dtype=np.float64) * gain
    if not filters:
        return out
    sos = filters_to_sos(filters, fs)
    return signal.sosfilt(sos, out, axis=0)


def peq_to_impulse_response(
    filters: Sequence[BiquadFilter],
    fs: int = DEFAULT_SR,
    length: int = 4096,
    preamp_db: Optional[float] = None,
) -> np.ndarray:
    """Generate minimum-phase impulse response of a PEQ filter bank."""
    imp = np.zeros(length, dtype=np.float64)
    imp[0] = 1.0
    return apply_peq(imp, filters, fs=fs, preamp_db=preamp_db)


def curve_to_min_phase_ir(
    freqs_hz: np.ndarray,
    mag_db: np.ndarray,
    fs: int = DEFAULT_SR,
    n_taps: int = 4096,
) -> np.ndarray:
    """Synthesize a minimum-phase FIR impulse response from an arbitrary (freq, dB) curve."""
    n_fft = 1 << int(math.ceil(math.log2(max(n_taps * 2, 2048))))
    fft_freqs = np.fft.rfftfreq(n_fft, d=1.0 / fs)
    # Log-frequency interpolation for smooth acoustic curves
    safe_freqs = np.maximum(fft_freqs, 1.0)
    log_fft = np.log10(safe_freqs)
    log_src = np.log10(np.maximum(freqs_hz, 1.0))
    interp_db = np.interp(log_fft, log_src, mag_db)
    interp_db[0] = mag_db[0]  # DC

    mag_lin = 10.0 ** (interp_db / 20.0)
    # Real cepstrum minimum-phase reconstruction
    log_mag = np.log(np.maximum(mag_lin, 1e-9))
    full_log_mag = np.concatenate([log_mag, log_mag[-2:0:-1]])
    cepstrum = np.fft.ifft(full_log_mag).real

    win = np.zeros(n_fft, dtype=np.float64)
    win[0] = 1.0
    win[1 : n_fft // 2] = 2.0
    win[n_fft // 2] = 1.0
    min_phase_spec = np.exp(np.fft.fft(cepstrum * win))
    ir = np.fft.ifft(min_phase_spec).real[:n_taps]

    # Smooth cosine fade-out on last 5% to prevent truncation ringing
    fade_len = max(32, n_taps // 20)
    fade = 0.5 * (1.0 + np.cos(np.linspace(0.0, math.pi, fade_len)))
    ir[-fade_len:] *= fade
    return ir


def apply_tube_harmonics(
    audio: np.ndarray,
    second_harmonic_db: float = -65.0,
    fs: int = DEFAULT_SR,
) -> np.ndarray:
    """Apply ultra-subtle vacuum-tube even-order (2nd harmonic) warmth with DC blocking.

    For y = x + k * x^2, a unit-amplitude sine produces a 2nd harmonic at k/2 (-6 dB below k).
    Therefore k = 2 * 10^(second_harmonic_db / 20).
    """
    if second_harmonic_db <= -110.0:
        return audio
    k = 2.0 * (10.0 ** (second_harmonic_db / 20.0))
    x = np.asarray(audio, dtype=np.float64)
    # Asymmetric soft 2nd-order + tiny 3rd-order triode sheen
    y = x + k * (x * x) - (0.15 * k) * (x * x * x)
    # High-pass DC blocker at 10 Hz to remove x^2 DC offset
    sos_dc = signal.butter(2, 10.0, btype="highpass", fs=fs, output="sos")
    return signal.sosfilt(sos_dc, y, axis=0)


def convolve_true_stereo(
    stereo_audio: np.ndarray,
    ir_4ch: np.ndarray,
) -> np.ndarray:
    """Convolve stereo (N, 2) audio with a 4-channel True-Stereo IR (M, 4): [LL, LR, RL, RR].

    Output:
      L_out = L_in * LL + R_in * RL
      R_out = L_in * LR + R_in * RR
    """
    x = np.asarray(stereo_audio, dtype=np.float64)
    if x.ndim == 1:
        x = np.column_stack([x, x])
    ir = np.asarray(ir_4ch, dtype=np.float64)
    if ir.ndim != 2 or ir.shape[1] != 4:
        raise ValueError(f"Expected 4-channel True-Stereo IR (M, 4), got {ir.shape}")

    l_in, r_in = x[:, 0], x[:, 1]
    ll, lr, rl, rr = ir[:, 0], ir[:, 1], ir[:, 2], ir[:, 3]

    l_out = signal.fftconvolve(l_in, ll, mode="full") + signal.fftconvolve(r_in, rl, mode="full")
    r_out = signal.fftconvolve(l_in, lr, mode="full") + signal.fftconvolve(r_in, rr, mode="full")
    return np.column_stack([l_out, r_out])


def normalize_peak(
    audio: np.ndarray,
    target_peak_dbfs: float = -1.0,
    only_attenuate: bool = True,
) -> np.ndarray:
    """Ensure zero clipping by scaling if peak exceeds target_peak_dbfs."""
    x = np.asarray(audio, dtype=np.float64)
    peak = float(np.max(np.abs(x)))
    if peak <= 1e-12:
        return x
    target_lin = 10.0 ** (target_peak_dbfs / 20.0)
    if only_attenuate and peak <= target_lin:
        return x
    return x * (target_lin / peak)


def load_stereo_audio(path: str, target_sr: int = DEFAULT_SR) -> Tuple[np.ndarray, int]:
    """Load WAV/FLAC/OGG audio as float64 stereo (N, 2) resampled to target_sr."""
    data, sr = sf.read(path, dtype="float64", always_2d=True)
    if data.shape[1] == 1:
        data = np.column_stack([data[:, 0], data[:, 0]])
    elif data.shape[1] > 2:
        data = data[:, :2]
    if sr != target_sr:
        gcd = math.gcd(int(sr), int(target_sr))
        up = target_sr // gcd
        down = sr // gcd
        data = signal.resample_poly(data, up, down, axis=0)
        sr = target_sr
    return data, sr


def save_wav_24bit(path: str, audio: np.ndarray, sr: int = DEFAULT_SR) -> float:
    """Save audio as 24-bit PCM WAV and return peak level in dBFS."""
    arr = np.asarray(audio, dtype=np.float64)
    peak = float(np.max(np.abs(arr)))
    if peak >= 0.999:
        arr = normalize_peak(arr, target_peak_dbfs=-0.5, only_attenuate=True)
        peak = float(np.max(np.abs(arr)))
    sf.write(path, arr, sr, subtype="PCM_24")
    return 20.0 * math.log10(max(peak, 1e-12))


def save_wav_32bit_float(path: str, audio: np.ndarray, sr: int = DEFAULT_SR) -> float:
    """Save convolution IR/BRIR as 32-bit IEEE float WAV for maximum dynamic range."""
    arr = np.asarray(audio, dtype=np.float32)
    peak = float(np.max(np.abs(arr)))
    sf.write(path, arr, sr, subtype="FLOAT")
    return 20.0 * math.log10(max(peak, 1e-12))


def format_peq_txt(
    title: str,
    filters: Sequence[BiquadFilter],
    preamp_db: float,
    notes: Optional[Iterable[str]] = None,
) -> str:
    """Format EqualizerAPO / iOS 27 system EQ (EffectDeck/AurisPEQ/SoundStage) PEQ file."""
    lines: List[str] = [
        f"# {title}",
        "# Format: EqualizerAPO / iOS 27 System PEQ (48 kHz)",
    ]
    if notes:
        for n in notes:
            lines.append(f"# {n}")
    lines.append(f"Preamp: {preamp_db:.2f} dB")
    for idx, f in enumerate(filters, start=1):
        ftype = f.ftype.upper()
        if ftype == "PK":
            code = "PK"
        elif ftype == "LS":
            code = "LSC"
        elif ftype == "HS":
            code = "HSC"
        else:
            code = ftype
        lines.append(
            f"Filter {idx}: ON {code} Fc {f.freq:.1f} Hz Gain {f.gain_db:+.2f} dB Q {f.q:.3f}"
        )
    return "\n".join(lines) + "\n"
