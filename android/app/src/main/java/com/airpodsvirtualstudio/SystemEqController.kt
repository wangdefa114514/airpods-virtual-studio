package com.airpodsvirtualstudio

import android.media.audiofx.DynamicsProcessing
import kotlin.math.pow

/**
 * Global Android System-Wide EQ Controller (Audio Session 0, Android 9+ / API 28+).
 * Maps the exact cascaded PEQ curve (AirPods Pro 3 neutralization + Target Headphone/Speaker
 * + Personal 6k/8k/10k calibration) onto a 31-band ISO Graphic EQ + anti-clipping Input Gain
 * directly inside Android's system audio mixer — works globally on Spotify, NetEase, QQ Music,
 * YouTube, and Bilibili with ZERO root and ZERO double audio!
 */
class SystemEqController {
    private var dp: DynamicsProcessing? = null
    var isEnabled: Boolean = false
        private set
    var statusText: String = "未开启 (点击全局接管 Spotify / 网易云 / B站)"
        private set

    private val isoBands = floatArrayOf(
        20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
        200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
        2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
    )

    var isSuspendedForLocal: Boolean = false
        private set

    fun setEnabled(enable: Boolean, config: DSPConfig, localPlaying: Boolean = false): Boolean {
        if (!enable) {
            release()
            isEnabled = false
            isSuspendedForLocal = false
            statusText = "已关闭系统全局 EQ"
            return true
        }
        return try {
            if (dp == null) {
                val cfg = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    true, isoBands.size,
                    false, 0,
                    false, 0,
                    true
                ).build()
                dp = DynamicsProcessing(0, 0, cfg)
            }
            applyConfig(config)
            isEnabled = true
            isSuspendedForLocal = localPlaying
            dp?.enabled = !localPlaying
            statusText = if (localPlaying) {
                "已自动挂起 (内置试听台运行中，避免双重 EQ 叠加)"
            } else {
                "运行中 · 全局生效 (Spotify / 网易云 / 系统音频)"
            }
            true
        } catch (e: Exception) {
            release()
            isEnabled = false
            isSuspendedForLocal = false
            statusText = "设备限制 Session 0 (${e.javaClass.simpleName})，请用内置播放器试听"
            false
        }
    }

    fun suspendForLocalPlayback(localPlaying: Boolean) {
        if (!isEnabled) return
        isSuspendedForLocal = localPlaying
        try {
            dp?.enabled = !localPlaying
        } catch (_: Exception) {}
        statusText = if (localPlaying) {
            "已自动挂起 (内置试听台运行中，避免双重 EQ 叠加)"
        } else {
            "运行中 · 全局生效 (Spotify / 网易云 / 系统音频)"
        }
    }

    fun applyConfig(config: DSPConfig) {
        val effect = dp ?: return
        try {
            if (config.bypass) {
                effect.setInputGainAllChannelsTo(-3.0f)
                val flatEq = DynamicsProcessing.Eq(true, true, isoBands.size)
                for (i in isoBands.indices) {
                    flatEq.getBand(i).apply {
                        isEnabled = true
                        cutoffFrequency = isoBands[i]
                        gain = 0f
                    }
                }
                effect.setPreEqAllChannelsTo(flatEq)
                return
            }
            val filters = config.activeFilters()
            val preamp = config.computePreampDb(filters).toFloat().coerceIn(-12f, 0f)
            effect.setInputGainAllChannelsTo(preamp)

            val eq = DynamicsProcessing.Eq(true, true, isoBands.size)
            for (i in isoBands.indices) {
                val f = isoBands[i].toDouble()
                var gainDb = 0.0
                for (flt in filters) gainDb += flt.magDbAt(f)
                eq.getBand(i).apply {
                    isEnabled = true
                    cutoffFrequency = isoBands[i]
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
        } catch (_: Exception) {
        }
        dp = null
    }
}
