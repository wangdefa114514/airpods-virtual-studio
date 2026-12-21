"""Legendary Headphone Museum & AirPods Pro 3 Calibration Engine.

Models AirPods Pro 3 (ANC On, B&K 5128 primed Diffuse Field baseline) inverse compensation
plus 3D acoustic profiles for iconic headphones:
  1. neutral_reference     - Pure Diffuse-Field reference calibration
  2. hd800s                - Sennheiser HD 800 S (angled open-back stage + 2k dip + 5.6k peak)
  3. he90                  - Sennheiser Orpheus HE 90 (electrostatic + HEV 90 tube -62 dB)
  4. he1                   - Sennheiser Orpheus HE 1 (reference sub-bass + silky highs + -68 dB)
  5. sony_r10_bass_light   - Sony MDR-R10 Bass-Light (+ 1.3-3.9 ms Zelkova wooden cup IR)
  6. sony_r10_bass_heavy   - Sony MDR-R10 Bass-Heavy (+ 1.3-3.9 ms Zelkova wooden cup IR)
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple
import math
import numpy as np
from scipy import signal

from dsp_core import (
    BiquadFilter,
    DEFAULT_SR,
    apply_peq,
    apply_tube_harmonics,
    compute_preamp_db,
    convolve_true_stereo,
    format_peq_txt,
    normalize_peak,
    peq_to_impulse_response,
    save_wav_24bit,
    save_wav_32bit_float,
)


# AirPods Pro 3 (ANC On, B&K 5128 primed measurement baseline) inverse EQ to Diffuse Field flat.
# Addresses APP3's V-shaped sub-bass elevation, warm mid-bass hump, slight 3 kHz ear-gain dip,
# and 6.5 kHz / 11 kHz treble peaks so downstream headphone/studio coloration sits on a neutral canvas.
AIRPODS_PRO_3_TO_DF_FILTERS: List[BiquadFilter] = [
    BiquadFilter("LS", 85.0, -3.4, 0.71),     # Tame APP3 elevated sub/mid-bass shelf
    BiquadFilter("PK", 165.0, -1.6, 1.15),    # Clean up upper-bass warmth
    BiquadFilter("PK", 420.0, +0.9, 1.30),    # Restore lower-midrange body
    BiquadFilter("PK", 1150.0, -0.8, 1.40),   # Flatten slight upper-mid forwardness
    BiquadFilter("PK", 2850.0, +2.1, 1.65),   # Restore B&K 5128 pinna gain clarity
    BiquadFilter("PK", 5800.0, -2.4, 2.80),   # Tame APP3 treble sibilance ridge
    BiquadFilter("PK", 8400.0, +1.5, 2.40),   # Fill upper-presence dip
    BiquadFilter("HS", 11500.0, -1.8, 0.85),  # Smooth top-octave air sheen
]


@dataclass(frozen=True)
class HeadphoneProfile:
    key: str
    name: str
    description: str
    target_filters: Tuple[BiquadFilter, ...]
    # Open-back / angled-driver binaural crossfeed parameters
    crossfeed_level: float = 0.0        # linear ratio (0 = none, 0.14 = wide open-back)
    crossfeed_delay_ms: float = 0.28    # ITD in ms
    crossfeed_lp_hz: float = 1800.0     # Head-shadowing low-pass cutoff
    # Wooden / closed cup micro-reflection IR (e.g., Sony MDR-R10 Zelkova wood)
    cup_reflections_ms: Tuple[Tuple[float, float, float], ...] = ()  # (delay_ms, gain, lp_hz)
    # Vacuum-tube even-order harmonic sheen (dB, <= -110 disables)
    tube_harmonic_db: float = -120.0
    notes: Tuple[str, ...] = ()


HEADPHONE_MUSEUM: Dict[str, HeadphoneProfile] = {
    "neutral_reference": HeadphoneProfile(
        key="neutral_reference",
        name="Neutral Studio Reference (Diffuse Field + Tilt)",
        description="Clean B&K 5128 Diffuse-Field reference calibration for AirPods Pro 3.",
        target_filters=(
            BiquadFilter("LS", 105.0, +1.8, 0.71),   # Natural -1 dB/oct room-tilt bass foundation
            BiquadFilter("HS", 8000.0, -0.6, 0.71),
        ),
        crossfeed_level=0.0,
        tube_harmonic_db=-120.0,
        notes=("Pure neutral reference curve with subtle DF room tilt.",),
    ),
    "hd800s": HeadphoneProfile(
        key="hd800s",
        name="Sennheiser HD 800 S",
        description="Iconic open-back soundstage monster: 2 kHz stage dip, 5.6 kHz sparkle, angled-driver crossfeed.",
        target_filters=(
            BiquadFilter("LS", 65.0, -1.8, 0.75),    # Tight open-back sub-bass roll-off
            BiquadFilter("PK", 120.0, +1.2, 1.00),   # Lean, articulate mid-bass
            BiquadFilter("PK", 1950.0, -2.6, 1.50),  # Signature 1.5-2.5 kHz soundstage depth dip
            BiquadFilter("PK", 3400.0, +1.1, 1.80),  # Crisp vocal articulation
            BiquadFilter("PK", 5600.0, +3.1, 3.20),  # Classic HD 800 S 5.6 kHz resolution peak
            BiquadFilter("HS", 10500.0, +1.6, 0.80), # Airy open-back extension
        ),
        crossfeed_level=0.0,
        crossfeed_delay_ms=0.26,
        crossfeed_lp_hz=2100.0,
        tube_harmonic_db=-120.0,
        notes=(
            "Olive & Welti (AES) pure FR transfer: zero mono-izing crossfeed preserves full open-back width.",
            "Signature 2 kHz recess + 5.6 kHz detail peak.",
        ),
    ),
    "he90": HeadphoneProfile(
        key="he90",
        name="Sennheiser Orpheus HE 90 (Gen 1 + HEV 90)",
        description="Legendary electrostatic fluidity with effortless mids and -62 dB HEV 90 tube sheen.",
        target_filters=(
            BiquadFilter("LS", 75.0, +0.8, 0.72),    # Musical electrostatic bass weight
            BiquadFilter("PK", 240.0, +1.1, 1.05),   # Warm lower-mid bloom
            BiquadFilter("PK", 1600.0, -1.0, 1.40),  # Relaxed, spacious center image
            BiquadFilter("PK", 3100.0, +0.7, 1.70),  # Silky vocal presence
            BiquadFilter("PK", 6200.0, -0.9, 2.20),  # Non-fatiguing upper presence
            BiquadFilter("HS", 11000.0, +2.2, 0.75), # Effortless electrostatic top-end air
        ),
        crossfeed_level=0.0,
        crossfeed_delay_ms=0.22,
        crossfeed_lp_hz=2400.0,
        tube_harmonic_db=-62.0,
        notes=(
            "Models HEV 90 tube amplifier with -62 dB 2nd-order harmonic sheen (in audio render).",
            "Silky electrostatic upper-octave extension.",
        ),
    ),
    "he1": HeadphoneProfile(
        key="he1",
        name="Sennheiser Orpheus HE 1 (Gen 2)",
        description="Reference-grade electrostatic flagship: subterranean bass, noble upper-mid poise, -68 dB tube glow.",
        target_filters=(
            BiquadFilter("LS", 90.0, +2.4, 0.71),    # Authoritative, ruler-flat sub-bass
            BiquadFilter("PK", 210.0, +0.5, 1.10),   # Natural chest warmth
            BiquadFilter("PK", 2200.0, -0.9, 1.50),  # Refined, unforced upper-midrange poise
            BiquadFilter("PK", 4200.0, +0.6, 2.00),  # Micro-detail clarity without edge
            BiquadFilter("HS", 10000.0, +1.8, 0.78), # Ultra-smooth electrostatic air
        ),
        crossfeed_level=0.0,
        crossfeed_delay_ms=0.21,
        crossfeed_lp_hz=2500.0,
        tube_harmonic_db=-68.0,
        notes=(
            "Closest-to-reference flagship tuning with ultra-subtle -68 dB tube warmth.",
            "Linear sub-bass extension down to 20 Hz.",
        ),
    ),
    "sony_r10_bass_light": HeadphoneProfile(
        key="sony_r10_bass_light",
        name="Sony MDR-R10 (Bass-Light Edition)",
        description="King of Dynamics (early serial): ethereal Zelkova wooden-cup midrange & 1.3-3.9 ms hall resonance.",
        target_filters=(
            BiquadFilter("LS", 80.0, -3.2, 0.75),    # Early-serial lean sub-bass
            BiquadFilter("PK", 180.0, +0.8, 1.10),   # Agile mid-bass
            BiquadFilter("PK", 850.0, +2.3, 1.25),   # Iconic wooden-cup midrange lushness
            BiquadFilter("PK", 2100.0, +1.6, 1.55),  # Intimate, lifelike vocal projection
            BiquadFilter("PK", 4800.0, -1.8, 2.10),  # Smooth, organic treble transition
            BiquadFilter("HS", 9500.0, +1.4, 0.85),  # Delicate bio-cellulose sparkle
        ),
        crossfeed_level=0.0,
        crossfeed_delay_ms=0.19,
        crossfeed_lp_hz=1700.0,
        cup_reflections_ms=(
            (1.35, 0.11, 2600.0),
            (2.45, -0.075, 2100.0),
            (3.85, 0.052, 1650.0),
        ),
        tube_harmonic_db=-74.0,
        notes=(
            "Includes 1.35 / 2.45 / 3.85 ms Zelkova wooden-cup micro-resonance IR.",
            "Bass-Light early serial tuning famed for acoustic vocals & strings.",
        ),
    ),
    "sony_r10_bass_heavy": HeadphoneProfile(
        key="sony_r10_bass_heavy",
        name="Sony MDR-R10 (Bass-Heavy Edition)",
        description="King of Dynamics (later serial): fuller warm bass + iconic Zelkova wood hall timber.",
        target_filters=(
            BiquadFilter("LS", 95.0, +2.6, 0.72),    # Lush, warm Bass-Heavy foundation
            BiquadFilter("PK", 190.0, +1.5, 1.05),   # Rich mid-bass body
            BiquadFilter("PK", 880.0, +2.1, 1.25),   # Iconic wooden-cup midrange richness
            BiquadFilter("PK", 2150.0, +1.4, 1.55),  # Liquid vocal presence
            BiquadFilter("PK", 5000.0, -1.6, 2.00),  # Velvety upper presence
            BiquadFilter("HS", 9800.0, +1.5, 0.85),  # Bio-cellulose shimmer
        ),
        crossfeed_level=0.0,
        crossfeed_delay_ms=0.19,
        crossfeed_lp_hz=1700.0,
        cup_reflections_ms=(
            (1.35, 0.115, 2500.0),
            (2.50, -0.078, 2000.0),
            (3.90, 0.055, 1600.0),
        ),
        tube_harmonic_db=-72.0,
        notes=(
            "Includes 1.35 / 2.50 / 3.90 ms Zelkova wooden-cup micro-resonance IR.",
            "Bass-Heavy later serial tuning with lush low-end weight and hall timber.",
        ),
    ),
}


def build_ear_calibration_filters(
    ear_cal_6k: float = 0.0,
    ear_cal_8k: float = 0.0,
    ear_cal_10k: float = 0.0,
) -> List[BiquadFilter]:
    """Optional personal ear-canal HpTF resonance correction at 6k / 8k / 10k Hz."""
    filters: List[BiquadFilter] = []
    for freq, gain in ((6000.0, ear_cal_6k), (8000.0, ear_cal_8k), (10000.0, ear_cal_10k)):
        if abs(gain) >= 0.05:
            filters.append(BiquadFilter("PK", freq, float(gain), 3.0))
    return filters


def get_combined_peq(
    preset_key: str,
    ear_cal_6k: float = 0.0,
    ear_cal_8k: float = 0.0,
    ear_cal_10k: float = 0.0,
) -> Tuple[List[BiquadFilter], float, HeadphoneProfile]:
    """Return (filters, preamp_db, profile) for AirPods Pro 3 -> target headphone."""
    if preset_key not in HEADPHONE_MUSEUM:
        raise KeyError(f"Unknown headphone preset '{preset_key}'. Choices: {list(HEADPHONE_MUSEUM)}")
    profile = HEADPHONE_MUSEUM[preset_key]
    filters = (
        list(AIRPODS_PRO_3_TO_DF_FILTERS)
        + list(profile.target_filters)
        + build_ear_calibration_filters(ear_cal_6k, ear_cal_8k, ear_cal_10k)
    )
    preamp_db = compute_preamp_db(filters, fs=DEFAULT_SR, headroom_db=0.5)
    return filters, preamp_db, profile


def _fractional_delay_impulse(length: int, delay_samples: float) -> np.ndarray:
    """Create a band-limited windowed-sinc fractional delay impulse."""
    n = np.arange(length, dtype=np.float64)
    center = int(round(delay_samples))
    half_win = 16
    lo = max(0, center - half_win)
    hi = min(length, center + half_win + 1)
    idx = n[lo:hi]
    x = idx - delay_samples
    h = np.sinc(x)
    win = np.hanning(len(idx)) if len(idx) > 2 else np.ones_like(idx)
    out = np.zeros(length, dtype=np.float64)
    out[lo:hi] = h * win
    s = float(np.sum(out))
    if abs(s) > 1e-9:
        out /= s
    return out


def generate_headphone_true_stereo_ir(
    preset_key: str,
    fs: int = DEFAULT_SR,
    ir_length: int = 4096,
    ear_cal_6k: float = 0.0,
    ear_cal_8k: float = 0.0,
    ear_cal_10k: float = 0.0,
) -> np.ndarray:
    """Generate 4-channel True-Stereo IR [LL, LR, RL, RR] including EQ, crossfeed, and cup IR."""
    filters, preamp_db, profile = get_combined_peq(
        preset_key, ear_cal_6k=ear_cal_6k, ear_cal_8k=ear_cal_8k, ear_cal_10k=ear_cal_10k
    )
    # Base minimum-phase EQ IR
    eq_ir = peq_to_impulse_response(filters, fs=fs, length=ir_length, preamp_db=preamp_db)

    # Direct (same-ear) path starts with unit impulse + optional wooden cup micro-reflections
    direct = np.zeros(ir_length, dtype=np.float64)
    direct[0] = 1.0
    for delay_ms, gain, lp_hz in profile.cup_reflections_ms:
        d_samp = delay_ms * fs / 1000.0
        tap = _fractional_delay_impulse(ir_length, d_samp) * gain
        sos_lp = signal.butter(2, min(lp_hz, fs * 0.45), btype="lowpass", fs=fs, output="sos")
        tap = signal.sosfilt(sos_lp, tap)
        direct += tap

    # Normalize cup-reflection energy slightly to preserve level
    if profile.cup_reflections_ms:
        direct /= math.sqrt(1.0 + sum(g * g for _, g, _ in profile.cup_reflections_ms))

    # Contralateral crossfeed path (angled open-back drivers / natural ILD+ITD)
    cross = np.zeros(ir_length, dtype=np.float64)
    if profile.crossfeed_level > 0.0:
        d_samp = profile.crossfeed_delay_ms * fs / 1000.0
        tap = _fractional_delay_impulse(ir_length, d_samp) * profile.crossfeed_level
        sos_lp = signal.butter(
            1, min(profile.crossfeed_lp_hz, fs * 0.45), btype="lowpass", fs=fs, output="sos"
        )
        cross = signal.sosfilt(sos_lp, tap)
        # Compensate low-frequency mono sum boost
        norm = 1.0 / (1.0 + 0.5 * profile.crossfeed_level)
        direct *= norm
        cross *= norm

    # Convolve spatial/cup paths with AirPods Pro 3 -> target headphone EQ IR
    ll = signal.fftconvolve(direct, eq_ir, mode="full")[:ir_length]
    lr = signal.fftconvolve(cross, eq_ir, mode="full")[:ir_length]
    rl = lr.copy()
    rr = ll.copy()

    ir_4ch = np.column_stack([ll, lr, rl, rr])
    return ir_4ch


def render_headphone_audio(
    stereo_audio: np.ndarray,
    preset_key: str,
    fs: int = DEFAULT_SR,
    ear_cal_6k: float = 0.0,
    ear_cal_8k: float = 0.0,
    ear_cal_10k: float = 0.0,
) -> np.ndarray:
    """Render stereo audio through a Headphone Museum 3D acoustic profile."""
    profile = HEADPHONE_MUSEUM[preset_key]
    ir_4ch = generate_headphone_true_stereo_ir(
        preset_key,
        fs=fs,
        ear_cal_6k=ear_cal_6k,
        ear_cal_8k=ear_cal_8k,
        ear_cal_10k=ear_cal_10k,
    )
    out = convolve_true_stereo(stereo_audio, ir_4ch)[: len(stereo_audio)]
    if profile.tube_harmonic_db > -110.0:
        out = apply_tube_harmonics(out, second_harmonic_db=profile.tube_harmonic_db, fs=fs)
    return normalize_peak(out, target_peak_dbfs=-1.0, only_attenuate=True)


def export_headphone_preset(
    preset_key: str,
    peq_path: str,
    ir_path: str,
    ear_cal_6k: float = 0.0,
    ear_cal_8k: float = 0.0,
    ear_cal_10k: float = 0.0,
) -> Tuple[float, float]:
    """Export PEQ .txt and 4-channel True-Stereo 48kHz .wav IR for a preset."""
    filters, preamp_db, profile = get_combined_peq(
        preset_key, ear_cal_6k=ear_cal_6k, ear_cal_8k=ear_cal_8k, ear_cal_10k=ear_cal_10k
    )
    txt = format_peq_txt(
        title=f"AirPods Pro 3 (ANC On) -> {profile.name}",
        filters=filters,
        preamp_db=preamp_db,
        notes=(
            "Target device: AirPods Pro 3 (ANC On, iOS 27 Default/Recommended EQ, Spatial Audio OFF)",
            *profile.notes,
        ),
    )
    with open(peq_path, "w", encoding="utf-8") as f:
        f.write(txt)

    ir_4ch = generate_headphone_true_stereo_ir(
        preset_key,
        fs=DEFAULT_SR,
        ear_cal_6k=ear_cal_6k,
        ear_cal_8k=ear_cal_8k,
        ear_cal_10k=ear_cal_10k,
    )
    peak_dbfs = save_wav_32bit_float(ir_path, ir_4ch, sr=DEFAULT_SR)
    return preamp_db, peak_dbfs
