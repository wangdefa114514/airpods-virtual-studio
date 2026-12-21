package com.airpodsvirtualstudio

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var hrirEngine: KemarHrirEngine
    private lateinit var dspEngine: RealtimeDSPEngine
    private lateinit var audioPlayer: AudioPlayerEngine
    private val systemEq = SystemEqController()

    private val dspExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingBrirRunnable: Runnable? = null

    private var config = DSPConfig()
    private var loadedFileName: String? = null

    // Dynamic UI references refreshed on state changes
    private var rootContainer: LinearLayout? = null
    private var frView: FrequencyResponseView? = null
    private var floorView: StudioFloorplanView? = null
    private var statusBadge: TextView? = null
    private var preampLabel: TextView? = null
    private var rt60Label: TextView? = null
    private var playBtn: Button? = null
    private var bypassBtn: Button? = null
    private var eqStatusTv: TextView? = null
    private var fileLabelTv: TextView? = null
    private var modeHeadphoneBtn: Button? = null
    private var modeStudioBtn: Button? = null
    private var headphoneSection: LinearLayout? = null
    private var studioSection: LinearLayout? = null
    private val presetCards = HashMap<HeadphonePreset, LinearLayout>()

    private val colorBg = Color.parseColor("#0B0D12")
    private val colorCard = Color.parseColor("#141821")
    private val colorCardHi = Color.parseColor("#1B2436")
    private val colorBorder = Color.parseColor("#252C3B")
    private val colorAccent = Color.parseColor("#3B82F6")
    private val colorAccentSoft = Color.parseColor("#1E3A5F")
    private val colorGreen = Color.parseColor("#10B981")
    private val colorAmber = Color.parseColor("#F59E0B")
    private val colorText = Color.parseColor("#F1F5F9")
    private val colorSub = Color.parseColor("#94A3B8")

    private val openAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            loadedFileName = queryFileName(uri) ?: "本地音频"
            audioPlayer.setLocalFile(uri)
            refreshUIState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = colorBg
        @Suppress("DEPRECATION")
        window.navigationBarColor = colorBg

        hrirEngine = KemarHrirEngine(this)
        dspEngine = RealtimeDSPEngine(hrirEngine, 48000.0)
        audioPlayer = AudioPlayerEngine(this, dspEngine)

        buildAdaptiveLayout()
        applyDSP(rebuildBrir = true)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        buildAdaptiveLayout()
        refreshUIState()
    }

    override fun onDestroy() {
        super.onDestroy()
        pendingBrirRunnable?.let { mainHandler.removeCallbacks(it) }
        audioPlayer.stop()
        systemEq.release()
        dspExecutor.shutdownNow()
    }

    private fun isWideScreen(): Boolean {
        val cfg = resources.configuration
        return cfg.screenWidthDp >= 600 || cfg.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun roundedBg(fill: Int, stroke: Int = colorBorder, radiusDp: Int = 14, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), stroke)
        }
    }

    private fun buildAdaptiveLayout() {
        presetCards.clear()
        val wide = isWideScreen()

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        outer.addView(buildTopBar(wide))

        if (wide) {
            // Tablet / Landscape Two-Pane Studio Console
            val split = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
                setPadding(dp(12), dp(6), dp(12), dp(12))
            }

            val leftScroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.32f).apply {
                    marginEnd = dp(10)
                }
                isVerticalScrollBarEnabled = false
            }
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            leftCol.addView(buildModeSwitcher())
            leftCol.addView(buildHeadphoneSection(columns = 2))
            leftCol.addView(buildStudioSection())
            leftCol.addView(buildCalibrationCard())
            leftScroll.addView(leftCol)

            val rightScroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f)
                isVerticalScrollBarEnabled = false
            }
            val rightCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            rightCol.addView(buildTransportCard())
            rightCol.addView(buildGlobalEqCard())
            rightCol.addView(buildVisualizerCard(frHeightDp = 180, floorHeightDp = 215))
            rightScroll.addView(rightCol)

            split.addView(leftScroll)
            split.addView(rightScroll)
            outer.addView(split)
        } else {
            // Phone Portrait Single-Column Layout
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(6), dp(12), dp(20))
            }
            col.addView(buildTransportCard())
            col.addView(buildGlobalEqCard())
            col.addView(buildModeSwitcher())
            col.addView(buildHeadphoneSection(columns = 2))
            col.addView(buildStudioSection())
            col.addView(buildVisualizerCard(frHeightDp = 165, floorHeightDp = 195))
            col.addView(buildCalibrationCard())
            scroll.addView(col)
            outer.addView(scroll)
        }

        rootContainer = outer
        setContentView(outer)
        refreshUIState()
    }

    private fun buildTopBar(wide: Boolean): View {
        val bar = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            setBackgroundColor(Color.parseColor("#0F131C"))
        }

        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                if (wide) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                if (wide) 1f else 0f
            )
        }
        val title = TextView(this).apply {
            text = "AirPods Pro 3 Virtual Studio"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wide) 20f else 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val sub = TextView(this).apply {
            val hrirInfo = if (hrirEngine.isLoaded) "MIT KEMAR 48kHz (${hrirEngine.pairCount}对实测)" else "Brown-Duda 模型"
            text = "$hrirInfo · B&K 5128 中性化 · 零 Crossfeed"
            setTextColor(colorSub)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        statusBadge = sub
        titleBox.addView(title)
        titleBox.addView(sub)
        bar.addView(titleBox)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (!wide) topMargin = dp(8)
            }
        }

        val compSwitch = Switch(this).apply {
            text = "APP3 补偿  "
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isChecked = config.app3Comp
            setOnCheckedChangeListener { _, checked ->
                config.app3Comp = checked
                applyDSP(rebuildBrir = false)
            }
        }
        actions.addView(compSwitch)

        val byp = Button(this).apply {
            text = "直通 Bypass"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(colorText)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)
            ).apply { marginStart = dp(8) }
            setOnClickListener {
                config.bypass = !config.bypass
                applyDSP(rebuildBrir = false)
            }
        }
        bypassBtn = byp
        actions.addView(byp)
        bar.addView(actions)

        return bar
    }

    private fun makeCard(title: String? = null, subtitle: String? = null): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorCard, colorBorder, 14, 1)
            setPadding(dp(14), dp(12), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }

            if (title != null) {
                addView(TextView(context).apply {
                    text = title
                    setTextColor(colorText)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.DEFAULT_BOLD
                })
            }
            if (subtitle != null) {
                addView(TextView(context).apply {
                    text = subtitle
                    setTextColor(colorSub)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(0, dp(2), 0, dp(8))
                })
            }
        }
    }

    private fun buildModeSwitcher(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val hpBtn = Button(this).apply {
            text = "🏛️ 传奇耳机博物馆"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                config.mode = AudioMode.HEADPHONE
                applyDSP(rebuildBrir = false)
            }
        }
        val stBtn = Button(this).apply {
            text = "🎛️ MIT KEMAR 定制录音室"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(6) }
            setOnClickListener {
                config.mode = AudioMode.STUDIO
                applyDSP(rebuildBrir = true)
            }
        }
        modeHeadphoneBtn = hpBtn
        modeStudioBtn = stBtn
        row.addView(hpBtn)
        row.addView(stBtn)
        return row
    }

    private fun buildHeadphoneSection(columns: Int): View {
        val container = makeCard(
            "传奇旗舰耳机声学复刻",
            "Olive & Welti AES 纯频响标准 · 零 Crossfeed 保留 100% 原生声场"
        )
        headphoneSection = container

        val presets = HeadphonePreset.values()
        var i = 0
        while (i < presets.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            for (c in 0 until columns) {
                val idx = i + c
                if (idx < presets.size) {
                    val preset = presets[idx]
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                            if (c > 0) marginStart = dp(8)
                        }
                        setOnClickListener {
                            config.headphonePreset = preset
                            applyDSP(rebuildBrir = false)
                        }
                        addView(TextView(context).apply {
                            text = preset.displayName
                            setTextColor(colorText)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                            typeface = Typeface.DEFAULT_BOLD
                        })
                        addView(TextView(context).apply {
                            text = preset.tag
                            setTextColor(Color.parseColor("#60A5FA"))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            setPadding(0, dp(2), 0, dp(4))
                        })
                        addView(TextView(context).apply {
                            text = preset.desc
                            setTextColor(colorSub)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        })
                    }
                    presetCards[preset] = card
                    row.addView(card)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) }
                    })
                }
            }
            container.addView(row)
            i += columns
        }
        return container
    }

    private fun buildStudioSection(): View {
        val container = makeCard(
            "参数化声学录音室 (True-Stereo 2×2 BRIR)",
            "3D 镜像声源法 (ISM) + Eyring 混响 + 实测 MIT KEMAR HRIR"
        )
        studioSection = container

        // HRIR Mode Spinner
        addSpinnerRow(
            container, "HRIR 双耳引擎",
            listOf("MIT KEMAR 48kHz 实测 (Plan B 主引擎)", "Brown & Duda 1998 结构模型 (Plan A Fallback)"),
            if (config.hrirMode == HrirMode.KEMAR) 0 else 1
        ) { pos ->
            val next = if (pos == 0) HrirMode.KEMAR else HrirMode.BROWN_DUDA
            if (config.hrirMode != next) {
                config.hrirMode = next
                applyDSP(rebuildBrir = true)
            }
        }

        // Studio Speaker Spinner
        val speakers = StudioSpeaker.values()
        addSpinnerRow(
            container, "监听音箱 (Spinorama)",
            speakers.map { it.displayName },
            speakers.indexOf(config.speaker)
        ) { pos ->
            if (config.speaker != speakers[pos]) {
                config.speaker = speakers[pos]
                applyDSP(rebuildBrir = true)
            }
        }

        // Room Treatment Spinner
        val treatments = RoomTreatment.values()
        addSpinnerRow(
            container, "声学装修等级",
            treatments.map { it.displayName },
            treatments.indexOf(config.treatment)
        ) { pos ->
            if (config.treatment != treatments[pos]) {
                config.treatment = treatments[pos]
                applyDSP(rebuildBrir = true)
            }
        }

        val rt = TextView(this).apply {
            setTextColor(colorGreen)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, dp(6))
        }
        rt60Label = rt
        container.addView(rt)

        // Room sliders
        addSliderRow(container, "房间长度 L", 30, 100, (config.roomLength * 10).roundToInt(), { "${it / 10.0} m" }) { v ->
            config.roomLength = v / 10.0
            scheduleBrirRebuild()
        }
        addSliderRow(container, "房间宽度 W", 25, 80, (config.roomWidth * 10).roundToInt(), { "${it / 10.0} m" }) { v ->
            config.roomWidth = v / 10.0
            scheduleBrirRebuild()
        }
        addSliderRow(container, "房间层高 H", 22, 45, (config.roomHeight * 10).roundToInt(), { "${it / 10.0} m" }) { v ->
            config.roomHeight = v / 10.0
            scheduleBrirRebuild()
        }
        addSliderRow(container, "头部转向 Yaw", -45, 45, config.headYawDeg.roundToInt(), { "${if (it > 0) "+" else ""}${it}°" }) { v ->
            config.headYawDeg = v.toDouble()
            scheduleBrirRebuild()
        }

        return container
    }

    private fun buildCalibrationCard(): View {
        val card = makeCard(
            "声场宽度 & 个人耳道高频微调",
            "默认 100% 原生声场 · 如觉得某频段刺耳或发闷可针对耳道共振微调"
        )
        addSliderRow(card, "声场宽度", 50, 140, config.stereoWidthPct, { "$it%" }) { v ->
            config.stereoWidthPct = v
            applyDSP(rebuildBrir = false)
        }
        addSliderRow(card, "6 kHz 齿音区", -60, 60, (config.cal6kDb * 10).roundToInt(), { String.format("%+.1f dB", it / 10.0) }) { v ->
            config.cal6kDb = v / 10.0
            applyDSP(rebuildBrir = false)
        }
        addSliderRow(card, "8 kHz 耳道峰", -60, 60, (config.cal8kDb * 10).roundToInt(), { String.format("%+.1f dB", it / 10.0) }) { v ->
            config.cal8kDb = v / 10.0
            applyDSP(rebuildBrir = false)
        }
        addSliderRow(card, "10 kHz 空气感", -60, 60, (config.cal10kDb * 10).roundToInt(), { String.format("%+.1f dB", it / 10.0) }) { v ->
            config.cal10kDb = v / 10.0
            applyDSP(rebuildBrir = false)
        }

        val resetBtn = Button(this).apply {
            text = "重置个人校准与声场 (100% / 0dB)"
            isAllCaps = false
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = roundedBg(colorCardHi, colorBorder, 10, 1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { topMargin = dp(6) }
            setOnClickListener {
                config.stereoWidthPct = 100
                config.cal6kDb = 0.0
                config.cal8kDb = 0.0
                config.cal10kDb = 0.0
                buildAdaptiveLayout()
                applyDSP(rebuildBrir = false)
            }
        }
        card.addView(resetBtn)
        return card
    }

    private fun buildTransportCard(): View {
        val card = makeCard(
            "无损实时试听台 (48kHz 原生 AudioTrack)",
            "4× 防爆音大缓冲 · 零 GC 实时卷积 · 彻底解决安卓蓝牙爆音"
        )

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val pBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1.2f).apply { marginEnd = dp(6) }
            setOnClickListener {
                if (audioPlayer.isPlaying) audioPlayer.stop() else audioPlayer.start()
                refreshUIState()
            }
        }
        playBtn = pBtn

        val impBtn = Button(this).apply {
            text = "📂 导入本地音频"
            isAllCaps = false
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundedBg(colorCardHi, colorBorder, 10, 1)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            setOnClickListener {
                openAudioLauncher.launch(arrayOf("audio/*"))
            }
        }
        row1.addView(pBtn)
        row1.addView(impBtn)
        card.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val demoBtn = Button(this).apply {
            text = "🎹 内置电钢鼓组"
            isAllCaps = false
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = roundedBg(colorCardHi, colorBorder, 10, 1)
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                audioPlayer.selectSource(SourceKind.DEMO)
                if (!audioPlayer.isPlaying) audioPlayer.start()
                refreshUIState()
            }
        }
        val pinkBtn = Button(this).apply {
            text = "🌊 粉红噪声校准"
            isAllCaps = false
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            background = roundedBg(colorCardHi, colorBorder, 10, 1)
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
            setOnClickListener {
                audioPlayer.selectSource(SourceKind.PINK_NOISE)
                if (!audioPlayer.isPlaying) audioPlayer.start()
                refreshUIState()
            }
        }
        row2.addView(demoBtn)
        row2.addView(pinkBtn)
        card.addView(row2)

        val fl = TextView(this).apply {
            setTextColor(colorSub)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2), 0, dp(4))
        }
        fileLabelTv = fl
        card.addView(fl)

        addSliderRow(card, "试听主音量", 0, 100, (audioPlayer.masterVolume * 100).roundToInt(), { "$it%" }) { v ->
            audioPlayer.masterVolume = v / 100f
        }
        return card
    }

    private fun buildGlobalEqCard(): View {
        val card = makeCard(
            "Android 全局系统 EQ (Spotify / 网易云 / B站)",
            "调用系统原生 31 段 DynamicsProcessing (Session 0)，无需 Root 全局接管调音"
        )
        val sw = Switch(this).apply {
            text = "开启全局系统 EQ (切换耳机预设实时同步)"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isChecked = systemEq.isEnabled
            setOnCheckedChangeListener { buttonView, isChecked ->
                val ok = systemEq.setEnabled(isChecked, config)
                if (!ok && isChecked) {
                    buttonView.isChecked = false
                }
                refreshUIState()
            }
        }
        card.addView(sw)

        val st = TextView(this).apply {
            text = systemEq.statusText
            setTextColor(if (systemEq.isEnabled) colorGreen else colorSub)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, 0)
        }
        eqStatusTv = st
        card.addView(st)
        return card
    }

    private fun buildVisualizerCard(frHeightDp: Int, floorHeightDp: Int): View {
        val card = makeCard("声学可视化监视器")

        val pLbl = TextView(this).apply {
            setTextColor(Color.parseColor("#60A5FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, dp(6))
        }
        preampLabel = pLbl
        card.addView(pLbl)

        val fv = FrequencyResponseView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(frHeightDp)
            ).apply { bottomMargin = dp(10) }
        }
        frView = fv
        card.addView(fv)

        val flv = StudioFloorplanView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(floorHeightDp)
            )
        }
        floorView = flv
        card.addView(flv)
        return card
    }

    private fun addSpinnerRow(
        parent: LinearLayout,
        label: String,
        items: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit
    ) {
        val lbl = TextView(this).apply {
            text = label
            setTextColor(colorSub)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(2))
        }
        parent.addView(lbl)

        val spinner = Spinner(this).apply {
            background = roundedBg(colorCardHi, colorBorder, 10, 1)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { bottomMargin = dp(6) }
        }
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parentGroup: ViewGroup): View {
                val tv = super.getView(position, convertView, parentGroup) as TextView
                tv.setTextColor(colorText)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parentGroup: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parentGroup) as TextView
                tv.setBackgroundColor(colorCard)
                tv.setTextColor(colorText)
                tv.setPadding(dp(12), dp(12), dp(12), dp(12))
                return tv
            }
        }
        spinner.adapter = adapter
        spinner.setSelection(selectedIndex.coerceIn(0, items.lastIndex), false)
        var initialized = false
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (!initialized) {
                    initialized = true
                    return
                }
                onSelected(pos)
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        parent.addView(spinner)
    }

    private fun addSliderRow(
        parent: LinearLayout,
        label: String,
        minVal: Int,
        maxVal: Int,
        currentVal: Int,
        formatter: (Int) -> String,
        onChanged: (Int) -> Unit
    ) {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val nameTv = TextView(this).apply {
            text = label
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valTv = TextView(this).apply {
            text = formatter(currentVal)
            setTextColor(Color.parseColor("#60A5FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
        }
        header.addView(nameTv)
        header.addView(valTv)
        parent.addView(header)

        val seek = SeekBar(this).apply {
            max = maxVal - minVal
            progress = (currentVal - minVal).coerceIn(0, maxVal - minVal)
            progressTintList = ColorStateList.valueOf(colorAccent)
            thumbTintList = ColorStateList.valueOf(colorText)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = minVal + p
                    valTv.text = formatter(v)
                    if (fromUser) onChanged(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        parent.addView(seek)
    }

    private fun scheduleBrirRebuild() {
        refreshUIState()
        pendingBrirRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { applyDSP(rebuildBrir = true) }
        pendingBrirRunnable = r
        mainHandler.postDelayed(r, 70)
    }

    private fun applyDSP(rebuildBrir: Boolean) {
        val snap = config.copy()
        refreshUIState()
        if (systemEq.isEnabled) {
            systemEq.applyConfig(snap)
        }
        dspExecutor.execute {
            dspEngine.applyConfig(snap, rebuildBrir)
        }
    }

    private fun refreshUIState() {
        frView?.updateConfig(config)
        floorView?.updateConfig(config)

        val preamp = config.computePreampDb()
        preampLabel?.text = if (config.bypass) {
            "状态: 响度匹配直通 Bypass (Preamp 锁定)"
        } else {
            String.format("净频响曲线 · 防削波 Preamp: %.2f dB", preamp)
        }

        val rt60 = StudioBrirEngine.computeRt60(config)
        val vol = config.roomLength * config.roomWidth * config.roomHeight
        rt60Label?.text = String.format("容积 %.1f m³ · Eyring RT60 ≈ %.2f s", vol, rt60)

        bypassBtn?.apply {
            text = if (config.bypass) "● 直通中 (Bypass)" else "直通 Bypass"
            background = roundedBg(
                if (config.bypass) colorAmber else colorCardHi,
                if (config.bypass) colorAmber else colorBorder,
                10, 1
            )
            setTextColor(if (config.bypass) Color.BLACK else colorText)
        }

        val isHp = config.mode == AudioMode.HEADPHONE
        modeHeadphoneBtn?.apply {
            background = roundedBg(if (isHp) colorAccent else colorCard, if (isHp) colorAccent else colorBorder, 12, 1)
            setTextColor(if (isHp) Color.WHITE else colorSub)
        }
        modeStudioBtn?.apply {
            background = roundedBg(if (!isHp) colorAccent else colorCard, if (!isHp) colorAccent else colorBorder, 12, 1)
            setTextColor(if (!isHp) Color.WHITE else colorSub)
        }

        headphoneSection?.visibility = if (isHp) View.VISIBLE else View.GONE
        studioSection?.visibility = if (isHp) View.GONE else View.VISIBLE

        for ((preset, card) in presetCards) {
            val active = preset == config.headphonePreset
            card.background = roundedBg(
                if (active) colorAccentSoft else colorCardHi,
                if (active) colorAccent else colorBorder,
                12,
                if (active) 2 else 1
            )
        }

        playBtn?.apply {
            text = if (audioPlayer.isPlaying) "⏸ 暂停试听" else "▶ 开始试听"
            background = roundedBg(
                if (audioPlayer.isPlaying) colorGreen else colorAccent,
                if (audioPlayer.isPlaying) colorGreen else colorAccent,
                10, 0
            )
        }

        val srcStr = when (audioPlayer.sourceKind) {
            SourceKind.DEMO -> "当前音源：内置立体声电钢 + 鼓组试音曲"
            SourceKind.PINK_NOISE -> "当前音源：立体声粉红噪声频响校准"
            SourceKind.LOCAL_FILE -> "当前音源：${loadedFileName ?: "本地音频"}"
        }
        fileLabelTv?.text = srcStr

        eqStatusTv?.apply {
            text = systemEq.statusText
            setTextColor(if (systemEq.isEnabled) colorGreen else colorSub)
        }
    }

    private fun queryFileName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
