"""Parameterized Virtual Studio BRIR (Binaural Room Impulse Response) Engine.

Models:
- Arbitrary room dimensions (length x width x height in meters)
- Equilateral stereo monitor placement + listener head yaw (head_yaw_deg)
- 3rd-order 3D Image Source Method (ISM) early reflections with 6-wall frequency-dependent absorption
- Spinorama (CEA-2034) inspired On-Axis (direct) & Off-Axis (reflected) studio monitor curves
- Analytical Binaural HRTF (Woodworth-Schlosberg ITD, head-shadowing ILD, pinna elevation/F-B cues)
- Multi-band Eyring RT60(f) late diffuse reverberation tail
- Automatic AirPods Pro 3 Diffuse Field inverse compensation baked into the 4-ch True-Stereo BRIR
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Dict, List, Optional, Tuple
import math
import numpy as np
from scipy import signal

from dsp_core import (
    BiquadFilter,
    DEFAULT_SR,
    apply_peq,
    convolve_true_stereo,
    curve_to_min_phase_ir,
    normalize_peak,
    peq_to_impulse_response,
    save_wav_24bit,
    save_wav_32bit_float,
)
from headphone_museum import AIRPODS_PRO_3_TO_DF_FILTERS, build_ear_calibration_filters

SPEED_OF_SOUND = 343.0  # m/s
HEAD_RADIUS_M = 0.0875  # average human head radius (m)
OCTAVE_BANDS_HZ = np.array([125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0], dtype=np.float64)


@dataclass(frozen=True)
class MonitorProfile:
    key: str
    name: str
    description: str
    # Spinorama CEA-2034 On-Axis (direct sound) & Off-Axis / Early Reflections (wall bounces)
    on_axis_filters: Tuple[BiquadFilter, ...]
    off_axis_filters: Tuple[BiquadFilter, ...]


@dataclass(frozen=True)
class RoomTreatment:
    key: str
    name: str
    description: str
    # Absorption coefficients alpha(f) across [125, 250, 500, 1000, 2000, 4000, 8000] Hz
    # Order: front, back, left, right, floor, ceiling
    front: Tuple[float, ...]
    back: Tuple[float, ...]
    left: Tuple[float, ...]
    right: Tuple[float, ...]
    floor: Tuple[float, ...]
    ceiling: Tuple[float, ...]
    diffusion: float = 0.35  # 0..1 scattering factor for late/mid reflections


MONITOR_LIBRARY: Dict[str, MonitorProfile] = {
    "genelec_8351b": MonitorProfile(
        key="genelec_8351b",
        name="Genelec 8351B (Coaxial 3-Way SAM)",
        description="Point-source coaxial flagship: ruler-flat 38 Hz-20 kHz, ultra-even off-axis dispersion.",
        on_axis_filters=(
            BiquadFilter("HP", 34.0, 0.0, 0.71),
            BiquadFilter("PK", 55.0, +0.4, 1.40),
            BiquadFilter("PK", 3200.0, -0.3, 2.00),
            BiquadFilter("HS", 12000.0, +0.3, 0.80),
        ),
        off_axis_filters=(
            BiquadFilter("HP", 38.0, 0.0, 0.71),
            BiquadFilter("HS", 6500.0, -2.6, 0.70),  # Smooth coaxial waveguide roll-off
        ),
    ),
    "neumann_kh120ii": MonitorProfile(
        key="neumann_kh120ii",
        name="Neumann KH 120 II (DSP Nearfield)",
        description="Surgical 2-way nearfield monitor: linear 44 Hz-21 kHz with controlled MMD waveguide.",
        on_axis_filters=(
            BiquadFilter("HP", 42.0, 0.0, 0.78),
            BiquadFilter("PK", 75.0, +0.5, 1.30),
            BiquadFilter("PK", 1800.0, +0.3, 1.80),
            BiquadFilter("HS", 14000.0, +0.2, 0.75),
        ),
        off_axis_filters=(
            BiquadFilter("HP", 46.0, 0.0, 0.75),
            BiquadFilter("PK", 2400.0, -1.1, 1.50),  # 2-way crossover directivity pinch
            BiquadFilter("HS", 5500.0, -3.4, 0.72),
        ),
    ),
    "yamaha_ns10m": MonitorProfile(
        key="yamaha_ns10m",
        name="Yamaha NS-10M (Classic Sealed Mix Cube)",
        description="Iconic white-cone sealed nearfield: tight 60 Hz roll-off and revealing 1.5-2 kHz midrange.",
        on_axis_filters=(
            BiquadFilter("HP", 62.0, 0.0, 0.58),     # Sealed-box fast transient roll-off
            BiquadFilter("LS", 120.0, -2.8, 0.75),
            BiquadFilter("PK", 1550.0, +4.2, 1.15),  # Famous NS-10M midrange microscope
            BiquadFilter("PK", 3600.0, +1.5, 1.80),
            BiquadFilter("HS", 10500.0, -2.5, 0.80),
        ),
        off_axis_filters=(
            BiquadFilter("HP", 68.0, 0.0, 0.60),
            BiquadFilter("PK", 1800.0, +2.0, 1.20),
            BiquadFilter("HS", 4200.0, -5.2, 0.75),
        ),
    ),
    "atc_scm25a": MonitorProfile(
        key="atc_scm25a",
        name="ATC SCM25A Pro (3-Way Soft-Dome Mid)",
        description="Legendary British studio monitor: authoritative low-mids and effortless 380 Hz-3.5 kHz dome clarity.",
        on_axis_filters=(
            BiquadFilter("HP", 44.0, 0.0, 0.71),
            BiquadFilter("PK", 95.0, +1.1, 1.10),    # Punchy upper-bass authority
            BiquadFilter("PK", 900.0, +0.8, 1.20),   # Signature ATC soft-dome midrange density
            BiquadFilter("PK", 2800.0, +0.4, 1.60),
            BiquadFilter("HS", 11000.0, -0.7, 0.80), # Smooth non-fatiguing top end
        ),
        off_axis_filters=(
            BiquadFilter("HP", 48.0, 0.0, 0.71),
            BiquadFilter("HS", 5800.0, -3.2, 0.72),
        ),
    ),
}


TREATMENT_LIBRARY: Dict[str, RoomTreatment] = {
    "pro_mastering_room": RoomTreatment(
        key="pro_mastering_room",
        name="Pro Mastering Room (Heavy Bass Traps + Broadband + Rear QRD)",
        description="Deep corner bass traps, 15cm mineral-wool side clouds, rear QRD diffuser (RT60 ~0.18-0.27s).",
        front=(0.40, 0.48, 0.54, 0.56, 0.55, 0.52, 0.50),
        back=(0.32, 0.38, 0.42, 0.42, 0.40, 0.38, 0.36),    # Rear QRD diffuser + bass trap backing
        left=(0.36, 0.46, 0.52, 0.54, 0.54, 0.50, 0.48),
        right=(0.36, 0.46, 0.52, 0.54, 0.54, 0.50, 0.48),
        floor=(0.12, 0.18, 0.24, 0.28, 0.30, 0.32, 0.34),   # Hardwood + thick studio rug
        ceiling=(0.38, 0.48, 0.54, 0.56, 0.54, 0.52, 0.50), # Suspended acoustic cloud
        diffusion=0.55,
    ),
    "mixing_control_room": RoomTreatment(
        key="mixing_control_room",
        name="Mixing Control Room (Balanced Studio Treatment)",
        description="First-reflection 10cm rockwool panels, corner traps, controlled live rear wall (RT60 ~0.22-0.34s).",
        front=(0.28, 0.36, 0.42, 0.45, 0.45, 0.43, 0.41),
        back=(0.20, 0.26, 0.32, 0.34, 0.34, 0.32, 0.30),
        left=(0.24, 0.34, 0.42, 0.44, 0.44, 0.42, 0.40),
        right=(0.24, 0.34, 0.42, 0.44, 0.44, 0.42, 0.40),
        floor=(0.10, 0.14, 0.20, 0.24, 0.26, 0.28, 0.30),
        ceiling=(0.26, 0.36, 0.44, 0.46, 0.46, 0.44, 0.42),
        diffusion=0.40,
    ),
    "hifi_living_room": RoomTreatment(
        key="hifi_living_room",
        name="Hi-Fi Audiophile Listening Room",
        description="Tastefully furnished listening room with carpet, bookshelves, curtains (RT60 ~0.40-0.58s).",
        front=(0.14, 0.18, 0.22, 0.25, 0.27, 0.29, 0.31),
        back=(0.16, 0.22, 0.26, 0.29, 0.31, 0.33, 0.35),
        left=(0.14, 0.18, 0.22, 0.25, 0.27, 0.29, 0.31),
        right=(0.14, 0.18, 0.22, 0.25, 0.27, 0.29, 0.31),
        floor=(0.10, 0.16, 0.24, 0.30, 0.34, 0.38, 0.42),
        ceiling=(0.08, 0.10, 0.14, 0.16, 0.18, 0.20, 0.22),
        diffusion=0.30,
    ),
}


@dataclass(frozen=True)
class StudioMetrics:
    length_m: float
    width_m: float
    height_m: float
    area_m2: float
    volume_m3: float
    rt60_125hz: float
    rt60_1khz: float
    rt60_4khz: float
    speaker: str
    treatment: str
    head_yaw_deg: float


def compute_eyring_rt60(
    length: float,
    width: float,
    height: float,
    treatment: RoomTreatment,
) -> np.ndarray:
    """Compute 7-band Eyring RT60 (seconds) for [125, 250, 500, 1k, 2k, 4k, 8k] Hz."""
    V = length * width * height
    areas = np.array([
        width * height,   # front (y=0)
        width * height,   # back (y=L)
        length * height,  # left (x=0)
        length * height,  # right (x=W)
        length * width,   # floor (z=0)
        length * width,   # ceiling (z=H)
    ], dtype=np.float64)
    S_total = float(np.sum(areas))

    alphas = np.array([
        treatment.front,
        treatment.back,
        treatment.left,
        treatment.right,
        treatment.floor,
        treatment.ceiling,
    ], dtype=np.float64)  # (6, 7)

    alpha_bar = (areas[:, None] * alphas).sum(axis=0) / S_total
    alpha_bar = np.clip(alpha_bar, 0.02, 0.95)
    # Air absorption coefficient m(f) in Nepers/m at 20C, 50% RH
    air_m = np.array([0.0001, 0.0003, 0.0006, 0.0012, 0.0025, 0.0070, 0.0220], dtype=np.float64)
    denom = -S_total * np.log(1.0 - alpha_bar) + 4.0 * air_m * V
    rt60 = 0.161 * V / np.maximum(denom, 1e-6)
    return rt60


def _woodworth_itd_sec(azimuth_rad: float) -> float:
    """Woodworth-Schlosberg spherical-head ITD (positive = sound from right -> left ear delayed)."""
    az = math.atan2(math.sin(azimuth_rad), math.cos(azimuth_rad))
    abs_az = abs(az)
    if abs_az <= math.pi / 2.0:
        itd = (HEAD_RADIUS_M / SPEED_OF_SOUND) * (abs_az + math.sin(abs_az))
    else:
        itd = (HEAD_RADIUS_M / SPEED_OF_SOUND) * (math.pi - abs_az + math.sin(abs_az))
    return itd if az >= 0.0 else -itd


def _binaural_hrtf_taps(
    azimuth_rad: float,
    elevation_rad: float,
    fs: int = DEFAULT_SR,
    tap_len: int = 128,
    extra_delay_samp: float = 0.0,
) -> Tuple[np.ndarray, np.ndarray]:
    """Analytical binaural HRTF pair (h_left, h_right) for a source at (az, el).

    Convention: az = 0 straight ahead, +az = right, -az = left; el = 0 horizontal.
    """
    itd_s = _woodworth_itd_sec(azimuth_rad)
    # Center base delay at 32 samples (+ sub-sample fractional offset) so fractional delays fit cleanly
    base_d = 32.0 + float(extra_delay_samp)
    delay_l = base_d + (itd_s * fs if itd_s > 0.0 else 0.0)
    delay_r = base_d + (-itd_s * fs if itd_s < 0.0 else 0.0)

    def _frac_imp(d: float) -> np.ndarray:
        n = np.arange(tap_len, dtype=np.float64)
        h = np.sinc(n - d)
        win = np.hanning(tap_len)
        h *= win
        s = float(np.sum(h))
        return h / s if abs(s) > 1e-9 else h

    hl = _frac_imp(delay_l)
    hr = _frac_imp(delay_r)

    # Head shadowing ILD: contralateral ear loses high frequencies above ~750 Hz
    sin_az = math.sin(azimuth_rad)  # +1 full right, -1 full left
    cos_az = math.cos(azimuth_rad)  # +1 front, -1 back

    # Contralateral shadow dB (up to -11 dB at 90 deg)
    shadow_l_db = -10.5 * max(0.0, sin_az) + 1.8 * max(0.0, -sin_az)
    shadow_r_db = -10.5 * max(0.0, -sin_az) + 1.8 * max(0.0, sin_az)

    # Front-back pinna shading: sources behind listener lose 3-9 kHz brightness
    fb_db = -3.2 * max(0.0, -cos_az)
    # Elevation pinna notch shift (7.5 kHz horizontal -> 10.5 kHz elevated)
    el_norm = float(np.clip(elevation_rad / (math.pi / 2.0), -1.0, 1.0))
    pinna_notch_hz = 7600.0 + 2400.0 * el_norm

    filters_l = [
        BiquadFilter("HS", 1100.0, shadow_l_db, 0.70),
        BiquadFilter("HS", 4500.0, fb_db, 0.75),
        BiquadFilter("PK", pinna_notch_hz, -2.2 + 1.2 * el_norm, 3.2),
    ]
    filters_r = [
        BiquadFilter("HS", 1100.0, shadow_r_db, 0.70),
        BiquadFilter("HS", 4500.0, fb_db, 0.75),
        BiquadFilter("PK", pinna_notch_hz, -2.2 + 1.2 * el_norm, 3.2),
    ]
    hl = apply_peq(hl, filters_l, fs=fs, preamp_db=0.0)
    hr = apply_peq(hr, filters_r, fs=fs, preamp_db=0.0)
    return hl, hr


def _surface_reflection_filter(
    hits: Tuple[int, int, int, int, int, int],
    treatment: RoomTreatment,
    fs: int = DEFAULT_SR,
) -> np.ndarray:
    """Build a short minimum-phase FIR reflecting cumulative wall absorption."""
    # hits = (front, back, left, right, floor, ceiling)
    alphas = (
        treatment.front,
        treatment.back,
        treatment.left,
        treatment.right,
        treatment.floor,
        treatment.ceiling,
    )
    refl_mag = np.ones(len(OCTAVE_BANDS_HZ), dtype=np.float64)
    for count, alpha_vec in zip(hits, alphas):
        if count > 0:
            r_band = np.sqrt(np.clip(1.0 - np.asarray(alpha_vec, dtype=np.float64), 0.04, 0.99))
            refl_mag *= r_band ** count

    freqs = np.concatenate([[20.0], OCTAVE_BANDS_HZ, [20000.0]])
    mags = np.concatenate([[refl_mag[0]], refl_mag, [refl_mag[-1] * 0.85]])
    mag_db = 20.0 * np.log10(np.maximum(mags, 1e-4))
    return curve_to_min_phase_ir(freqs, mag_db, fs=fs, n_taps=128)


def _synthesize_late_diffuse_tail(
    rt60_bands: np.ndarray,
    ir_len: int,
    onset_sec: float,
    fs: int,
    seed: int,
    level_scale: float,
) -> np.ndarray:
    """Synthesize smooth multi-band Eyring late diffuse reverb tail."""
    rng = np.random.default_rng(seed)
    t = np.arange(ir_len, dtype=np.float64) / fs
    noise = rng.standard_normal(ir_len)

    # Smooth fade-in around early-to-late crossover (onset_sec)
    fade_w = 0.025
    env_in = np.clip((t - onset_sec) / fade_w, 0.0, 1.0)
    env_in = 0.5 - 0.5 * np.cos(math.pi * env_in)

    # 3-band crossover (Low < 350 Hz, Mid 350-2500 Hz, High > 2500 Hz)
    rt_low = float(0.5 * (rt60_bands[0] + rt60_bands[1]))
    rt_mid = float(np.mean(rt60_bands[2:5]))
    rt_high = float(0.5 * (rt60_bands[5] + rt60_bands[6]))

    sos_lo = signal.butter(2, 350.0, btype="lowpass", fs=fs, output="sos")
    sos_mi = signal.butter(2, [350.0, 2500.0], btype="bandpass", fs=fs, output="sos")
    sos_hi = signal.butter(2, 2500.0, btype="highpass", fs=fs, output="sos")

    n_lo = signal.sosfilt(sos_lo, noise)
    n_mi = signal.sosfilt(sos_mi, noise)
    n_hi = signal.sosfilt(sos_hi, noise)

    t_rel = np.maximum(t - onset_sec, 0.0)
    d_lo = np.exp(-6.907755 * t_rel / max(rt_low, 0.08))
    d_mi = np.exp(-6.907755 * t_rel / max(rt_mid, 0.06))
    d_hi = np.exp(-6.907755 * t_rel / max(rt_high, 0.05))

    tail = env_in * (0.95 * n_lo * d_lo + 1.0 * n_mi * d_mi + 0.72 * n_hi * d_hi)
    # Normalize by total L2 energy (independent of ir_len / trailing silence)
    energy = float(np.sqrt(np.sum(tail * tail)) + 1e-12)
    return tail * (level_scale / energy)


def generate_studio_brir(
    length: float = 5.4,
    width: float = 4.2,
    height: float = 2.9,
    treatment_key: str = "pro_mastering_room",
    speaker_key: str = "genelec_8351b",
    head_yaw_deg: float = 0.0,
    fs: int = DEFAULT_SR,
    ism_order: int = 3,
    apply_app3_compensation: bool = True,
    ear_cal_6k: float = 0.0,
    ear_cal_8k: float = 0.0,
    ear_cal_10k: float = 0.0,
) -> Tuple[np.ndarray, StudioMetrics]:
    """Generate a 4-channel True-Stereo BRIR [LL, LR, RL, RR] for a custom virtual studio."""
    if treatment_key not in TREATMENT_LIBRARY:
        raise KeyError(f"Unknown treatment '{treatment_key}'. Choices: {list(TREATMENT_LIBRARY)}")
    if speaker_key not in MONITOR_LIBRARY:
        raise KeyError(f"Unknown speaker '{speaker_key}'. Choices: {list(MONITOR_LIBRARY)}")

    treatment = TREATMENT_LIBRARY[treatment_key]
    monitor = MONITOR_LIBRARY[speaker_key]

    rt60_bands = compute_eyring_rt60(length, width, height, treatment)
    max_rt60 = float(np.max(rt60_bands))
    ir_sec = float(np.clip(max_rt60 * 1.45 + 0.12, 0.35, 1.40))
    ir_len = int(round(ir_sec * fs))

    # Standard studio equilateral triangle placement (38% listening rule along room length)
    ear_z = min(1.22, height * 0.45)
    # Listener at y = 0.62 * length (facing front wall y = 0)
    listener_pos = np.array([width * 0.5, length * 0.62, ear_z], dtype=np.float64)
    tri_dist = min(width * 0.48, length * 0.38, 2.25)
    half_base = tri_dist * 0.5
    depth = tri_dist * math.sqrt(3.0) / 2.0
    spk_y = max(0.55, listener_pos[1] - depth)

    spk_positions = {
        "L": np.array([width * 0.5 - half_base, spk_y, ear_z], dtype=np.float64),
        "R": np.array([width * 0.5 + half_base, spk_y, ear_z], dtype=np.float64),
    }

    # Monitor on-axis and off-axis IRs
    on_axis_ir = peq_to_impulse_response(monitor.on_axis_filters, fs=fs, length=512, preamp_db=0.0)
    off_axis_ir = peq_to_impulse_response(monitor.off_axis_filters, fs=fs, length=512, preamp_db=0.0)

    yaw_rad = math.radians(head_yaw_deg)

    def _render_speaker_binaural(spk_pos: np.ndarray, seed_base: int) -> Tuple[np.ndarray, np.ndarray]:
        direct_l = np.zeros(ir_len, dtype=np.float64)
        direct_r = np.zeros(ir_len, dtype=np.float64)
        refl_l = np.zeros(ir_len, dtype=np.float64)
        refl_r = np.zeros(ir_len, dtype=np.float64)

        direct_dist = float(np.linalg.norm(spk_pos - listener_pos))
        # Align direct sound around 2 ms so pre-delay stays minimal
        t_ref = direct_dist / SPEED_OF_SOUND

        for ix in range(-ism_order, ism_order + 1):
            for iy in range(-ism_order, ism_order + 1):
                for iz in range(-ism_order, ism_order + 1):
                    order = abs(ix) + abs(iy) + abs(iz)
                    if order > ism_order:
                        continue

                    # Mirror coordinates for shoebox ISM
                    img_x = (width - spk_pos[0]) if (ix % 2 != 0) else spk_pos[0]
                    img_y = (length - spk_pos[1]) if (iy % 2 != 0) else spk_pos[1]
                    img_z = (height - spk_pos[2]) if (iz % 2 != 0) else spk_pos[2]
                    img_pos = np.array([
                        ix * width + img_x,
                        iy * length + img_y,
                        iz * height + img_z,
                    ], dtype=np.float64)

                    vec = img_pos - listener_pos
                    dist = float(np.linalg.norm(vec))
                    if dist < 0.2:
                        continue

                    # Relative arrival time with full sub-sample precision (direct anchored at ~2 ms)
                    delay_s = (dist / SPEED_OF_SOUND) - t_ref + 0.002
                    exact_delay_samp = delay_s * fs
                    delay_samp = int(math.floor(exact_delay_samp))
                    frac_samp = exact_delay_samp - delay_samp
                    if delay_samp < 0 or delay_samp + 320 >= ir_len:
                        continue

                    # Listener faces -Y (toward front wall y=0), +X is right, +Z is up
                    dx, dy, dz = vec[0], -vec[1], vec[2]
                    horiz = math.hypot(dx, dy)
                    az = math.atan2(dx, dy) - yaw_rad  # 0=front, +right, -left
                    el = math.atan2(dz, max(horiz, 1e-6))

                    # Inverse-distance attenuation normalized to direct sound
                    gain = direct_dist / dist
                    hl, hr = _binaural_hrtf_taps(
                        az, el, fs=fs, tap_len=128, extra_delay_samp=frac_samp
                    )

                    if order == 0:
                        direct_l[delay_samp : delay_samp + len(hl)] += gain * hl
                        direct_r[delay_samp : delay_samp + len(hr)] += gain * hr
                    else:
                        # Count wall hits per surface
                        hits_front = abs(iy) // 2 + (1 if iy < 0 and (abs(iy) % 2 == 1) else 0)
                        hits_back = abs(iy) - hits_front
                        hits_left = abs(ix) // 2 + (1 if ix < 0 and (abs(ix) % 2 == 1) else 0)
                        hits_right = abs(ix) - hits_left
                        hits_floor = abs(iz) // 2 + (1 if iz < 0 and (abs(iz) % 2 == 1) else 0)
                        hits_ceil = abs(iz) - hits_floor

                        wall_ir = _surface_reflection_filter(
                            (hits_front, hits_back, hits_left, hits_right, hits_floor, hits_ceil),
                            treatment,
                            fs=fs,
                        )
                        # Slight diffusion attenuation on higher-order specular rays
                        spec_gain = gain * ((1.0 - 0.18 * treatment.diffusion) ** order)
                        rl_tap = signal.fftconvolve(hl, wall_ir, mode="full")[:192] * spec_gain
                        rr_tap = signal.fftconvolve(hr, wall_ir, mode="full")[:192] * spec_gain
                        refl_l[delay_samp : delay_samp + len(rl_tap)] += rl_tap
                        refl_r[delay_samp : delay_samp + len(rr_tap)] += rr_tap

        # Apply Spinorama On-Axis curve to direct path and Off-Axis curve to reflections
        ear_l = (
            signal.fftconvolve(direct_l, on_axis_ir, mode="full")[:ir_len]
            + signal.fftconvolve(refl_l, off_axis_ir, mode="full")[:ir_len]
        )
        ear_r = (
            signal.fftconvolve(direct_r, on_axis_ir, mode="full")[:ir_len]
            + signal.fftconvolve(refl_r, off_axis_ir, mode="full")[:ir_len]
        )

        # Add low-frequency axial room modes (20-220 Hz) damped by bass absorption
        alpha_lf = float(np.mean([
            treatment.front[0], treatment.back[0],
            treatment.left[0], treatment.right[0],
        ]))
        mode_q = float(np.clip(3.5 / max(alpha_lf, 0.12), 4.0, 14.0))
        mode_gain_db = float(np.clip((0.45 - alpha_lf) * 4.5, 0.3, 2.2))
        modal_filters = []
        for dim in (length, width, height):
            f_mode = SPEED_OF_SOUND / (2.0 * dim)
            if 25.0 <= f_mode <= 220.0:
                modal_filters.append(BiquadFilter("PK", f_mode, mode_gain_db, mode_q))
        if modal_filters:
            ear_l = apply_peq(ear_l, modal_filters, fs=fs, preamp_db=0.0)
            ear_r = apply_peq(ear_r, modal_filters, fs=fs, preamp_db=0.0)

        # Late diffuse reverberation tail (decorrelated L/R)
        # Match total L2 energy against direct sound energy (invariant to ir_len)
        direct_energy = float(
            np.sqrt(0.5 * (np.sum(direct_l[:2048] ** 2) + np.sum(direct_r[:2048] ** 2))) + 1e-12
        )
        # Target realistic studio DRR (+10 dB mastering room -> +4 dB living room)
        tail_energy = direct_energy * float(np.clip(0.28 * math.sqrt(rt60_bands[3] / 0.22), 0.12, 0.65))
        tail_l = _synthesize_late_diffuse_tail(rt60_bands, ir_len, 0.048, fs, seed_base, tail_energy)
        tail_r = _synthesize_late_diffuse_tail(rt60_bands, ir_len, 0.048, fs, seed_base + 101, tail_energy)
        ear_l += tail_l
        ear_r += tail_r

        return ear_l, ear_r

    ll, lr = _render_speaker_binaural(spk_positions["L"], seed_base=42)
    rl, rr = _render_speaker_binaural(spk_positions["R"], seed_base=142)

    ir_4ch = np.column_stack([ll, lr, rl, rr])

    # Apply AirPods Pro 3 Diffuse Field inverse compensation + personal ear calibration
    if apply_app3_compensation:
        comp_filters = list(AIRPODS_PRO_3_TO_DF_FILTERS) + build_ear_calibration_filters(
            ear_cal_6k=ear_cal_6k, ear_cal_8k=ear_cal_8k, ear_cal_10k=ear_cal_10k
        )
        ir_4ch = apply_peq(ir_4ch, comp_filters, fs=fs, preamp_db=0.0)

    # Normalize BRIR energy for unity perceived loudness without clipping
    # Measure steady-state gain on 1 kHz / broadband RMS of L->L + R->L
    energy_l = float(np.sqrt(np.sum(ir_4ch[:, 0] ** 2) + np.sum(ir_4ch[:, 2] ** 2)))
    energy_r = float(np.sqrt(np.sum(ir_4ch[:, 1] ** 2) + np.sum(ir_4ch[:, 3] ** 2)))
    avg_energy = max(0.5 * (energy_l + energy_r), 1e-9)
    # Target ~ -3 dB unity energy for safe headroom on full-scale mastered tracks
    ir_4ch *= (0.707 / avg_energy)

    # Smooth fade-out on last 20 ms
    fade_n = min(int(0.02 * fs), ir_len // 10)
    fade = 0.5 * (1.0 + np.cos(np.linspace(0.0, math.pi, fade_n)))
    ir_4ch[-fade_n:, :] *= fade[:, None]

    metrics = StudioMetrics(
        length_m=length,
        width_m=width,
        height_m=height,
        area_m2=round(length * width, 2),
        volume_m3=round(length * width * height, 2),
        rt60_125hz=round(float(rt60_bands[0]), 2),
        rt60_1khz=round(float(rt60_bands[3]), 2),
        rt60_4khz=round(float(rt60_bands[5]), 2),
        speaker=speaker_key,
        treatment=treatment_key,
        head_yaw_deg=head_yaw_deg,
    )
    return ir_4ch, metrics


def render_studio_audio(
    stereo_audio: np.ndarray,
    length: float = 5.4,
    width: float = 4.2,
    height: float = 2.9,
    treatment_key: str = "pro_mastering_room",
    speaker_key: str = "genelec_8351b",
    head_yaw_deg: float = 0.0,
    fs: int = DEFAULT_SR,
    apply_app3_compensation: bool = True,
    ear_cal_6k: float = 0.0,
    ear_cal_8k: float = 0.0,
    ear_cal_10k: float = 0.0,
) -> Tuple[np.ndarray, StudioMetrics]:
    """Render stereo audio inside the parameterized virtual studio."""
    brir_4ch, metrics = generate_studio_brir(
        length=length,
        width=width,
        height=height,
        treatment_key=treatment_key,
        speaker_key=speaker_key,
        head_yaw_deg=head_yaw_deg,
        fs=fs,
        apply_app3_compensation=apply_app3_compensation,
        ear_cal_6k=ear_cal_6k,
        ear_cal_8k=ear_cal_8k,
        ear_cal_10k=ear_cal_10k,
    )
    out = convolve_true_stereo(stereo_audio, brir_4ch)
    out = normalize_peak(out, target_peak_dbfs=-1.0, only_attenuate=True)
    return out, metrics


def export_studio_brir(
    out_path: str,
    length: float = 5.4,
    width: float = 4.2,
    height: float = 2.9,
    treatment_key: str = "pro_mastering_room",
    speaker_key: str = "genelec_8351b",
    head_yaw_deg: float = 0.0,
    apply_app3_compensation: bool = True,
) -> Tuple[StudioMetrics, float]:
    """Generate and save a 4-channel True-Stereo 48 kHz studio BRIR WAV file."""
    brir_4ch, metrics = generate_studio_brir(
        length=length,
        width=width,
        height=height,
        treatment_key=treatment_key,
        speaker_key=speaker_key,
        head_yaw_deg=head_yaw_deg,
        fs=DEFAULT_SR,
        apply_app3_compensation=apply_app3_compensation,
    )
    peak_dbfs = save_wav_32bit_float(out_path, brir_4ch, sr=DEFAULT_SR)
    return metrics, peak_dbfs
