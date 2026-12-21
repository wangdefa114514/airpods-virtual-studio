"""Real MIT KEMAR Diffuse-Field HRIR loader + Brown & Duda (1998) structural fallback.

Primary (Plan B):
  MIT Media Lab KEMAR Diffuse-Field Equalized HRIR dataset (Gardner & Martin, 1994),
  resampled to 48 kHz (140 taps) across 9 elevations (-30..+60 deg) and 0..180 deg azimuth.
  Supports bilinear azimuth/elevation lookup + exact left/right symmetry.

Fallback (Plan A):
  Brown & Duda (1998, IEEE Trans. Speech & Audio Processing) structural binaural model:
    - Woodworth-Schlosberg ITD
    - First-order pole-zero spherical head diffraction H_hs(w, theta) = (1 + j*(w/w0)*alpha) / (1 + j*(w/w0))
    - 5-tap pinna reflection comb-notch model (0.10-0.55 ms)
"""

from __future__ import annotations

import base64
import json
import math
from pathlib import Path
from typing import Dict, Optional, Tuple

import numpy as np
from scipy import signal

SPEED_OF_SOUND = 343.0
HEAD_RADIUS_M = 0.0875
DEFAULT_SR = 48000


class KemarHrirBank:
    """In-memory 48 kHz MIT KEMAR Diffuse-Field HRIR bank with azimuth/elevation interpolation."""

    def __init__(self, json_path: Path):
        raw = json.loads(json_path.read_text(encoding="utf-8"))
        self.sample_rate: int = int(raw["sample_rate"])
        self.taps: int = int(raw["taps"])
        self.scale: float = float(raw["scale"])
        self.source: str = str(raw.get("source", "MIT KEMAR"))
        self.table: Dict[int, Dict[int, Tuple[np.ndarray, np.ndarray]]] = {}

        for el_str, az_map in raw["elevations"].items():
            el = int(el_str)
            self.table[el] = {}
            for az_str, b64 in az_map.items():
                az = int(az_str)
                q = np.frombuffer(base64.b64decode(b64), dtype="<i2").astype(np.float64)
                stereo = (q.reshape(-1, 2) / 32767.0) * self.scale
                # ch0 = Left, ch1 = Right for +azimuth = Right
                self.table[el][az] = (stereo[:, 0], stereo[:, 1])

        self.elevs = sorted(self.table.keys())
        self.az_by_el = {el: sorted(self.table[el].keys()) for el in self.elevs}

    def _lookup_el_az(self, el: int, abs_az_deg: float) -> Tuple[np.ndarray, np.ndarray]:
        az_list = self.az_by_el[el]
        if abs_az_deg <= az_list[0]:
            return self.table[el][az_list[0]]
        if abs_az_deg >= az_list[-1]:
            return self.table[el][az_list[-1]]
        # Find bracketing azimuths for linear interpolation
        hi_idx = 0
        while hi_idx < len(az_list) and az_list[hi_idx] < abs_az_deg:
            hi_idx += 1
        lo_az = az_list[hi_idx - 1]
        hi_az = az_list[hi_idx]
        w = (abs_az_deg - lo_az) / max(hi_az - lo_az, 1e-6)
        l0, r0 = self.table[el][lo_az]
        l1, r1 = self.table[el][hi_az]
        return (1.0 - w) * l0 + w * l1, (1.0 - w) * r0 + w * r1

    def get_hrir(self, azimuth_rad: float, elevation_rad: float) -> Tuple[np.ndarray, np.ndarray]:
        """Return (h_left, h_right) for azimuth (+right, -left) and elevation (+up) in radians."""
        az_deg = math.degrees(math.atan2(math.sin(azimuth_rad), math.cos(azimuth_rad)))
        el_deg = max(self.elevs[0], min(self.elevs[-1], math.degrees(elevation_rad)))
        abs_az = abs(az_deg)

        # Bracket elevation
        if el_deg <= self.elevs[0]:
            hl, hr = self._lookup_el_az(self.elevs[0], abs_az)
        elif el_deg >= self.elevs[-1]:
            hl, hr = self._lookup_el_az(self.elevs[-1], abs_az)
        else:
            hi_idx = 0
            while hi_idx < len(self.elevs) and self.elevs[hi_idx] < el_deg:
                hi_idx += 1
            lo_el, hi_el = self.elevs[hi_idx - 1], self.elevs[hi_idx]
            we = (el_deg - lo_el) / max(hi_el - lo_el, 1e-6)
            l0, r0 = self._lookup_el_az(lo_el, abs_az)
            l1, r1 = self._lookup_el_az(hi_el, abs_az)
            hl = (1.0 - we) * l0 + we * l1
            hr = (1.0 - we) * r0 + we * r1

        # Symmetry: dataset stores +az = Right (ch0=L, ch1=R). For -az (Left), swap channels.
        if az_deg < 0.0:
            return hr.copy(), hl.copy()
        return hl.copy(), hr.copy()


def _brown_duda_head_shadow_filter(theta_rad: float, fs: int = DEFAULT_SR) -> Tuple[np.ndarray, np.ndarray]:
    """Brown & Duda (1998) exact 1st-order pole-zero spherical head diffraction filter.

    theta_rad: angle between source direction and ear normal (0 = directly facing ear, pi = opposite side).
    H_hs(s) = (1 + alpha * (s / w0)) / (1 + (s / w0)), with bilinear transform to digital (b, a).
    """
    alpha_min = 0.1
    theta_min = math.radians(150.0)
    alpha = (1.0 + alpha_min / 2.0) + (1.0 - alpha_min / 2.0) * math.cos(
        min(theta_rad, math.pi) / theta_min * math.pi
    )
    alpha = max(alpha_min, min(2.0, alpha))
    w0 = SPEED_OF_SOUND / HEAD_RADIUS_M  # ~3920 rad/s (~624 Hz)
    c = 2.0 * fs
    b0 = c * alpha + w0
    b1 = w0 - c * alpha
    a0 = c + w0
    a1 = w0 - c
    return np.array([b0 / a0, b1 / a0], dtype=np.float64), np.array([1.0, a1 / a0], dtype=np.float64)


def brown_duda_structural_hrir(
    azimuth_rad: float,
    elevation_rad: float,
    fs: int = DEFAULT_SR,
    tap_len: int = 140,
    extra_delay_samp: float = 0.0,
) -> Tuple[np.ndarray, np.ndarray]:
    """Fallback (Plan A): Brown & Duda (1998) spherical head diffraction + 5-tap pinna model."""
    az = math.atan2(math.sin(azimuth_rad), math.cos(azimuth_rad))
    abs_az = abs(az)
    if abs_az <= math.pi / 2.0:
        itd_s = (HEAD_RADIUS_M / SPEED_OF_SOUND) * (abs_az + math.sin(abs_az))
    else:
        itd_s = (HEAD_RADIUS_M / SPEED_OF_SOUND) * (math.pi - abs_az + math.sin(abs_az))
    itd_s = itd_s if az >= 0.0 else -itd_s

    base_d = 24.0 + float(extra_delay_samp)
    d_l = base_d + (itd_s * fs if itd_s > 0.0 else 0.0)
    d_r = base_d + (-itd_s * fs if itd_s < 0.0 else 0.0)

    def _sinc_imp(d: float) -> np.ndarray:
        n = np.arange(tap_len, dtype=np.float64)
        h = np.sinc(n - d) * np.hanning(tap_len)
        s = float(np.sum(h))
        return h / s if abs(s) > 1e-9 else h

    hl, hr = _sinc_imp(d_l), _sinc_imp(d_r)

    # Angle to Left ear (-pi/2) and Right ear (+pi/2)
    cos_el = math.cos(elevation_rad)
    dot_r = max(-1.0, min(1.0, math.sin(az) * cos_el))
    dot_l = -dot_r
    theta_r = math.acos(dot_r)
    theta_l = math.acos(dot_l)

    bl, al = _brown_duda_head_shadow_filter(theta_l, fs)
    br, ar = _brown_duda_head_shadow_filter(theta_r, fs)
    hl = signal.lfilter(bl, al, hl)
    hr = signal.lfilter(br, ar, hr)

    # Brown & Duda (1998) 5-reflection pinna model (creates realistic 4-12 kHz spectral pinna cues)
    el_norm = max(-1.0, min(1.0, elevation_rad / (math.pi / 2.0)))
    cos_az = math.cos(az)
    pinna_echoes = [
        (0.11 + 0.04 * el_norm, 0.32),
        (0.19 - 0.03 * cos_az, -0.26),
        (0.29 + 0.05 * el_norm, 0.18),
        (0.41 - 0.04 * el_norm, -0.14),
        (0.54, 0.09),
    ]
    pinna_ir = np.zeros(64, dtype=np.float64)
    pinna_ir[0] = 1.0
    for d_ms, amp in pinna_echoes:
        idx = int(round(d_ms * 1e-3 * fs))
        if 1 <= idx < 64:
            pinna_ir[idx] += amp * 0.55
    pinna_ir /= np.sqrt(np.sum(pinna_ir ** 2)) + 1e-12

    hl = signal.fftconvolve(hl, pinna_ir, mode="full")[:tap_len]
    hr = signal.fftconvolve(hr, pinna_ir, mode="full")[:tap_len]
    return hl, hr


_CACHED_KEMAR: Optional[KemarHrirBank] = None


def load_default_kemar() -> Optional[KemarHrirBank]:
    """Load bundled MIT KEMAR 48 kHz Diffuse-Field HRIR bank if present."""
    global _CACHED_KEMAR
    if _CACHED_KEMAR is not None:
        return _CACHED_KEMAR
    candidate = Path(__file__).resolve().parent / "data" / "kemar_df_48k.json"
    if candidate.exists():
        _CACHED_KEMAR = KemarHrirBank(candidate)
        return _CACHED_KEMAR
    return None
