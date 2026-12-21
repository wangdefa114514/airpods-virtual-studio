package com.airpodsvirtualstudio

import android.media.audiofx.DynamicsProcessing
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Fallback System EQ Controller (Android 9+ / API 28+) when Shizuku full-DSP loopback is OFF.
 * Fixes Android DynamicsProcessing upper-cutoff semantics by sampling each of the 64 log-spaced
 * bands at its true geometric center frequency sqrt(fLow * fHigh), and automatically suspends
 * whenever local playback OR Shizuku full-DSP loopback is active (zero double-EQ).
 */
class SystemEqController {
    private var dp: DynamicsProcessing? = null
    var isEnabled: Boolean = false
        private set
    var isSuspendedForLocal: Boolean = false
        private set
    var statusText: String = "未开启（未开 Shizuku 时的 64 段纯 EQ 兜底）"
        private set

    // 64 logarithmically spaced upper-edge cutoff frequencies from 24 Hz to 20000 Hz
    private val bandUpperCutoffs: FloatArray = FloatArray(64) { i ->
        (24.0 * (20000.0 / 24.0).pow(i.toDouble() / 63.0)).toFloat()
    }
    private val bandCenters: DoubleArray = DoubleArray(64) { i ->
        val fLow = if (i == 0) 16.0 else bandUpperCutoffs[i - 1].toDouble()
        val fHigh = bandUpperCutoffs[i].toDouble()
        sqrt(fLow * fHigh)
    }

    fun setEnabled(enable: Boolean, config: DSPConfig, suspendNow: Boolean = false): Boolean {
        if (!enable) {
            release()
            isEnabled = false
            isSuspendedForLocal = false
            statusText = "已关闭 64 段纯 EQ 兜底"
            return true
        }
        return try {
            if (dp == null) {
                val cfg = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    true, bandUpperCutoffs.size,
                    false, 0,
                    false, 0,
                    true
                ).build()
                dp = DynamicsProcessing(0, 0, cfg)
            }
            applyConfig(config)
            isEnabled = true
            isSuspendedForLocal = suspendNow
            dp?.enabled = !suspendNow
            statusText = if (suspendNow) {
                "已自动挂起（内置试听台或 Shizuku 完整接管运行中，避免双重叠加）"
            } else {
                "运行中 · 64 段无偏移纯 EQ 兜底生效（不含卷积/耳罩）"
            }
            true
        } catch (e: Exception) {
            release()
            isEnabled = false
            isSuspendedForLocal = false
            statusText = "设备限制 Session 0 (${e.javaClass.simpleName})，请使用上方 Shizuku 完整接管"
            false
        }
    }

    fun suspendForLocalPlayback(shouldSuspend: Boolean) {
        if (!isEnabled) return
        isSuspendedForLocal = shouldSuspend
        try {
            dp?.enabled = !shouldSuspend
        } catch (_: Exception) {}
        statusText = if (shouldSuspend) {
            "已自动挂起（内置试听台或 Shizuku 完整接管运行中，避免双重叠加）"
        } else {
            "运行中 · 64 段无偏移纯 EQ 兜底生效（不含卷积/耳罩）"
        }
    }

    fun applyConfig(config: DSPConfig) {
        val effect = dp ?: return
        try {
            if (config.bypass) {
                effect.setInputGainAllChannelsTo(-3.5f)
                val flatEq = DynamicsProcessing.Eq(true, true, bandUpperCutoffs.size)
                for (i in bandUpperCutoffs.indices) {
                    flatEq.getBand(i).apply {
                        isEnabled = true
                        cutoffFrequency = bandUpperCutoffs[i]
                        gain = 0f
                    }
                }
                effect.setPreEqAllChannelsTo(flatEq)
                return
            }
            val filters = config.activeFilters()
            val preamp = config.computePreampDb(filters).toFloat().coerceIn(-12f, 0f)
            effect.setInputGainAllChannelsTo(preamp)

            val eq = DynamicsProcessing.Eq(true, true, bandUpperCutoffs.size)
            for (i in bandUpperCutoffs.indices) {
                val fCenter = bandCenters[i]
                var gainDb = 0.0
                for (flt in filters) gainDb += flt.magDbAt(fCenter)
                eq.getBand(i).apply {
                    isEnabled = true
                    cutoffFrequency = bandUpperCutoffs[i]
                    gain = gainDb.toFloat().coerceIn(-15f, 15f)
                }
            }
            effect.setPreEqAllChannelsTo(eq)

            val lim = DynamicsProcessing.Limiter(true, true, 0, 2f, 60f, 10f, -1.0f, 0f)
            effect.setLimiterAllChannelsTo(lim)
        } catch (_: Exception) {
        }
    }

    fun release() {
        try {
            dp?.enabled = false
            dp?.release()
        } catch (_: Exception) {}
        dp = null
    }
}
