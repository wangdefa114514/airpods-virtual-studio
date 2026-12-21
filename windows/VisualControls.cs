using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace AirPodsVirtualStudio;

public sealed class FrequencyResponsePanel : Panel
{
    private DSPConfig _cfg = new();

    public FrequencyResponsePanel()
    {
        DoubleBuffered = true;
        BackColor = Color.FromArgb(11, 13, 18);
    }

    public void UpdateConfig(DSPConfig cfg)
    {
        _cfg = cfg.Clone();
        Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        base.OnPaint(e);
        var g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.Clear(Color.FromArgb(11, 13, 18));

        float w = Width, h = Height;
        float padL = 42f, padR = 16f, padT = 16f, padB = 26f;
        float pw = Math.Max(10f, w - padL - padR);
        float ph = Math.Max(10f, h - padT - padB);

        float XOfF(double f) => padL + (float)(Math.Log10(f / 20.0) / 3.0) * pw;
        float YOfDb(double db) => padT + (float)((12.0 - db) / 24.0) * ph;

        using var gridPen = new Pen(Color.FromArgb(37, 44, 59), 1f);
        using var font = new Font("Consolas", 8.5f);
        using var textBrush = new SolidBrush(Color.FromArgb(148, 163, 184));

        foreach (int db in new[] { -12, -6, 0, 6, 12 })
        {
            float y = YOfDb(db);
            g.DrawLine(gridPen, padL, y, w - padR, y);
            if (db % 6 == 0)
                g.DrawString($"{(db > 0 ? "+" : "")}{db}", font, textBrush, 4f, y - 6f);
        }

        foreach (double f in new[] { 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0 })
        {
            float x = XOfF(f);
            g.DrawLine(gridPen, x, padT, x, h - padB);
            if (f == 20.0 || f == 100.0 || f == 1000.0 || f == 5000.0 || f == 20000.0)
            {
                string lbl = f >= 1000.0 ? $"{(int)(f / 1000)}k" : $"{(int)f}";
                g.DrawString(lbl, font, textBrush, x - 12f, h - 18f);
            }
        }

        var filters = _cfg.Bypass ? null : _cfg.ActiveFilters();
        var pts = new PointF[161];
        for (int i = 0; i <= 160; i++)
        {
            double f = 20.0 * Math.Pow(1000.0, i / 160.0);
            double db = 0.0;
            if (filters != null)
            {
                foreach (var flt in filters) db += flt.MagDbAt(f);
            }
            db = Math.Clamp(db, -12.0, 12.0);
            pts[i] = new PointF(XOfF(f), YOfDb(db));
        }

        using var curvePen = new Pen(_cfg.Bypass ? Color.FromArgb(100, 116, 139) : Color.FromArgb(96, 165, 250), 2.4f);
        g.DrawLines(curvePen, pts);

        if (!_cfg.Bypass)
        {
            using var markPen = new Pen(Color.FromArgb(245, 158, 11), 1.6f) { DashStyle = DashStyle.Dash };
            if (Math.Abs(_cfg.EarPeak1GainDb) >= 0.05)
            {
                float mx = XOfF(Math.Clamp(_cfg.EarPeak1Freq, 20.0, 20000.0));
                g.DrawLine(markPen, mx, padT, mx, h - padB);
            }
            if (Math.Abs(_cfg.EarPeak2GainDb) >= 0.05)
            {
                float mx = XOfF(Math.Clamp(_cfg.EarPeak2Freq, 20.0, 20000.0));
                g.DrawLine(markPen, mx, padT, mx, h - padB);
            }
        }
    }
}

public sealed class StudioFloorplanPanel : Panel
{
    private DSPConfig _cfg = new();

    public StudioFloorplanPanel()
    {
        DoubleBuffered = true;
        BackColor = Color.FromArgb(11, 13, 18);
    }

    public void UpdateConfig(DSPConfig cfg)
    {
        _cfg = cfg.Clone();
        Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        base.OnPaint(e);
        var g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.Clear(Color.FromArgb(11, 13, 18));

        float w = Width, h = Height;
        using var font = new Font("Consolas", 9f);
        using var textBrush = new SolidBrush(Color.FromArgb(148, 163, 184));
        using var headFill = new SolidBrush(Color.FromArgb(37, 44, 59));
        using var headStroke = new Pen(Color.FromArgb(238, 242, 255), 2f);
        using var spkBrush = new SolidBrush(Color.FromArgb(96, 165, 250));

        if (_cfg.Mode == AudioMode.Headphone)
        {
            float cx = w / 2f, cy = h / 2f + 12f;
            float effW = (_cfg.StereoWidthPct / 100f) * (_cfg.HeadphonePreset.NativeWidthPct / 100f);
            float r = Math.Min(w, h) * Math.Min(0.32f * effW, 0.44f);
            using var arcPen = new Pen(Color.FromArgb(96, 165, 250), 3f);
            g.DrawArc(arcPen, cx - r, cy - r, r * 2, r * 2, 195f, 150f);

            if (_cfg.HeadphonePreset.CupAcoustics == CupAcoustics.ZelkovaWood)
            {
                using var woodPen = new Pen(Color.FromArgb(251, 191, 36), 1.5f) { DashStyle = DashStyle.Dash };
                g.DrawEllipse(woodPen, cx - r * 0.72f, cy - r * 0.72f, r * 1.44f, r * 1.44f);
            }
            else if (_cfg.HeadphonePreset.IsOpenBack && _cfg.FecPinnaCouplingPct > 0)
            {
                using var openPen = new Pen(Color.FromArgb(52, 211, 153), 1.5f) { DashStyle = DashStyle.Dash };
                g.DrawEllipse(openPen, cx - r * 0.86f, cy - r * 0.86f, r * 1.72f, r * 1.72f);
            }

            g.FillEllipse(headFill, cx - 20f, cy - 20f, 40f, 40f);
            g.DrawEllipse(headStroke, cx - 20f, cy - 20f, 40f, 40f);
            g.FillEllipse(spkBrush, cx - r * 0.85f - 8f, cy - r * 0.42f - 8f, 16f, 16f);
            g.FillEllipse(spkBrush, cx + r * 0.85f - 8f, cy - r * 0.42f - 8f, 16f, 16f);
            string fecTag = _cfg.HeadphonePreset.IsOpenBack ? $"FEC {_cfg.FecPinnaCouplingPct}%" : "密闭腔体";
            g.DrawString($"{_cfg.HeadphonePreset.DisplayName} · {fecTag}", font, textBrush, 10f, 8f);
            return;
        }

        float pad = 28f;
        float L = (float)_cfg.RoomLength, W = (float)_cfg.RoomWidth;
        float scale = Math.Min((w - pad * 2) / W, (h - pad * 2 - 20f) / L);
        float rw = W * scale, rl = L * scale;
        float ox = (w - rw) / 2f, oy = (h - rl) / 2f + 10f;

        float wallW = _cfg.Treatment == RoomTreatment.All[0] ? 5f : (_cfg.Treatment == RoomTreatment.All[1] ? 3f : 1.5f);
        using var wallPen = new Pen(Color.FromArgb(52, 211, 153), wallW);
        g.DrawRectangle(wallPen, ox, oy, rw, rl);

        if (_cfg.Treatment != RoomTreatment.All[2])
        {
            using var trapBrush = new SolidBrush(Color.FromArgb(90, 52, 211, 153));
            float bt = 16f;
            g.FillPolygon(trapBrush, new[] { new PointF(ox, oy), new PointF(ox + bt, oy), new PointF(ox, oy + bt) });
            g.FillPolygon(trapBrush, new[] { new PointF(ox + rw, oy), new PointF(ox + rw - bt, oy), new PointF(ox + rw, oy + bt) });
            g.FillPolygon(trapBrush, new[] { new PointF(ox, oy + rl), new PointF(ox + bt, oy + rl), new PointF(ox, oy + rl - bt) });
            g.FillPolygon(trapBrush, new[] { new PointF(ox + rw, oy + rl), new PointF(ox + rw - bt, oy + rl), new PointF(ox + rw, oy + rl - bt) });
        }

        float triD = Math.Min(Math.Min(W * 0.54f, L * 0.40f), 2.35f);
        float lisX = ox + rw * 0.5f, lisY = oy + rl * 0.62f;
        float spkY = oy + Math.Max(0.55f, L * 0.62f - triD * 0.78f) * scale;
        float spkLX = ox + Math.Max(0.35f, W * 0.5f - triD * 0.52f) * scale;
        float spkRX = ox + Math.Min(W - 0.35f, W * 0.5f + triD * 0.52f) * scale;

        using var dashPen = new Pen(Color.FromArgb(100, 116, 139), 1.5f) { DashStyle = DashStyle.Dash };
        g.DrawPolygon(dashPen, new[] { new PointF(spkLX, spkY), new PointF(lisX, lisY), new PointF(spkRX, spkY) });

        g.FillRectangle(spkBrush, spkLX - 8f, spkY - 8f, 16f, 16f);
        g.FillRectangle(spkBrush, spkRX - 8f, spkY - 8f, 16f, 16f);

        double yawRad = _cfg.HeadYawDeg * Math.PI / 180.0;
        g.FillEllipse(headFill, lisX - 12f, lisY - 12f, 24f, 24f);
        g.DrawEllipse(headStroke, lisX - 12f, lisY - 12f, 24f, 24f);
        using var yawPen = new Pen(Color.FromArgb(251, 191, 36), 3f) { StartCap = LineCap.Round, EndCap = LineCap.Round };
        g.DrawLine(yawPen, lisX, lisY, lisX + (float)(Math.Sin(yawRad) * 24.0), lisY - (float)(Math.Cos(yawRad) * 24.0));

        string hrirLbl = _cfg.HrirMode == HrirMode.Kemar ? "MIT KEMAR" : "Brown-Duda 98";
        g.DrawString($"{W:F1}×{L:F1}×{_cfg.RoomHeight:F1}m · {hrirLbl}", font, textBrush, 10f, 8f);
    }
}
