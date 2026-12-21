package com.airpodsvirtualstudio

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/**
 * Loads bundled 48 kHz MIT KEMAR Diffuse-Field HRIRs (Gardner & Martin, 1994)
 * with Brown & Duda (1998) pole-zero spherical head + 5-tap pinna structural fallback.
 */
class KemarHrirEngine(context: Context) {
    var isLoaded: Boolean = false
        private set
    var taps: Int = 140
        private set
    var pairCount: Int = 0
        private set

    private var elevs: IntArray = intArrayOf()
    private val azByEl = HashMap<Int, IntArray>()
    private val table = HashMap<Int, HashMap<Int, Pair<FloatArray, FloatArray>>>()

    init {
        try {
            val jsonStr = context.assets.open("kemar_df_48k.json").bufferedReader().use { it.readText() }
            val root = JSONObject(jsonStr)
            taps = root.getInt("taps")
            val scale = root.getDouble("scale").toFloat()
            val elevObj = root.getJSONObject("elevations")
            val elList = mutableListOf<Int>()
            val elKeys = elevObj.keys()
            var count = 0
            while (elKeys.hasNext()) {
                val elStr = elKeys.next()
                val el = elStr.toInt()
                elList.add(el)
                val azObj = elevObj.getJSONObject(elStr)
                val azList = mutableListOf<Int>()
                val azMap = HashMap<Int, Pair<FloatArray, FloatArray>>()
                val azKeys = azObj.keys()
                while (azKeys.hasNext()) {
                    val azStr = azKeys.next()
                    val az = azStr.toInt()
                    azList.add(az)
                    val bytes = Base64.decode(azObj.getString(azStr), Base64.DEFAULT)
                    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    val lArr = FloatArray(taps)
                    val rArr = FloatArray(taps)
                    for (i in 0 until taps) {
                        lArr[i] = (bb.short.toFloat() / 32767f) * scale
                        rArr[i] = (bb.short.toFloat() / 32767f) * scale
                    }
                    azMap[az] = Pair(lArr, rArr)
                    count++
                }
                azList.sort()
                azByEl[el] = azList.toIntArray()
                table[el] = azMap
            }
            elList.sort()
            elevs = elList.toIntArray()
            pairCount = count
            isLoaded = elevs.isNotEmpty()
        } catch (_: Exception) {
            isLoaded = false
        }
    }

    fun getHrir(azRad: Double, elRad: Double, mode: HrirMode, fs: Double = 48000.0): Pair<FloatArray, FloatArray> {
        return if (mode == HrirMode.KEMAR && isLoaded) {
            lookupKemar(azRad, elRad)
        } else {
            brownDudaFallback(azRad, elRad, fs)
        }
    }

    private fun lookupKemar(azRad: Double, elRad: Double): Pair<FloatArray, FloatArray> {
        val azDeg = atan2(sin(azRad), cos(azRad)) * 180.0 / PI
        val absAz = abs(azDeg)
        val elDeg = (elRad * 180.0 / PI).coerceIn(elevs.first().toDouble(), elevs.last().toDouble())

        fun lookupEl(el: Int): Pair<FloatArray, FloatArray> {
            val list = azByEl[el]!!
            val map = table[el]!!
            if (absAz <= list[0]) return map[list[0]]!!
            if (absAz >= list.last()) return map[list.last()]!!
            var hi = 1
            while (hi < list.size && list[hi] < absAz) hi++
            val loAz = list[hi - 1]; val hiAz = list[hi]
            val w = ((absAz - loAz) / max(hiAz - loAz, 1)).toFloat()
            val (l0, r0) = map[loAz]!!
            val (l1, r1) = map[hiAz]!!
            val lOut = FloatArray(taps); val rOut = FloatArray(taps)
            for (i in 0 until taps) {
                lOut[i] = (1f - w) * l0[i] + w * l1[i]
                rOut[i] = (1f - w) * r0[i] + w * r1[i]
            }
            return Pair(lOut, rOut)
        }

        val (hl, hr) = when {
            elDeg <= elevs.first() -> lookupEl(elevs.first())
            elDeg >= elevs.last() -> lookupEl(elevs.last())
            else -> {
                var hi = 1
                while (hi < elevs.size && elevs[hi] < elDeg) hi++
                val loEl = elevs[hi - 1]; val hiEl = elevs[hi]
                val we = ((elDeg - loEl) / max(hiEl - loEl, 1)).toFloat()
                val (l0, r0) = lookupEl(loEl)
                val (l1, r1) = lookupEl(hiEl)
                val lOut = FloatArray(taps); val rOut = FloatArray(taps)
                for (i in 0 until taps) {
                    lOut[i] = (1f - we) * l0[i] + we * l1[i]
                    rOut[i] = (1f - we) * r0[i] + we * r1[i]
                }
                Pair(lOut, rOut)
            }
        }
        return if (azDeg < 0.0) Pair(hr, hl) else Pair(hl, hr)
    }

    /** Fallback (Plan A): Brown & Duda (1998) 1st-order pole-zero spherical head + 5-tap pinna model. */
    private fun brownDudaFallback(azRad: Double, elRad: Double, fs: Double): Pair<FloatArray, FloatArray> {
        val c = 343.0; val headR = 0.0875
        val az = atan2(sin(azRad), cos(azRad))
        val absAz = abs(az)
        val itdMag = if (absAz <= PI / 2.0) (headR / c) * (absAz + sin(absAz)) else (headR / c) * (PI - absAz + sin(absAz))
        val itd = if (az >= 0.0) itdMag else -itdMag
        val dL = 22.0 + if (itd > 0.0) itd * fs else 0.0
        val dR = 22.0 + if (itd < 0.0) -itd * fs else 0.0

        fun makeEar(delaySamp: Double, thetaRad: Double): FloatArray {
            val x = DoubleArray(taps)
            var sum = 0.0
            for (n in 0 until taps) {
                val u = n - delaySamp
                val s = if (abs(u) < 1e-9) 1.0 else sin(PI * u) / (PI * u)
                val w = 0.5 - 0.5 * cos(2.0 * PI * n / (taps - 1))
                x[n] = s * w; sum += x[n]
            }
            if (abs(sum) > 1e-9) for (n in 0 until taps) x[n] /= sum

            val alphaMin = 0.1; val thetaMin = Math.toRadians(150.0)
            val alpha = ((1.0 + alphaMin / 2.0) + (1.0 - alphaMin / 2.0) * cos(min(thetaRad, PI) / thetaMin * PI))
                .coerceIn(alphaMin, 2.0)
            val w0 = c / headR; val cf = 2.0 * fs
            val b0 = (cf * alpha + w0) / (cf + w0)
            val b1 = (w0 - cf * alpha) / (cf + w0)
            val a1 = (w0 - cf) / (cf + w0)
            val y = DoubleArray(taps)
            for (n in 0 until taps) y[n] = b0 * x[n] + if (n > 0) b1 * x[n - 1] - a1 * y[n - 1] else 0.0

            val elN = (elRad / (PI / 2.0)).coerceIn(-1.0, 1.0)
            val echoes = arrayOf(
                0.11 + 0.04 * elN to 0.30,
                0.19 - 0.03 * cos(az) to -0.24,
                0.29 + 0.05 * elN to 0.16,
                0.41 - 0.04 * elN to -0.12,
                0.54 to 0.08
            )
            val out = FloatArray(taps) { y[it].toFloat() }
            for ((dMs, amp) in echoes) {
                val dIdx = (dMs / 1000.0 * fs).roundToInt()
                if (dIdx in 1 until taps) {
                    for (n in dIdx until taps) out[n] += (y[n - dIdx] * amp * 0.52).toFloat()
                }
            }
            return out
        }

        val dotR = (sin(az) * cos(elRad)).coerceIn(-1.0, 1.0)
        return Pair(makeEar(dL, acos(-dotR)), makeEar(dR, acos(dotR)))
    }
}
