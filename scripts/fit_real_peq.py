#!/usr/bin/env python3
"""
Fits exact 8-10 band RBJ Biquad PEQ filters to REAL laboratory frequency response CSVs:
  - AirPods Pro 3rd Gen (SoundGuys B&K 5128) -> JM-1 with Harman filters (B&K 5128)
  - Sennheiser HD 800 S (Oratory1990 GRAS 45BC-10) - Harman Over-Ear 2018
  - Sennheiser HE 1 Orpheus 2 (Oratory1990 GRAS 45BC-10) - Harman Over-Ear 2018
  - Sennheiser HE 90 Orpheus (Oratory1990 GRAS 45BC-10) - Harman Over-Ear 2018
  - Sony MDR-R10 (Oratory1990 GRAS 45BC-10) - Harman Over-Ear 2018

Uses 1/6-octave Gaussian log-frequency smoothing above 4 kHz (per Welti/Olive AES 9658 & Hirai 2024)
and greedy + coordinate-descent least-squares optimization from 20 Hz to 10 kHz (with gentle 10-14 kHz tail).
"""
import csv, math, bisect, json

FS = 48000.0

def load_csv(path):
    freqs, vals = [], []
    with open(path, encoding="utf-8") as fh:
        rd = csv.reader(fh)
        next(rd)
        for row in rd:
            if len(row) >= 2:
                freqs.append(float(row[0]))
                vals.append(float(row[1]))
    return freqs, vals

def interp_log(f_grid, xs, ys):
    lxs = [math.log(x) for x in xs]
    out = []
    for f in f_grid:
        lf = math.log(f)
        if lf <= lxs[0]:
            out.append(ys[0])
        elif lf >= lxs[-1]:
            out.append(ys[-1])
        else:
            i = bisect.bisect_right(lxs, lf) - 1
            t = (lf - lxs[i]) / (lxs[i + 1] - lxs[i])
            out.append(ys[i] + t * (ys[i + 1] - ys[i]))
    return out

def smooth_curve(f_grid, y_grid):
    """Variable octave smoothing: 1/12 oct < 1 kHz, 1/6 oct 1-4 kHz, 1/3 oct > 4 kHz."""
    log2_f = [math.log2(f) for f in f_grid]
    out = []
    for i, f in enumerate(f_grid):
        bw = (1.0 / 12.0) if f < 1000 else ((1.0 / 6.0) if f < 4000 else (1.0 / 3.0))
        sigma = bw * 0.5
        w_sum = 0.0
        v_sum = 0.0
        li = log2_f[i]
        for j, lj in enumerate(log2_f):
            d = (lj - li) / sigma
            if abs(d) < 3.5:
                w = math.exp(-0.5 * d * d)
                w_sum += w
                v_sum += w * y_grid[j]
        out.append(v_sum / w_sum)
    return out

def biquad_mag_db(f_grid, ftype, fc, gain_db, q):
    fc = max(18.0, min(fc, 16000.0))
    q = max(0.35, min(q, 8.0))
    w0 = 2.0 * math.pi * fc / FS
    cw0, sw0 = math.cos(w0), math.sin(w0)
    A = 10.0 ** (gain_db / 40.0)
    alpha = sw0 / (2.0 * q)
    if ftype == "PK":
        b0, b1, b2 = 1 + alpha * A, -2 * cw0, 1 - alpha * A
        a0, a1, a2 = 1 + alpha / A, -2 * cw0, 1 - alpha / A
    elif ftype == "LS":
        t = 2 * math.sqrt(A) * alpha
        b0 = A * ((A + 1) - (A - 1) * cw0 + t)
        b1 = 2 * A * ((A - 1) - (A + 1) * cw0)
        b2 = A * ((A + 1) - (A - 1) * cw0 - t)
        a0 = (A + 1) + (A - 1) * cw0 + t
        a1 = -2 * ((A - 1) + (A + 1) * cw0)
        a2 = (A + 1) + (A - 1) * cw0 - t
    else:  # HS
        t = 2 * math.sqrt(A) * alpha
        b0 = A * ((A + 1) + (A - 1) * cw0 + t)
        b1 = -2 * A * ((A - 1) + (A + 1) * cw0)
        b2 = A * ((A + 1) + (A - 1) * cw0 - t)
        a0 = (A + 1) - (A - 1) * cw0 + t
        a1 = 2 * ((A - 1) - (A + 1) * cw0)
        a2 = (A + 1) - (A - 1) * cw0 - t
    b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0
    out = []
    for f in f_grid:
        w = 2.0 * math.pi * f / FS
        cw, sw = math.cos(w), math.sin(w)
        c2w, s2w = math.cos(2 * w), math.sin(2 * w)
        nr = b0 + b1 * cw + b2 * c2w
        ni = -b1 * sw - b2 * s2w
        dr = 1.0 + a1 * cw + a2 * c2w
        di = -a1 * sw - a2 * s2w
        mag2 = (nr * nr + ni * ni) / max(dr * dr + di * di, 1e-18)
        out.append(10.0 * math.log10(max(mag2, 1e-18)))
    return out

def fit_peq(f_grid, target_db, weights, num_pk=7, max_gain=12.0):
    # Start with 1 LowShelf + num_pk Peaking + 1 HighShelf = num_pk + 2 bands
    # Greedy initialization on residual
    bands = []
    cur = [0.0] * len(f_grid)

    # 1. Low-shelf around 85 Hz
    low_vals = [target_db[i] for i, f in enumerate(f_grid) if 25 <= f <= 60]
    ls_g = max(-max_gain, min(max_gain, sum(low_vals) / len(low_vals)))
    bands.append(["LS", 85.0, ls_g, 0.71])
    resp = biquad_mag_db(f_grid, *bands[-1])
    cur = [c + r for c, r in zip(cur, resp)]

    # 2. High-shelf around 10000 Hz
    hi_vals = [target_db[i] - cur[i] for i, f in enumerate(f_grid) if 9000 <= f <= 13000]
    hs_g = max(-max_gain, min(max_gain, sum(hi_vals) / len(hi_vals)))
    bands.append(["HS", 10000.0, hs_g, 0.71])
    resp = biquad_mag_db(f_grid, *bands[-1])
    cur = [c + r for c, r in zip(cur, resp)]

    # 3. Greedy peaking filters at max weighted residual error
    for _ in range(num_pk):
        best_i = max(range(len(f_grid)), key=lambda i: abs(target_db[i] - cur[i]) * weights[i])
        fc = f_grid[best_i]
        g = max(-max_gain, min(max_gain, target_db[best_i] - cur[best_i]))
        q = 1.8 if fc < 3000 else 2.2
        bands.append(["PK", fc, g, q])
        resp = biquad_mag_db(f_grid, *bands[-1])
        cur = [c + r for c, r in zip(cur, resp)]

    # 4. Coordinate descent refinement across all bands (fc, gain, Q)
    def eval_loss(res_arr):
        s = 0.0
        for i in range(len(f_grid)):
            e = (target_db[i] - res_arr[i]) * weights[i]
            s += e * e
        return s

    for it in range(18):
        step_scale = 0.85 ** it
        for b_idx in range(len(bands)):
            ft, fc, g, q = bands[b_idx]
            old_r = biquad_mag_db(f_grid, ft, fc, g, q)
            base = [cur[i] - old_r[i] for i in range(len(f_grid))]
            best_loss = eval_loss(cur)

            # Tune frequency
            f_mults = [1.0 - 0.18 * step_scale, 1.0 + 0.18 * step_scale]
            for fm in f_mults:
                nfc = max(25.0, min(12500.0, fc * fm))
                if ft == "LS": nfc = max(35.0, min(180.0, nfc))
                if ft == "HS": nfc = max(6000.0, min(13500.0, nfc))
                nr = biquad_mag_db(f_grid, ft, nfc, g, q)
                cand = [base[i] + nr[i] for i in range(len(f_grid))]
                loss = eval_loss(cand)
                if loss < best_loss:
                    best_loss = loss; fc = nfc; cur = cand

            # Tune gain
            for dg in [-2.0 * step_scale, +2.0 * step_scale, -0.5 * step_scale, +0.5 * step_scale]:
                ng = max(-max_gain, min(max_gain, g + dg))
                nr = biquad_mag_db(f_grid, ft, fc, ng, q)
                cand = [base[i] + nr[i] for i in range(len(f_grid))]
                loss = eval_loss(cand)
                if loss < best_loss:
                    best_loss = loss; g = ng; cur = cand

            # Tune Q
            q_max = 1.2 if ft != "PK" else (4.5 if fc < 4000 else 3.5)
            q_min = 0.55 if ft != "PK" else 0.65
            for qm in [1.0 - 0.25 * step_scale, 1.0 + 0.25 * step_scale]:
                nq = max(q_min, min(q_max, q * qm))
                nr = biquad_mag_db(f_grid, ft, fc, g, nq)
                cand = [base[i] + nr[i] for i in range(len(f_grid))]
                loss = eval_loss(cand)
                if loss < best_loss:
                    best_loss = loss; q = nq; cur = cand

            bands[b_idx] = [ft, round(fc, 1), round(g, 2), round(q, 2)]

    # Drop negligible bands (< 0.15 dB) and sort by frequency
    bands = [b for b in bands if abs(b[2]) >= 0.15]
    bands.sort(key=lambda b: b[1])

    # Compute RMS error (20 Hz - 10 kHz)
    tot = [0.0] * len(f_grid)
    for b in bands:
        r = biquad_mag_db(f_grid, *b)
        tot = [t + x for t, x in zip(tot, r)]
    errs = [(target_db[i] - tot[i]) ** 2 for i, f in enumerate(f_grid) if 25 <= f <= 10000]
    rms = math.sqrt(sum(errs) / len(errs))
    return bands, rms

f_grid = [20.0 * (14000.0 / 20.0) ** (i / 159.0) for i in range(160)]
weights = [1.0 if f <= 8000 else (0.55 if f <= 11000 else 0.20) for f in f_grid]

def norm1k(f_g, y_g):
    i1k = min(range(len(f_g)), key=lambda i: abs(f_g[i] - 1000.0))
    ref = y_g[i1k]
    return [y - ref for y in y_g]

# 1. AirPods Pro 3 (SoundGuys B&K 5128) -> JM-1 with Harman filters (B&K 5128)
f_a3, r_a3 = load_csv("data/measured/app3_5128_soundguys.csv")
f_jm, r_jm = load_csv("data/measured/jm1_harman.csv")
a3_g = norm1k(f_grid, interp_log(f_grid, f_a3, r_a3))
jm_g = norm1k(f_grid, interp_log(f_grid, f_jm, r_jm))
app3_corr = smooth_curve(f_grid, [jm_g[i] - a3_g[i] for i in range(len(f_grid))])

# 2. Oratory1990 GRAS 45BC-10 Headphones relative to Harman Over-Ear 2018
f_ho, r_ho = load_csv("data/measured/harman_oe_2018.csv")
ho_g = norm1k(f_grid, interp_log(f_grid, f_ho, r_ho))

jobs = [
    ("APP3_TO_JM1", "SoundGuys B&K 5128 -> JM-1 Harman", app3_corr, 7, 10.0),
]
for key, fname, label in [
    ("HD800S", "hd800s_oratory1990.csv", "Oratory1990 GRAS 45BC-10 (Sennheiser HD 800 S)"),
    ("HE1", "he1_oratory1990.csv", "Oratory1990 GRAS 45BC-10 (Sennheiser HE 1 Orpheus 2)"),
    ("HE90", "he90_oratory1990.csv", "Oratory1990 GRAS 45BC-10 (Sennheiser HE 90 Orpheus)"),
    ("MDR_R10", "mdr_r10_oratory1990.csv", "Oratory1990 GRAS 45BC-10 (Sony MDR-R10)"),
]:
    fh, rh = load_csv("data/measured/" + fname)
    hg = norm1k(f_grid, interp_log(f_grid, fh, rh))
    # Cap extreme sub-bass drop at -14 dB so R10 -20dB @ 20Hz doesn't destabilize LS
    diff = [max(-14.0, min(12.0, hg[i] - ho_g[i])) for i in range(len(f_grid))]
    diff_sm = smooth_curve(f_grid, diff)
    jobs.append((key, label, diff_sm, 7, 12.0))

results = {}
for key, label, curve, npk, mg in jobs:
    bands, rms = fit_peq(f_grid, curve, weights, num_pk=npk, max_gain=mg)
    results[key] = {"source": label, "rms_db_25_10k": round(rms, 2), "bands": bands}
    print(f"\n=== {key} ({label}) | RMS(25Hz-10kHz) = {rms:.2f} dB ===")
    for b in bands:
        print(f"  {b[0]:2s}  Fc={b[1]:7.1f} Hz  Gain={b[2]:+6.2f} dB  Q={b[3]:.2f}")

with open("data/measured/fitted_real_peq.json", "w") as out_f:
    json.dump(results, out_f, indent=2)
print("\nSaved data/measured/fitted_real_peq.json")
