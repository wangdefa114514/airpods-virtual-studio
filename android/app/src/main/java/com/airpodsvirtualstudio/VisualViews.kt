package com.airpodsvirtualstudio

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.*

class FrequencyResponseView(context: Context) : View(context) {
    private var config: DSPConfig = DSPConfig()

    private val bgPaint = Paint().apply { color = Color.parseColor("#0B0D12") }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#252C3B"); strokeWidth = 2f; style = Paint.Style.STROKE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8"); textSize = 26f; typeface = Typeface.MONOSPACE
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#60A5FA"); strokeWidth = 5f; style = Paint.Style.STROKE
    }
    private val path = Path()

    fun updateConfig(cfg: DSPConfig) {
        config = cfg.copy()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 24f, 24f, bgPaint)

        val padL = 72f; val padR = 24f; val padT = 28f; val padB = 44f
        val pw = w - padL - padR; val ph = h - padT - padB
        fun xOfF(f: Double) = padL + (log10(f / 20.0) / 3.0).toFloat() * pw
        fun yOfDb(db: Double) = padT + ((12.0 - db) / 24.0).toFloat() * ph

        for (db in intArrayOf(-12, -6, 0, 6, 12)) {
            val y = yOfDb(db.toDouble())
            canvas.drawLine(padL, y, w - padR, y, gridPaint)
            if (db % 6 == 0) canvas.drawText("${if (db > 0) "+" else ""}$db", 10f, y + 9f, textPaint)
        }
        for (f in doubleArrayOf(20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0)) {
            val x = xOfF(f)
            canvas.drawLine(x, padT, x, h - padB, gridPaint)
            if (f == 20.0 || f == 100.0 || f == 1000.0 || f == 5000.0 || f == 20000.0) {
                val lbl = if (f >= 1000.0) "${(f / 1000).toInt()}k" else "${f.toInt()}"
                canvas.drawText(lbl, x - 18f, h - 12f, textPaint)
            }
        }

        val filters = if (config.bypass) emptyList() else config.activeFilters()
        curvePaint.color = if (config.bypass) Color.parseColor("#64748B") else Color.parseColor("#60A5FA")
        path.reset()
        for (i in 0..160) {
            val f = 20.0 * 1000.0.pow(i / 160.0)
            var db = 0.0
            for (flt in filters) db += flt.magDbAt(f)
            db = db.coerceIn(-12.0, 12.0)
            val x = xOfF(f); val y = yOfDb(db)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, curvePaint)

        // Highlight individual 4-14 kHz ear-canal calibration markers
        val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F59E0B"); strokeWidth = 3f; style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
        }
        if (!config.bypass && abs(config.earPeak1GainDb) >= 0.05) {
            val mx = xOfF(config.earPeak1Freq.coerceIn(20.0, 20000.0))
            canvas.drawLine(mx, padT, mx, h - padB, markerPaint)
        }
        if (!config.bypass && abs(config.earPeak2GainDb) >= 0.05) {
            val mx = xOfF(config.earPeak2Freq.coerceIn(20.0, 20000.0))
            canvas.drawLine(mx, padT, mx, h - padB, markerPaint)
        }
    }
}

class StudioFloorplanView(context: Context) : View(context) {
    private var config: DSPConfig = DSPConfig()

    private val bgPaint = Paint().apply { color = Color.parseColor("#0B0D12") }
    private val wallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399"); style = Paint.Style.STROKE; strokeWidth = 8f
    }
    private val trapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399"); alpha = 90; style = Paint.Style.FILL
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B"); style = Paint.Style.STROKE; strokeWidth = 2.5f
        pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
    }
    private val spkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#60A5FA") }
    private val headFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#252C3B") }
    private val headStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EEF2FF"); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val yawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FBBF24"); strokeWidth = 6f; strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8"); textSize = 26f; typeface = Typeface.MONOSPACE
    }

    fun updateConfig(cfg: DSPConfig) {
        config = cfg.copy()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 24f, 24f, bgPaint)

        if (config.mode == AudioMode.HEADPHONE) {
            val cx = w / 2f; val cy = h / 2f + 24f
            val effW = (config.stereoWidthPct / 100f) * (config.headphonePreset.nativeWidthPct / 100f)
            val r = min(w, h) * (0.30f * effW).coerceAtMost(0.44f)
            val arcPaint = Paint(wallPaint).apply { color = Color.parseColor("#60A5FA"); strokeWidth = 6f }
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, 195f, 150f, false, arcPaint)
            if (config.headphonePreset.cupAcoustics == CupAcoustics.ZELKOVA_WOOD) {
                val cupPaint = Paint(dashPaint).apply { color = Color.parseColor("#FBBF24") }
                canvas.drawCircle(cx, cy, r * 0.72f, cupPaint)
            } else if (config.headphonePreset.isOpenBack && config.fecPinnaCouplingPct > 0) {
                val openPaint = Paint(dashPaint).apply { color = Color.parseColor("#34D399") }
                canvas.drawCircle(cx, cy, r * 0.86f, openPaint)
            }
            canvas.drawCircle(cx, cy, 34f, headFill)
            canvas.drawCircle(cx, cy, 34f, headStroke)
            canvas.drawCircle(cx - r * 0.85f, cy - r * 0.42f, 16f, spkPaint)
            canvas.drawCircle(cx + r * 0.85f, cy - r * 0.42f, 16f, spkPaint)
            val fecTag = if (config.headphonePreset.isOpenBack) "FEC ${config.fecPinnaCouplingPct}%" else "密闭腔体"
            canvas.drawText("${config.headphonePreset.displayName} · $fecTag", 20f, 38f, textPaint)
            return
        }

        val pad = 48f; val L = config.roomLength.toFloat(); val W = config.roomWidth.toFloat()
        val scale = min((w - pad * 2) / W, (h - pad * 2 - 28f) / L)
        val rw = W * scale; val rl = L * scale
        val ox = (w - rw) / 2f; val oy = (h - rl) / 2f + 16f

        wallPaint.strokeWidth = when (config.treatment) {
            RoomTreatment.PRO_MASTERING -> 10f
            RoomTreatment.MIXING_CONTROL -> 6f
            RoomTreatment.HIFI_LIVING -> 3f
        }
        canvas.drawRect(ox, oy, ox + rw, oy + rl, wallPaint)

        if (config.treatment != RoomTreatment.HIFI_LIVING) {
            val bt = 28f
            fun tri(x: Float, y: Float, dx: Float, dy: Float) {
                val p = Path().apply { moveTo(x, y); lineTo(x + dx, y); lineTo(x, y + dy); close() }
                canvas.drawPath(p, trapPaint)
            }
            tri(ox, oy, bt, bt); tri(ox + rw, oy, -bt, bt)
            tri(ox, oy + rl, bt, -bt); tri(ox + rw, oy + rl, -bt, -bt)
        }

        val triD = minOf(W * 0.54f, L * 0.40f, 2.35f)
        val lisX = ox + rw * 0.5f; val lisY = oy + rl * 0.62f
        val spkY = oy + max(0.55f, L * 0.62f - triD * 0.78f) * scale
        val spkLX = ox + max(0.35f, W * 0.5f - triD * 0.52f) * scale
        val spkRX = ox + min(W - 0.35f, W * 0.5f + triD * 0.52f) * scale

        val triPath = Path().apply { moveTo(spkLX, spkY); lineTo(lisX, lisY); lineTo(spkRX, spkY); close() }
        canvas.drawPath(triPath, dashPaint)

        canvas.drawRect(spkLX - 14f, spkY - 14f, spkLX + 14f, spkY + 14f, spkPaint)
        canvas.drawRect(spkRX - 14f, spkY - 14f, spkRX + 14f, spkY + 14f, spkPaint)

        val yawRad = Math.toRadians(config.headYawDeg)
        canvas.drawCircle(lisX, lisY, 20f, headFill)
        canvas.drawCircle(lisX, lisY, 20f, headStroke)
        canvas.drawLine(lisX, lisY, lisX + (sin(yawRad) * 40).toFloat(), lisY - (cos(yawRad) * 40).toFloat(), yawPaint)

        val hrirLbl = if (config.hrirMode == HrirMode.KEMAR) "MIT KEMAR" else "Brown-Duda 98"
        canvas.drawText(String.format("%.1f×%.1f×%.1fm · %s", W, L, config.roomHeight, hrirLbl), 20f, 38f, textPaint)
    }
}
