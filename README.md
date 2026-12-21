# AirPods Pro 3 Virtual Studio & Legendary Headphone Museum

An audiophile Python DSP engine that turns **AirPods Pro 3** into both:
1. **A Parameterized Virtual Acoustic Studio** — custom room dimensions (L × W × H), 3rd-order 3D Image Source Method (ISM) early reflections, 6-surface frequency-dependent acoustic treatment (bass traps, rockwool panels, QRD diffuser), multi-band Eyring RT60 diffuse tail, Spinorama-based studio monitors (on-axis + off-axis), and analytical binaural HRTF with head-yaw support.
2. **A Legendary Headphone Museum** — AirPods Pro 3 (ANC On, B&K 5128 Diffuse Field baseline) inverse calibration + 3D acoustic profiles for iconic headphones (Sennheiser HD 800 S, Orpheus HE 90 / HE 1, Sony MDR-R10 Bass-Light & Bass-Heavy), including angled-driver crossfeed, wooden-cup micro-resonance IRs, and subtle vacuum-tube even-order harmonics.

## Quick Start

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt

# List all presets, studio monitors, and room treatments
.venv/bin/python main.py list

# Export all PEQ .txt files, 4-ch True-Stereo headphone IRs, and 22.7 m² mastering studio BRIR
.venv/bin/python main.py export-all

# Generate 8-track 24-bit/48kHz A/B comparison demo suite in exports/demo/
.venv/bin/python main.py demo
```

## Render Your Own Music

```bash
# Render a track through Sony MDR-R10 (Bass-Heavy)
.venv/bin/python main.py render \
  --input your_song.wav \
  --mode headphone \
  --preset sony_r10_bass_heavy \
  --out exports/out_r10.wav

# Render a track inside a custom 28 m² mixing control room with Neumann KH 120 II monitors
.venv/bin/python main.py render \
  --input your_song.wav \
  --mode studio \
  --length 6.0 --width 4.7 --height 3.0 \
  --treatment mixing_control_room \
  --speaker neumann_kh120ii \
  --out exports/out_studio.wav

# Export a standalone 4-channel True-Stereo 48 kHz BRIR WAV for external convolvers
.venv/bin/python main.py export-studio \
  --length 5.8 --width 4.5 --height 3.0 \
  --treatment pro_mastering_room \
  --speaker atc_scm25a \
  --out exports/studio/my_atc_room.wav
```

## Included Exports

- `exports/peq/` — Ready-to-import EqualizerAPO / iOS 27 system PEQ `.txt` files (with anti-clipping preamp) for:
  - `neutral_reference`, `hd800s`, `he90`, `he1`, `sony_r10_bass_light`, `sony_r10_bass_heavy`
- `exports/ir/` — 32-bit float / 48 kHz 4-channel True-Stereo (`LL, LR, RL, RR`) headphone convolution IRs
- `exports/studio/` — 32-bit float / 48 kHz 4-channel True-Stereo mastering studio BRIR (`mastering_22m2_genelec8351b_4ch.wav`)

## AirPods Pro 3 Listening Setup

- **ANC**: On
- **iOS 27 Built-in 3-Band EQ**: Recommended (Default)
- **System Spatial Audio / Spatialize Stereo**: Off (prevents double-HRTF / double-room coloration)
