using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace AirPodsVirtualStudio;

public sealed class MainForm : Form
{
    private readonly KemarHrirEngine _hrir;
    private readonly RealtimeDSPEngine _dsp;
    private readonly WindowsAudioEngine _audio;
    private readonly EqualizerApoSync _apo = new();
    private readonly DSPConfig _config = new();

    private readonly Color _bg = Color.FromArgb(11, 13, 18);
    private readonly Color _cardBg = Color.FromArgb(20, 24, 33);
    private readonly Color _cardHi = Color.FromArgb(27, 36, 54);
    private readonly Color _accent = Color.FromArgb(59, 130, 246);
    private readonly Color _accentSoft = Color.FromArgb(30, 58, 95);
    private readonly Color _green = Color.FromArgb(16, 185, 129);
    private readonly Color _amber = Color.FromArgb(245, 158, 11);
    private readonly Color _text = Color.FromArgb(241, 245, 249);
    private readonly Color _sub = Color.FromArgb(148, 163, 184);

    private readonly Dictionary<HeadphonePreset, Panel> _presetCards = new();
    private FrequencyResponsePanel _frPanel = null!;
    private StudioFloorplanPanel _floorPanel = null!;
    private Button _bypassBtn = null!;
    private Button _modeHpBtn = null!;
    private Button _modeStBtn = null!;
    private Panel _hpSection = null!;
    private Panel _stSection = null!;
    private Label _rt60Label = null!;
    private Label _preampLabel = null!;
    private Button _playBtn = null!;
    private Button _cableBtn = null!;
    private Button _sweepBtn = null!;
    private Button _apoBtn = null!;
    private Label _apoStatusLabel = null!;
    private Label _audioStatusLabel = null!;
    private ComboBox _outDevCombo = null!;
    private ComboBox _inDevCombo = null!;
    private TextBox _apoPathBox = null!;
    private TrackBar _f1Track = null!, _g1Track = null!, _f2Track = null!, _g2Track = null!;
    private Label _f1Val = null!, _g1Val = null!, _f2Val = null!, _g2Val = null!;

    private readonly System.Windows.Forms.Timer _brirDebounce = new() { Interval = 80 };

    public MainForm()
    {
        Text = "AirPods Pro 3 Virtual Studio — Windows 桌面声学控制台 v1.4.0 (实测库拟合)";
        Size = new Size(1340, 860);
        MinimumSize = new Size(1060, 700);
        BackColor = _bg;
        ForeColor = _text;
        Font = new Font("Microsoft YaHei UI", 9.5f);
        StartPosition = FormStartPosition.CenterScreen;

        _hrir = new KemarHrirEngine();
        _dsp = new RealtimeDSPEngine(_hrir, 48000.0);
        _audio = new WindowsAudioEngine(_dsp);

        _brirDebounce.Tick += (_, _) =>
        {
            _brirDebounce.Stop();
            ApplyDsp(rebuildBrir: true);
        };

        BuildLayout();
        RefreshDevices();
        ApplyDsp(rebuildBrir: true);
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        _brirDebounce.Stop();
        _audio.Dispose();
        base.OnFormClosing(e);
    }

    private void BuildLayout()
    {
        var topBar = new Panel
        {
            Dock = DockStyle.Top,
            Height = 62,
            BackColor = Color.FromArgb(15, 19, 28),
            Padding = new Padding(16, 10, 16, 10)
        };
        var titleLbl = new Label
        {
            Text = "AirPods Pro 3 Virtual Studio (Windows 64-bit)",
            Font = new Font("Microsoft YaHei UI", 13f, FontStyle.Bold),
            ForeColor = _text,
            AutoSize = true,
            Location = new Point(16, 8)
        };
        string hrirInfo = _hrir.IsLoaded ? $"MIT KEMAR 48kHz ({_hrir.PairCount}对实测)" : "Brown-Duda Fallback";
        var subLbl = new Label
        {
            Text = $"{hrirInfo} · B&K 5128 中性化 · 零 Crossfeed · Equalizer APO + WASAPI 实时引擎",
            Font = new Font("Microsoft YaHei UI", 8.5f),
            ForeColor = _sub,
            AutoSize = true,
            Location = new Point(16, 36)
        };
        topBar.Controls.Add(titleLbl);
        topBar.Controls.Add(subLbl);

        var rightTop = new FlowLayoutPanel
        {
            Dock = DockStyle.Right,
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            Padding = new Padding(0, 6, 0, 0)
        };
        var app3Chk = new CheckBox
        {
            Text = "AirPods Pro 3 补偿",
            Checked = _config.App3Comp,
            ForeColor = _text,
            AutoSize = true,
            Margin = new Padding(0, 6, 14, 0)
        };
        app3Chk.CheckedChanged += (_, _) => { _config.App3Comp = app3Chk.Checked; ApplyDsp(false); };

        _bypassBtn = MakeButton("直通 Bypass", _cardHi, 128, 34);
        _bypassBtn.Click += (_, _) => { _config.Bypass = !_config.Bypass; ApplyDsp(false); };

        rightTop.Controls.Add(app3Chk);
        rightTop.Controls.Add(_bypassBtn);
        topBar.Controls.Add(rightTop);

        var split = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 2,
            RowCount = 1,
            Padding = new Padding(10)
        };
        split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 56f));
        split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 44f));

        var leftScroll = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            FlowDirection = FlowDirection.TopDown,
            WrapContents = false,
            AutoScroll = true,
            Padding = new Padding(0, 0, 8, 12)
        };
        var rightScroll = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            FlowDirection = FlowDirection.TopDown,
            WrapContents = false,
            AutoScroll = true,
            Padding = new Padding(4, 0, 4, 12)
        };

        void SyncWidths()
        {
            int lw = Math.Max(300, leftScroll.ClientSize.Width - 26);
            foreach (Control c in leftScroll.Controls) c.Width = lw;
            int rw = Math.Max(280, rightScroll.ClientSize.Width - 26);
            foreach (Control c in rightScroll.Controls) c.Width = rw;
        }
        leftScroll.SizeChanged += (_, _) => SyncWidths();
        rightScroll.SizeChanged += (_, _) => SyncWidths();

        // Left Pane: Mode Switcher + Headphone Museum + Studio + 4-14 kHz Sweep Calibrator
        leftScroll.Controls.Add(BuildModeSwitcher());
        _hpSection = BuildHeadphoneCard();
        leftScroll.Controls.Add(_hpSection);
        _stSection = BuildStudioCard();
        leftScroll.Controls.Add(_stSection);
        leftScroll.Controls.Add(BuildCalibrationCard());

        // Right Pane: Equalizer APO Live Sync + WASAPI Virtual Cable + Built-in Player + Visualizers
        rightScroll.Controls.Add(BuildApoCard());
        rightScroll.Controls.Add(BuildWasapiCard());
        rightScroll.Controls.Add(BuildTransportCard());
        rightScroll.Controls.Add(BuildVisualizerCard());

        split.Controls.Add(leftScroll, 0, 0);
        split.Controls.Add(rightScroll, 1, 0);

        Controls.Add(split);
        Controls.Add(topBar);
        Shown += (_, _) => SyncWidths();
    }

    private Panel MakeCard(string title, string? subtitle = null)
    {
        var p = new FlowLayoutPanel
        {
            FlowDirection = FlowDirection.TopDown,
            WrapContents = false,
            AutoSize = true,
            BackColor = _cardBg,
            Padding = new Padding(14, 12, 14, 12),
            Margin = new Padding(0, 0, 0, 10)
        };
        p.Controls.Add(new Label
        {
            Text = title,
            Font = new Font("Microsoft YaHei UI", 10.5f, FontStyle.Bold),
            ForeColor = _text,
            AutoSize = true
        });
        if (!string.IsNullOrEmpty(subtitle))
        {
            p.Controls.Add(new Label
            {
                Text = subtitle,
                Font = new Font("Microsoft YaHei UI", 8.5f),
                ForeColor = _sub,
                AutoSize = true,
                MaximumSize = new Size(640, 0),
                Margin = new Padding(0, 2, 0, 8)
            });
        }
        return p;
    }

    private Button MakeButton(string text, Color bg, int width = 140, int height = 34)
    {
        var b = new Button
        {
            Text = text,
            Width = width,
            Height = height,
            BackColor = bg,
            ForeColor = _text,
            FlatStyle = FlatStyle.Flat,
            Cursor = Cursors.Hand
        };
        b.FlatAppearance.BorderColor = Color.FromArgb(45, 55, 72);
        return b;
    }

    private (TrackBar track, Label valLbl) AddSlider(Control parent, string label, int min, int max, int cur, Func<int, string> fmt, Action<int> onChange)
    {
        var row = new TableLayoutPanel
        {
            ColumnCount = 2,
            RowCount = 2,
            Width = 620,
            Height = 46,
            Margin = new Padding(0, 2, 0, 2)
        };
        row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 76f));
        row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 24f));

        var nameLbl = new Label { Text = label, ForeColor = _text, AutoSize = true, Dock = DockStyle.Fill };
        var valLbl = new Label
        {
            Text = fmt(cur),
            ForeColor = Color.FromArgb(96, 165, 250),
            Font = new Font("Consolas", 9.5f),
            TextAlign = ContentAlignment.TopRight,
            Dock = DockStyle.Fill
        };
        var tb = new TrackBar
        {
            Minimum = min,
            Maximum = max,
            Value = Math.Clamp(cur, min, max),
            TickStyle = TickStyle.None,
            Dock = DockStyle.Fill,
            Height = 24
        };
        tb.Scroll += (_, _) =>
        {
            valLbl.Text = fmt(tb.Value);
            onChange(tb.Value);
        };
        row.Controls.Add(nameLbl, 0, 0);
        row.Controls.Add(valLbl, 1, 0);
        row.Controls.Add(tb, 0, 1);
        row.SetColumnSpan(tb, 2);
        parent.Controls.Add(row);
        return (tb, valLbl);
    }

    private Panel BuildModeSwitcher()
    {
        var row = new FlowLayoutPanel
        {
            FlowDirection = FlowDirection.LeftToRight,
            AutoSize = true,
            Margin = new Padding(0, 0, 0, 10)
        };
        _modeHpBtn = MakeButton("🏛️ 传奇耳机博物馆", _accent, 310, 40);
        _modeStBtn = MakeButton("🎛️ MIT KEMAR 定制录音室", _cardBg, 310, 40);
        _modeHpBtn.Click += (_, _) => { _config.Mode = AudioMode.Headphone; ApplyDsp(false); };
        _modeStBtn.Click += (_, _) => { _config.Mode = AudioMode.Studio; ApplyDsp(true); };
        row.Controls.Add(_modeHpBtn);
        row.Controls.Add(_modeStBtn);
        return row;
    }

    private Panel BuildHeadphoneCard()
    {
        var card = MakeCard(
            "传奇旗舰耳机声学复刻",
            "Olive & Welti AES 纯频响标准 · 零 Crossfeed · 可闻耳罩微反射与胆放谐波"
        );
        var grid = new TableLayoutPanel { ColumnCount = 2, AutoSize = true, Width = 640 };
        grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
        grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));

        for (int i = 0; i < HeadphonePreset.All.Length; i++)
        {
            var preset = HeadphonePreset.All[i];
            var p = new Panel
            {
                BackColor = _cardHi,
                Padding = new Padding(10),
                Margin = new Padding(4),
                Height = 86,
                Dock = DockStyle.Fill,
                Cursor = Cursors.Hand
            };
            var l1 = new Label { Text = preset.DisplayName, Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Bold), ForeColor = _text, Location = new Point(10, 8), AutoSize = true };
            var l2 = new Label { Text = preset.Tag, Font = new Font("Microsoft YaHei UI", 8f), ForeColor = Color.FromArgb(96, 165, 250), Location = new Point(10, 29), AutoSize = true };
            var l3 = new Label { Text = preset.Desc, Font = new Font("Microsoft YaHei UI", 8f), ForeColor = _sub, Location = new Point(10, 48), Size = new Size(290, 34) };
            EventHandler onClick = (_, _) => { _config.HeadphonePreset = preset; ApplyDsp(false); };
            p.Click += onClick; l1.Click += onClick; l2.Click += onClick; l3.Click += onClick;
            p.Controls.Add(l1); p.Controls.Add(l2); p.Controls.Add(l3);
            _presetCards[preset] = p;
            grid.Controls.Add(p, i % 2, i / 2);
        }
        card.Controls.Add(grid);

        AddSlider(card, "耳机风格浓度 (Character)", 50, 150, _config.CharacterIntensityPct, v => $"{v}%", v => { _config.CharacterIntensityPct = v; ApplyDsp(false); });
        AddSlider(card, "开放式 FEC 外耳廓耦合 (Møller / PRTF)", 0, 100, _config.FecPinnaCouplingPct, v => $"{v}%", v => { _config.FecPinnaCouplingPct = v; ApplyDsp(false); });

        var erbChk = new CheckBox
        {
            Text = "高频 ERB 平滑正则化 (>4kHz 防 5128 人工耳窄带错位)",
            Checked = _config.ErbSmoothHf,
            ForeColor = _text,
            AutoSize = true,
            Margin = new Padding(0, 6, 0, 2)
        };
        erbChk.CheckedChanged += (_, _) => { _config.ErbSmoothHf = erbChk.Checked; ApplyDsp(false); };
        card.Controls.Add(erbChk);
        return card;
    }

    private Panel BuildStudioCard()
    {
        var card = MakeCard(
            "参数化声学录音室 (True-Stereo 2×2 BRIR)",
            "3D 镜像声源法 (ISM) + Eyring 混响 + 实测 MIT KEMAR 48kHz HRIR"
        );

        var hrirCb = AddCombo(card, "HRIR 双耳引擎", new[] { "MIT KEMAR 48kHz 实测 (Plan B 主引擎)", "Brown & Duda 1998 结构模型 (Fallback)" }, 0, idx =>
        {
            _config.HrirMode = idx == 0 ? HrirMode.Kemar : HrirMode.BrownDuda;
            ApplyDsp(true);
        });
        AddCombo(card, "监听音箱 (Spinorama)", Array.ConvertAll(StudioSpeaker.All, s => s.DisplayName), 0, idx =>
        {
            _config.Speaker = StudioSpeaker.All[idx];
            ApplyDsp(true);
        });
        AddCombo(card, "声学装修等级", Array.ConvertAll(RoomTreatment.All, t => t.DisplayName), 0, idx =>
        {
            _config.Treatment = RoomTreatment.All[idx];
            ApplyDsp(true);
        });

        _rt60Label = new Label { ForeColor = _green, Font = new Font("Consolas", 9.5f), AutoSize = true, Margin = new Padding(0, 4, 0, 4) };
        card.Controls.Add(_rt60Label);

        AddSlider(card, "房间长度 L", 30, 100, 54, v => $"{v / 10.0:F1} m", v => { _config.RoomLength = v / 10.0; ScheduleBrir(); });
        AddSlider(card, "房间宽度 W", 25, 80, 42, v => $"{v / 10.0:F1} m", v => { _config.RoomWidth = v / 10.0; ScheduleBrir(); });
        AddSlider(card, "房间层高 H", 22, 45, 29, v => $"{v / 10.0:F1} m", v => { _config.RoomHeight = v / 10.0; ScheduleBrir(); });
        AddSlider(card, "头部转向 Yaw", -45, 45, 0, v => $"{(v > 0 ? "+" : "")}{v}°", v => { _config.HeadYawDeg = v; ScheduleBrir(); });
        return card;
    }

    private ComboBox AddCombo(Control parent, string label, string[] items, int sel, Action<int> onSel)
    {
        parent.Controls.Add(new Label { Text = label, ForeColor = _sub, AutoSize = true, Margin = new Padding(0, 4, 0, 2) });
        var cb = new ComboBox
        {
            DropDownStyle = ComboBoxStyle.DropDownList,
            Width = 620,
            BackColor = _cardHi,
            ForeColor = _text,
            FlatStyle = FlatStyle.Flat
        };
        cb.Items.AddRange(items);
        cb.SelectedIndex = sel;
        cb.SelectedIndexChanged += (_, _) => onSel(cb.SelectedIndex);
        parent.Controls.Add(cb);
        return cb;
    }

    private Panel BuildCalibrationCard()
    {
        var card = MakeCard(
            "4–14 kHz 个体耳道扫频寻峰校准 (Hirai 2024 / ECTF)",
            "戴上 AirPods Pro 3 拖扫频条找最刺耳的封闭耳道驻波峰 f0 → 一键锁定压平，消除 5128 通用曲线 >4kHz 的 ±15dB 误差"
        );

        var row = new FlowLayoutPanel { AutoSize = true, Margin = new Padding(0, 0, 0, 6) };
        _sweepBtn = MakeButton("🔊 开启 4–14kHz 扫频寻峰", _accent, 210, 34);
        _sweepBtn.Click += (_, _) =>
        {
            if (_audio.IsPlaying && _audio.SourceKind == WinSourceKind.SweepTone)
                _audio.Stop();
            else
            {
                _audio.SelectSource(WinSourceKind.SweepTone, SelectedOutId());
                _audio.Start(SelectedOutId(), null);
            }
            RefreshUI();
        };
        var lock1 = MakeButton("📌 锁到共振峰 1", _cardHi, 130, 34);
        lock1.Click += (_, _) =>
        {
            _config.EarPeak1Freq = _audio.SweepFreqHz;
            if (_config.EarPeak1GainDb > -1.0) _config.EarPeak1GainDb = -4.5;
            _f1Track.Value = Math.Clamp((int)Math.Round(_config.EarPeak1Freq / 50.0), 80, 280);
            _f1Val.Text = $"{_f1Track.Value * 50} Hz";
            _g1Track.Value = Math.Clamp((int)Math.Round(_config.EarPeak1GainDb * 10.0), -120, 60);
            _g1Val.Text = $"{_g1Track.Value / 10.0:+0.0;-0.0;0.0} dB";
            ApplyDsp(false);
        };
        var lock2 = MakeButton("📌 锁到微调点 2", _cardHi, 130, 34);
        lock2.Click += (_, _) =>
        {
            _config.EarPeak2Freq = _audio.SweepFreqHz;
            if (Math.Abs(_config.EarPeak2GainDb) < 0.5) _config.EarPeak2GainDb = +2.5;
            _f2Track.Value = Math.Clamp((int)Math.Round(_config.EarPeak2Freq / 50.0), 80, 280);
            _f2Val.Text = $"{_f2Track.Value * 50} Hz";
            _g2Track.Value = Math.Clamp((int)Math.Round(_config.EarPeak2GainDb * 10.0), -120, 80);
            _g2Val.Text = $"{_g2Track.Value / 10.0:+0.0;-0.0;0.0} dB";
            ApplyDsp(false);
        };
        var noiseChk = new CheckBox { Text = "1/6 Oct 窄带噪声", ForeColor = _sub, AutoSize = true, Margin = new Padding(8, 8, 0, 0) };
        noiseChk.CheckedChanged += (_, _) => _audio.SweepUseNarrowNoise = noiseChk.Checked;

        row.Controls.Add(_sweepBtn);
        row.Controls.Add(lock1);
        row.Controls.Add(lock2);
        row.Controls.Add(noiseChk);
        card.Controls.Add(row);

        AddSlider(card, "寻峰扫频频率 (慢慢拖找刺耳尖峰)", 80, 280, 156, v => $"{v * 50} Hz", v => _audio.SweepFreqHz = v * 50.0);
        (_f1Track, _f1Val) = AddSlider(card, "① 共振峰频率 f1", 80, 280, 156, v => $"{v * 50} Hz", v => { _config.EarPeak1Freq = v * 50.0; ApplyDsp(false); });
        (_g1Track, _g1Val) = AddSlider(card, "① 共振峰增益 Gain1 (压平刺耳峰)", -120, 60, 0, v => $"{v / 10.0:+0.0;-0.0;0.0} dB", v => { _config.EarPeak1GainDb = v / 10.0; ApplyDsp(false); });
        AddSlider(card, "① 窄带 Q1", 15, 100, 45, v => $"Q={v / 10.0:F1}", v => { _config.EarPeak1Q = v / 10.0; ApplyDsp(false); });

        (_f2Track, _f2Val) = AddSlider(card, "② 二次校准频率 f2", 80, 280, 212, v => $"{v * 50} Hz", v => { _config.EarPeak2Freq = v * 50.0; ApplyDsp(false); });
        (_g2Track, _g2Val) = AddSlider(card, "② 二次校准增益 Gain2 (补凹谷/空气感)", -120, 80, 0, v => $"{v / 10.0:+0.0;-0.0;0.0} dB", v => { _config.EarPeak2GainDb = v / 10.0; ApplyDsp(false); });
        AddSlider(card, "② 窄带 Q2", 15, 100, 30, v => $"Q={v / 10.0:F1}", v => { _config.EarPeak2Q = v / 10.0; ApplyDsp(false); });
        AddSlider(card, "总声场宽度微调 (Stage Width)", 50, 140, 100, v => $"{v}%", v => { _config.StereoWidthPct = v; ApplyDsp(false); });

        return card;
    }

    private Panel BuildApoCard()
    {
        var card = MakeCard(
            "🚀 Equalizer APO 零延迟全局联动（推荐 · Spotify / 网易云 / 游戏）",
            "实时写入 PEQ + 32-bit Float True-Stereo 2×2 BRIR 到 Equalizer APO，零延迟、零重音、不占后台 CPU"
        );
        var pathRow = new FlowLayoutPanel { AutoSize = true, Margin = new Padding(0, 0, 0, 6) };
        _apoPathBox = new TextBox
        {
            Text = _apo.ConfigDir,
            Width = 370,
            BackColor = _cardHi,
            ForeColor = _text,
            BorderStyle = BorderStyle.FixedSingle
        };
        var browseBtn = MakeButton("选择目录", _cardHi, 90, 26);
        browseBtn.Click += (_, _) =>
        {
            using var dlg = new FolderBrowserDialog { SelectedPath = _apoPathBox.Text };
            if (dlg.ShowDialog() == DialogResult.OK)
            {
                _apoPathBox.Text = dlg.SelectedPath;
                _apo.ConfigDir = dlg.SelectedPath;
            }
        };
        pathRow.Controls.Add(_apoPathBox);
        pathRow.Controls.Add(browseBtn);
        card.Controls.Add(pathRow);

        _apoBtn = MakeButton("⚡ 开启 Equalizer APO 全局实时联动", _accent, 466, 38);
        _apoBtn.Click += (_, _) =>
        {
            _apo.ConfigDir = _apoPathBox.Text.Trim();
            _apo.SetEnabled(!_apo.IsEnabled, _config, _hrir);
            RefreshUI();
        };
        card.Controls.Add(_apoBtn);

        _apoStatusLabel = new Label
        {
            Text = _apo.StatusText,
            ForeColor = _sub,
            AutoSize = true,
            MaximumSize = new Size(470, 0),
            Margin = new Padding(0, 6, 0, 0)
        };
        card.Controls.Add(_apoStatusLabel);
        return card;
    }

    private Panel BuildWasapiCard()
    {
        var card = MakeCard(
            "🎧 WASAPI 声卡选择 & 虚拟声卡全链路直通 (含胆味 + 耳罩微反射)",
            "配合 VB-Cable（系统默认输出选 CABLE Input，下方输入选 CABLE Output、输出选 AirPods Pro 3）即可无视 APO 跑满完整实时 DSP"
        );

        card.Controls.Add(new Label { Text = "输出设备（选择你的 AirPods Pro 3）", ForeColor = _sub, AutoSize = true });
        _outDevCombo = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 466, BackColor = _cardHi, ForeColor = _text };
        card.Controls.Add(_outDevCombo);

        card.Controls.Add(new Label { Text = "虚拟声卡输入（如 CABLE Output / VoiceMeeter）", ForeColor = _sub, AutoSize = true, Margin = new Padding(0, 6, 0, 0) });
        _inDevCombo = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 466, BackColor = _cardHi, ForeColor = _text };
        card.Controls.Add(_inDevCombo);

        var row = new FlowLayoutPanel { AutoSize = true, Margin = new Padding(0, 8, 0, 0) };
        _cableBtn = MakeButton("🔌 开启虚拟声卡实时直通 (Spotify → DSP → AirPods)", _cardHi, 360, 36);
        _cableBtn.Click += (_, _) =>
        {
            if (_audio.IsPlaying && _audio.SourceKind == WinSourceKind.VirtualCable)
                _audio.Stop();
            else
            {
                _audio.SelectSource(WinSourceKind.VirtualCable, SelectedOutId(), SelectedInId());
                _audio.Start(SelectedOutId(), SelectedInId());
            }
            RefreshUI();
        };
        var refBtn = MakeButton("🔄 刷新设备", _cardHi, 100, 36);
        refBtn.Click += (_, _) => RefreshDevices();
        row.Controls.Add(_cableBtn);
        row.Controls.Add(refBtn);
        card.Controls.Add(row);
        return card;
    }

    private Panel BuildTransportCard()
    {
        var card = MakeCard("无损实时试听台 (48kHz WASAPI)", "内置试音曲 / 粉红噪声 / 导入本地 MP3·WAV·FLAC·M4A");

        var row1 = new FlowLayoutPanel { AutoSize = true };
        _playBtn = MakeButton("▶ 开始试听", _accent, 145, 36);
        _playBtn.Click += (_, _) =>
        {
            if (_audio.IsPlaying) _audio.Stop();
            else _audio.Start(SelectedOutId(), SelectedInId());
            RefreshUI();
        };
        var impBtn = MakeButton("📂 导入本地音频", _cardHi, 130, 36);
        impBtn.Click += (_, _) =>
        {
            using var dlg = new OpenFileDialog { Filter = "音频文件|*.mp3;*.wav;*.flac;*.m4a;*.aac;*.ogg|所有文件|*.*" };
            if (dlg.ShowDialog() == DialogResult.OK)
            {
                _audio.SetLocalFile(dlg.FileName, SelectedOutId());
                RefreshUI();
            }
        };
        var demoBtn = MakeButton("🎹 电钢鼓组", _cardHi, 92, 36);
        demoBtn.Click += (_, _) => { _audio.SelectSource(WinSourceKind.Demo, SelectedOutId()); if (!_audio.IsPlaying) _audio.Start(SelectedOutId(), null); RefreshUI(); };
        var pinkBtn = MakeButton("🌊 粉红噪声", _cardHi, 92, 36);
        pinkBtn.Click += (_, _) => { _audio.SelectSource(WinSourceKind.PinkNoise, SelectedOutId()); if (!_audio.IsPlaying) _audio.Start(SelectedOutId(), null); RefreshUI(); };

        row1.Controls.Add(_playBtn);
        row1.Controls.Add(impBtn);
        row1.Controls.Add(demoBtn);
        row1.Controls.Add(pinkBtn);
        card.Controls.Add(row1);

        _audioStatusLabel = new Label { Text = "就绪", ForeColor = _sub, AutoSize = true, Margin = new Padding(0, 6, 0, 2) };
        card.Controls.Add(_audioStatusLabel);

        AddSlider(card, "试听主音量", 0, 100, 85, v => $"{v}%", v => _audio.MasterVolume = v / 100f);
        return card;
    }

    private Panel BuildVisualizerCard()
    {
        var card = MakeCard("声学可视化监视器");
        _preampLabel = new Label { ForeColor = Color.FromArgb(96, 165, 250), Font = new Font("Consolas", 9f), AutoSize = true, Margin = new Padding(0, 0, 0, 4) };
        card.Controls.Add(_preampLabel);

        _frPanel = new FrequencyResponsePanel { Width = 466, Height = 165, Margin = new Padding(0, 0, 0, 8) };
        card.Controls.Add(_frPanel);

        _floorPanel = new StudioFloorplanPanel { Width = 466, Height = 195 };
        card.Controls.Add(_floorPanel);
        return card;
    }

    private void RefreshDevices()
    {
        _outDevCombo.Items.Clear();
        var outs = WindowsAudioEngine.ListOutputDevices();
        int airpodsIdx = 0;
        for (int i = 0; i < outs.Count; i++)
        {
            _outDevCombo.Items.Add(outs[i]);
            if (outs[i].FriendlyName.Contains("AirPods", StringComparison.OrdinalIgnoreCase)) airpodsIdx = i;
        }
        if (outs.Count > 0) _outDevCombo.SelectedIndex = airpodsIdx;

        _inDevCombo.Items.Clear();
        var ins = WindowsAudioEngine.ListInputDevices();
        int cableIdx = 0;
        for (int i = 0; i < ins.Count; i++)
        {
            _inDevCombo.Items.Add(ins[i]);
            if (ins[i].FriendlyName.Contains("CABLE", StringComparison.OrdinalIgnoreCase) ||
                ins[i].FriendlyName.Contains("VoiceMeeter", StringComparison.OrdinalIgnoreCase)) cableIdx = i;
        }
        if (ins.Count > 0) _inDevCombo.SelectedIndex = cableIdx;
    }

    private string? SelectedOutId() => (_outDevCombo.SelectedItem as AudioDeviceItem)?.Id;
    private string? SelectedInId() => (_inDevCombo.SelectedItem as AudioDeviceItem)?.Id;

    private void ScheduleBrir()
    {
        RefreshUI();
        _brirDebounce.Stop();
        _brirDebounce.Start();
    }

    private void ApplyDsp(bool rebuildBrir)
    {
        var snap = _config.Clone();
        RefreshUI();
        Task.Run(() =>
        {
            _dsp.ApplyConfig(snap, rebuildBrir);
            if (_apo.IsEnabled)
            {
                _apo.SyncNow(snap, _hrir, rebuildBrir);
                BeginInvoke(RefreshUI);
            }
        });
    }

    private void RefreshUI()
    {
        _frPanel.UpdateConfig(_config);
        _floorPanel.UpdateConfig(_config);

        double preamp = _config.ComputePreampDb();
        _preampLabel.Text = _config.Bypass
            ? "状态: 响度匹配直通 Bypass"
            : $"净频响曲线 · 防削波 Preamp: {preamp:F2} dB";

        double rt60 = StudioBrirEngine.ComputeRt60(_config);
        double vol = _config.RoomLength * _config.RoomWidth * _config.RoomHeight;
        _rt60Label.Text = $"容积 {vol:F1} m³ · Eyring RT60 ≈ {rt60:F2} s";

        _bypassBtn.Text = _config.Bypass ? "● 直通中 Bypass" : "直通 Bypass";
        _bypassBtn.BackColor = _config.Bypass ? _amber : _cardHi;
        _bypassBtn.ForeColor = _config.Bypass ? Color.Black : _text;

        bool isHp = _config.Mode == AudioMode.Headphone;
        _modeHpBtn.BackColor = isHp ? _accent : _cardBg;
        _modeStBtn.BackColor = !isHp ? _accent : _cardBg;
        _hpSection.Visible = isHp;
        _stSection.Visible = !isHp;

        foreach (var (preset, pnl) in _presetCards)
            pnl.BackColor = preset == _config.HeadphonePreset ? _accentSoft : _cardHi;

        _playBtn.Text = _audio.IsPlaying ? "⏸ 暂停试听" : "▶ 开始试听";
        _playBtn.BackColor = _audio.IsPlaying ? _green : _accent;

        bool cableOn = _audio.IsPlaying && _audio.SourceKind == WinSourceKind.VirtualCable;
        _cableBtn.Text = cableOn ? "⏹ 停止虚拟声卡实时直通" : "🔌 开启虚拟声卡实时直通 (Spotify → DSP → AirPods)";
        _cableBtn.BackColor = cableOn ? _green : _cardHi;

        bool sweepOn = _audio.IsPlaying && _audio.SourceKind == WinSourceKind.SweepTone;
        _sweepBtn.Text = sweepOn ? "⏹ 停止扫频寻峰" : "🔊 开启 4–14kHz 扫频寻峰";
        _sweepBtn.BackColor = sweepOn ? _amber : _accent;

        _apoBtn.Text = _apo.IsEnabled ? "⏹ 关闭 Equalizer APO 全局联动" : "⚡ 开启 Equalizer APO 全局实时联动";
        _apoBtn.BackColor = _apo.IsEnabled ? _green : _accent;
        _apoStatusLabel.Text = _apo.StatusText;
        _apoStatusLabel.ForeColor = _apo.IsEnabled ? _green : _sub;

        _audioStatusLabel.Text = _audio.StatusMessage;
    }
}
