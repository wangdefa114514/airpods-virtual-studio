#!/usr/bin/env python3
"""AirPods Pro 3 Virtual Studio & Legendary Headphone Museum CLI.

Commands:
  list           - List all headphone presets, studio monitors, and room treatments
  export-all     - Export all Headphone PEQ .txt, 4-ch IRs, and default Mastering Studio BRIR
  export-studio  - Export a custom studio BRIR 4-ch 48kHz WAV
  render         - Render any WAV/FLAC audio file through a headphone or virtual studio preset
  demo           - Synthesize a musical stereo test track and render 8 A/B comparison WAVs
"""

from __future__ import annotations

import argparse
import math
import os
from pathlib import Path
import numpy as np

from dsp_core import DEFAULT_SR, load_stereo_audio, normalize_peak, save_wav_24bit
from headphone_museum import (
    HEADPHONE_MUSEUM,
    export_headphone_preset,
    render_headphone_audio,
)
from studio_brir import (
    MONITOR_LIBRARY,
    TREATMENT_LIBRARY,
    export_studio_brir,
    render_studio_audio,
)

BASE_DIR = Path(__file__).resolve().parent


def synthesize_musical_demo(duration_sec: float = 8.0, fs: int = DEFAULT_SR) -> np.ndarray:
    """Synthesize a rich stereo musical test piece (warm bass, acoustic-style chords, stereo percussion, airy top)."""
    n = int(round(duration_sec * fs))
    t = np.arange(n, dtype=np.float64) / fs
    left = np.zeros(n, dtype=np.float64)
    right = np.zeros(n, dtype=np.float64)

    # 4-bar chord progression (Cmaj9 -> Am9 -> Fmaj7 -> G13), 2 seconds per bar
    chords = [
        (65.41, [261.63, 329.63, 392.00, 493.88, 587.33]),  # Cmaj9
        (55.00, [220.00, 261.63, 329.63, 392.00, 493.88]),  # Am9
        (43.65, [174.61, 220.00, 261.63, 329.63, 440.00]),  # Fmaj7
        (49.00, [196.00, 246.94, 329.63, 392.00, 587.33]),  # G13
    ]
    bar_len = duration_sec / len(chords)

    for idx, (bass_f, notes) in enumerate(chords):
        t0 = idx * bar_len
        t1 = (idx + 1) * bar_len
        mask = (t >= t0) & (t < t1)
        tl = t[mask] - t0

        # Sub/mid bass with smooth attack & decay (centered)
        env_b = (1.0 - np.exp(-tl / 0.02)) * np.exp(-tl / 1.4)
        bass = 0.24 * env_b * (
            np.sin(2.0 * math.pi * bass_f * tl)
            + 0.35 * np.sin(2.0 * math.pi * (2.0 * bass_f) * tl)
            + 0.12 * np.sin(2.0 * math.pi * (3.0 * bass_f) * tl)
        )
        left[mask] += bass
        right[mask] += bass

        # Arpeggiated stereo plucked electric-piano / guitar harmonics
        for n_i, f_note in enumerate(notes):
            onset = n_i * 0.12
            active = tl >= onset
            dt = tl[active] - onset
            env = (1.0 - np.exp(-dt / 0.005)) * np.exp(-dt / 1.1)
            tone = 0.095 * env * (
                np.sin(2.0 * math.pi * f_note * dt)
                + 0.42 * np.sin(2.0 * math.pi * 2.0 * f_note * dt) * np.exp(-dt / 0.45)
                + 0.20 * np.sin(2.0 * math.pi * 3.0 * f_note * dt) * np.exp(-dt / 0.25)
                + 0.08 * np.sin(2.0 * math.pi * 5.0 * f_note * dt) * np.exp(-dt / 0.12)
            )
            # Pan notes across stereo field (-0.75 to +0.75) to test soundstage & imaging
            pan = -0.75 + 1.5 * (n_i / max(len(notes) - 1, 1))
            g_l = math.cos((pan + 1.0) * math.pi / 4.0)
            g_r = math.sin((pan + 1.0) * math.pi / 4.0)
            idx_where = np.where(mask)[0][active]
            left[idx_where] += tone * g_l
            right[idx_where] += tone * g_r

    # Crisp transient rim/hi-hat ticks every 0.5 s (alternating L/R to test early reflections & treble)
    rng = np.random.default_rng(2026)
    for beat in range(int(duration_sec * 2)):
        start = int(beat * 0.5 * fs)
        tick_len = min(int(0.06 * fs), n - start)
        if tick_len <= 0:
            break
        dt = np.arange(tick_len, dtype=np.float64) / fs
        noise = rng.standard_normal(tick_len)
        # Simple high-pass difference for crisp hi-hat transient
        hp_noise = np.diff(noise, prepend=0.0)
        tick = 0.08 * hp_noise * np.exp(-dt / 0.012)
        if beat % 2 == 0:
            left[start : start + tick_len] += tick * 0.85
            right[start : start + tick_len] += tick * 0.35
        else:
            left[start : start + tick_len] += tick * 0.35
            right[start : start + tick_len] += tick * 0.85

    # Gentle fade-in / fade-out
    fade = int(0.05 * fs)
    ramp = np.linspace(0.0, 1.0, fade)
    left[:fade] *= ramp
    right[:fade] *= ramp
    left[-fade:] *= ramp[::-1]
    right[-fade:] *= ramp[::-1]

    stereo = np.column_stack([left, right])
    return normalize_peak(stereo, target_peak_dbfs=-3.0, only_attenuate=False)


def cmd_list(_args: argparse.Namespace) -> None:
    print("=== Legendary Headphone Museum Presets ===")
    for k, p in HEADPHONE_MUSEUM.items():
        print(f"  - {k:22s} : {p.name}")
    print("\n=== Studio Monitor Library (Spinorama) ===")
    for k, m in MONITOR_LIBRARY.items():
        print(f"  - {k:22s} : {m.name}")
    print("\n=== Acoustic Room Treatments ===")
    for k, t in TREATMENT_LIBRARY.items():
        print(f"  - {k:22s} : {t.name}")


def cmd_export_all(args: argparse.Namespace) -> None:
    peq_dir = BASE_DIR / "exports" / "peq"
    ir_dir = BASE_DIR / "exports" / "ir"
    studio_dir = BASE_DIR / "exports" / "studio"
    for d in (peq_dir, ir_dir, studio_dir):
        d.mkdir(parents=True, exist_ok=True)

    print("=== Exporting Headphone Museum PEQ & 4-ch True-Stereo IRs ===")
    for key in HEADPHONE_MUSEUM:
        peq_path = peq_dir / f"APP3_to_{key}_PEQ.txt"
        ir_path = ir_dir / f"APP3_to_{key}_TrueStereo_4ch_48k.wav"
        preamp_db, peak_dbfs = export_headphone_preset(
            key,
            str(peq_path),
            str(ir_path),
            ear_cal_6k=args.ear_cal_6k,
            ear_cal_8k=args.ear_cal_8k,
            ear_cal_10k=args.ear_cal_10k,
        )
        print(f"  [OK] {key:22s} | Preamp: {preamp_db:+.2f} dB | IR Peak: {peak_dbfs:+.2f} dBFS")

    print("\n=== Exporting Default 22.7 m^2 Pro Mastering Studio BRIR ===")
    mastering_path = studio_dir / "mastering_22m2_genelec8351b_4ch.wav"
    metrics, peak_dbfs = export_studio_brir(
        str(mastering_path),
        length=5.4,
        width=4.2,
        height=2.9,
        treatment_key="pro_mastering_room",
        speaker_key="genelec_8351b",
    )
    print(
        f"  [OK] {mastering_path.name} | {metrics.length_m}x{metrics.width_m}x{metrics.height_m}m "
        f"({metrics.area_m2} m^2) | RT60(125/1k/4k): {metrics.rt60_125hz}s / {metrics.rt60_1khz}s / {metrics.rt60_4khz}s "
        f"| Peak: {peak_dbfs:+.2f} dBFS"
    )


def cmd_export_studio(args: argparse.Namespace) -> None:
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    metrics, peak_dbfs = export_studio_brir(
        str(out_path),
        length=args.length,
        width=args.width,
        height=args.height,
        treatment_key=args.treatment,
        speaker_key=args.speaker,
        head_yaw_deg=args.yaw,
        apply_app3_compensation=not args.no_app3_comp,
    )
    print(
        f"[OK] Saved {out_path} | {metrics.length_m}x{metrics.width_m}x{metrics.height_m}m ({metrics.area_m2} m^2) "
        f"| Speaker: {metrics.speaker} | Treatment: {metrics.treatment} "
        f"| RT60(125/1k/4k): {metrics.rt60_125hz}s / {metrics.rt60_1khz}s / {metrics.rt60_4khz}s "
        f"| Peak: {peak_dbfs:+.2f} dBFS"
    )


def cmd_render(args: argparse.Namespace) -> None:
    audio, sr = load_stereo_audio(args.input, target_sr=DEFAULT_SR)
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    if args.mode == "headphone":
        out = render_headphone_audio(
            audio,
            args.preset,
            fs=sr,
            ear_cal_6k=args.ear_cal_6k,
            ear_cal_8k=args.ear_cal_8k,
            ear_cal_10k=args.ear_cal_10k,
        )
        peak_dbfs = save_wav_24bit(str(out_path), out, sr=sr)
        print(f"[OK] Rendered headphone '{args.preset}' -> {out_path} (Peak: {peak_dbfs:+.2f} dBFS)")
    else:
        out, metrics = render_studio_audio(
            audio,
            length=args.length,
            width=args.width,
            height=args.height,
            treatment_key=args.treatment,
            speaker_key=args.speaker,
            head_yaw_deg=args.yaw,
            fs=sr,
            apply_app3_compensation=not args.no_app3_comp,
            ear_cal_6k=args.ear_cal_6k,
            ear_cal_8k=args.ear_cal_8k,
            ear_cal_10k=args.ear_cal_10k,
        )
        peak_dbfs = save_wav_24bit(str(out_path), out, sr=sr)
        print(
            f"[OK] Rendered studio ({metrics.area_m2} m^2, {metrics.speaker}, {metrics.treatment}) "
            f"-> {out_path} (RT60 1kHz={metrics.rt60_1khz}s, Peak: {peak_dbfs:+.2f} dBFS)"
        )


def cmd_demo(_args: argparse.Namespace) -> None:
    demo_dir = BASE_DIR / "exports" / "demo"
    demo_dir.mkdir(parents=True, exist_ok=True)
    dry = synthesize_musical_demo(duration_sec=8.0, fs=DEFAULT_SR)

    print("=== Generating 24-bit / 48 kHz A/B Comparison Demo Suite ===")
    p0 = save_wav_24bit(str(demo_dir / "00_original_dry.wav"), dry, sr=DEFAULT_SR)
    print(f"  [OK] 00_original_dry.wav                      | Peak: {p0:+.2f} dBFS")

    hp_demos = [
        ("01_headphone_hd800s.wav", "hd800s"),
        ("02_headphone_he90.wav", "he90"),
        ("03_headphone_he1.wav", "he1"),
        ("04_headphone_sony_r10_bass_heavy.wav", "sony_r10_bass_heavy"),
    ]
    for fname, preset in hp_demos:
        rendered = render_headphone_audio(dry, preset, fs=DEFAULT_SR)
        pk = save_wav_24bit(str(demo_dir / fname), rendered, sr=DEFAULT_SR)
        print(f"  [OK] {fname:40s} | Peak: {pk:+.2f} dBFS")

    studio_demos = [
        ("05_studio_22m2_mastering_genelec8351b.wav", 5.4, 4.2, 2.9, "pro_mastering_room", "genelec_8351b"),
        ("06_studio_15m2_mixing_ns10m.wav", 4.3, 3.5, 2.7, "mixing_control_room", "yamaha_ns10m"),
        ("07_studio_32m2_hifi_atc25a.wav", 6.4, 5.0, 3.1, "hifi_living_room", "atc_scm25a"),
    ]
    for fname, l_m, w_m, h_m, tr, spk in studio_demos:
        rendered, m = render_studio_audio(
            dry, length=l_m, width=w_m, height=h_m, treatment_key=tr, speaker_key=spk, fs=DEFAULT_SR
        )
        pk = save_wav_24bit(str(demo_dir / fname), rendered, sr=DEFAULT_SR)
        print(
            f"  [OK] {fname:40s} | {m.area_m2:4.1f} m^2 | RT60(1k)={m.rt60_1khz:.2f}s | Peak: {pk:+.2f} dBFS"
        )


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="AirPods Pro 3 Virtual Studio & Headphone Museum DSP CLI")
    sub = p.add_subparsers(dest="command", required=True)

    sub.add_parser("list", help="List available presets, monitors, and room treatments")

    p_exp = sub.add_parser("export-all", help="Export all Headphone PEQs, 4-ch IRs, and default Studio BRIR")
    p_exp.add_argument("--ear-cal-6k", type=float, default=0.0)
    p_exp.add_argument("--ear-cal-8k", type=float, default=0.0)
    p_exp.add_argument("--ear-cal-10k", type=float, default=0.0)

    p_st = sub.add_parser("export-studio", help="Export a custom 4-ch Virtual Studio BRIR WAV")
    p_st.add_argument("--length", type=float, default=5.4)
    p_st.add_argument("--width", type=float, default=4.2)
    p_st.add_argument("--height", type=float, default=2.9)
    p_st.add_argument("--treatment", choices=list(TREATMENT_LIBRARY), default="pro_mastering_room")
    p_st.add_argument("--speaker", choices=list(MONITOR_LIBRARY), default="genelec_8351b")
    p_st.add_argument("--yaw", type=float, default=0.0, help="Head yaw in degrees (+right, -left)")
    p_st.add_argument("--no-app3-comp", action="store_true", help="Disable AirPods Pro 3 DF inverse EQ")
    p_st.add_argument("--out", required=True, help="Output 4-ch WAV path")

    p_ren = sub.add_parser("render", help="Render an input audio file through headphone or studio engine")
    p_ren.add_argument("--input", required=True, help="Input WAV/FLAC/OGG file")
    p_ren.add_argument("--mode", choices=["headphone", "studio"], required=True)
    p_ren.add_argument("--preset", choices=list(HEADPHONE_MUSEUM), default="hd800s")
    p_ren.add_argument("--length", type=float, default=5.4)
    p_ren.add_argument("--width", type=float, default=4.2)
    p_ren.add_argument("--height", type=float, default=2.9)
    p_ren.add_argument("--treatment", choices=list(TREATMENT_LIBRARY), default="pro_mastering_room")
    p_ren.add_argument("--speaker", choices=list(MONITOR_LIBRARY), default="genelec_8351b")
    p_ren.add_argument("--yaw", type=float, default=0.0)
    p_ren.add_argument("--no-app3-comp", action="store_true")
    p_ren.add_argument("--ear-cal-6k", type=float, default=0.0)
    p_ren.add_argument("--ear-cal-8k", type=float, default=0.0)
    p_ren.add_argument("--ear-cal-10k", type=float, default=0.0)
    p_ren.add_argument("--out", required=True, help="Output 24-bit WAV path")

    sub.add_parser("demo", help="Generate 8-track 24-bit/48kHz A/B comparison demo suite")
    return p


def main() -> None:
    parser = build_parser()
    args = parser.parse_args()
    if args.command == "list":
        cmd_list(args)
    elif args.command == "export-all":
        cmd_export_all(args)
    elif args.command == "export-studio":
        cmd_export_studio(args)
    elif args.command == "render":
        cmd_render(args)
    elif args.command == "demo":
        cmd_demo(args)


if __name__ == "__main__":
    main()
