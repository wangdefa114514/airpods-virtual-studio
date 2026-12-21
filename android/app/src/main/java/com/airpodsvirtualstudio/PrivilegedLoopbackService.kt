package com.airpodsvirtualstudio

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shizuku UserService running under shell (UID 2000) privilege — NO ROOT REQUIRED.
 * Registers a pure Android 13+ Dynamic AudioPolicy with ROUTE_FLAG_LOOP_BACK,
 * routing Spotify / NetEase / QQ Music / Bilibili directly into our RealtimeDSPEngine
 * while excluding our own app UID (zero feedback, zero double audio, bypasses Spotify's
 * allowAudioPlaybackCapture="false").
 */
class PrivilegedLoopbackService : ILoopbackService.Stub {

    private val baseContext: Context?

    @Suppress("unused")
    constructor() {
        baseContext = null
    }

    @Suppress("unused")
    constructor(context: Context) {
        baseContext = context
    }

    @Volatile private var running = false
    private var captureThread: Thread? = null
    private var policyThread: HandlerThread? = null
    private var activeAudioManager: AudioManager? = null
    private var activePolicy: Any? = null
    private var activeRecord: AudioRecord? = null
    private var activePipe: ParcelFileDescriptor? = null

    private class ShellContextWrapper(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"
        override fun getApplicationContext(): Context = this
        override fun getAttributionSource(): AttributionSource {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AttributionSource.Builder(Process.myUid())
                    .setPackageName("com.android.shell")
                    .build()
            } else {
                super.getAttributionSource()
            }
        }
    }

    private fun resolveShellContext(): Context {
        val raw = baseContext ?: run {
            val atCls = Class.forName("android.app.ActivityThread")
            val cur = atCls.getMethod("currentActivityThread").invoke(null)
                ?: atCls.getMethod("systemMain").invoke(null)
            atCls.getMethod("getSystemContext").invoke(cur) as Context
        }
        return ShellContextWrapper(raw)
    }

    override fun startLoopback(writePipe: ParcelFileDescriptor?, excludeUid: Int, sampleRate: Int): String {
        stopLoopback()
        if (writePipe == null) return "ERR: writePipe is null"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return "ERR: 动态 AudioPolicy 免 Root 劫持需要 Android 13+ (当前 API ${Build.VERSION.SDK_INT})"
        }

        return try {
            val shellCtx = resolveShellContext()
            val am = shellCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            // 1. Build AudioMixingRule: capture USAGE_MEDIA / GAME / UNKNOWN, exclude our own app UID
            val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleBuilder = ruleBuilderCls.getConstructor().newInstance()

            val ruleMatchUsage = ruleCls.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            val ruleMatchUid = ruleCls.getField("RULE_MATCH_UID").getInt(null)

            val addRuleAttr = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
            for (usage in intArrayOf(
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_UNKNOWN
            )) {
                val attr = AudioAttributes.Builder().setUsage(usage).build()
                addRuleAttr.invoke(ruleBuilder, attr, ruleMatchUsage)
            }

            // Exclude our own app UID so our AudioTrack output plays directly to AirPods Pro 3
            val excludeMixRule = ruleBuilderCls.getMethod("excludeMixRule", Int::class.javaPrimitiveType, Any::class.java)
            excludeMixRule.invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(excludeUid))

            val mixingRule = ruleBuilderCls.getMethod("build").invoke(ruleBuilder)

            // 2. Build AudioMix with pure ROUTE_FLAG_LOOP_BACK (0x2)
            // Pure loopback removes matched streams (Spotify, etc.) from direct rendering -> ZERO double audio!
            val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mixBuilder = mixBuilderCls.getConstructor(ruleCls).newInstance(mixingRule)
            val routeLoopBack = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)

            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()

            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, fmt)
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, routeLoopBack)
            val audioMix = mixBuilderCls.getMethod("build").invoke(mixBuilder)

            // 3. Build & Register AudioPolicy
            val ht = HandlerThread("AudioPolicyLoop").apply { start() }
            policyThread = ht

            val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
            val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyBuilder = policyBuilderCls.getConstructor(Context::class.java).newInstance(shellCtx)
            policyBuilderCls.getMethod("addMix", mixCls).invoke(policyBuilder, audioMix)
            policyBuilderCls.getMethod("setLooper", Looper::class.java).invoke(policyBuilder, ht.looper)
            val policy = policyBuilderCls.getMethod("build").invoke(policyBuilder)

            val regMethod = AudioManager::class.java.getMethod("registerAudioPolicy", policyCls)
            val regStatus = regMethod.invoke(am, policy) as Int
            if (regStatus != 0) {
                ht.quitSafely()
                policyThread = null
                return "ERR: registerAudioPolicy 失败 (code=$regStatus，可能被该机型 ROM 限制)"
            }

            // 4. Create AudioRecord sink from registered AudioPolicy
            val createSink = policyCls.getMethod("createAudioRecordSink", mixCls)
            val record = createSink.invoke(policy, audioMix) as? AudioRecord
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                unregisterQuietly(am, policy)
                ht.quitSafely()
                policyThread = null
                return "ERR: createAudioRecordSink 初始化失败"
            }

            activeAudioManager = am
            activePolicy = policy
            activeRecord = record
            activePipe = writePipe
            running = true

            record.startRecording()
            captureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val outStream = FileOutputStream(writePipe.fileDescriptor)
                val framesPerBlock = 512
                val shortBuf = ShortArray(framesPerBlock * 2)
                val byteBuf = ByteBuffer.allocate(framesPerBlock * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
                val floatView = byteBuf.asFloatBuffer()
                try {
                    while (running) {
                        val readSamples = record.read(shortBuf, 0, shortBuf.size, AudioRecord.READ_BLOCKING)
                        if (readSamples > 0) {
                            floatView.clear()
                            for (i in 0 until readSamples) {
                                floatView.put(shortBuf[i] / 32768f)
                            }
                            outStream.write(byteBuf.array(), 0, readSamples * 4)
                        } else if (readSamples < 0) {
                            break
                        }
                    }
                } catch (_: Exception) {
                    // Pipe closed by client or AudioRecord stopped -> cleanly release policy below!
                } finally {
                    try { outStream.close() } catch (_: Exception) {}
                    cleanupInternal()
                }
            }, "ShizukuLoopbackCapture").also { it.start() }

            "OK"
        } catch (t: Throwable) {
            val rootCause = if (t is java.lang.reflect.InvocationTargetException && t.targetException != null) {
                t.targetException
            } else t
            stopLoopback()
            "ERR: ${rootCause.javaClass.simpleName}: ${rootCause.message}"
        }
    }

    override fun stopLoopback() {
        running = false
        try { activeRecord?.stop() } catch (_: Exception) {}
        try { captureThread?.join(500) } catch (_: Exception) {}
        captureThread = null
        cleanupInternal()
    }

    override fun isRunning(): Boolean = running

    override fun destroy() {
        stopLoopback()
        System.exit(0)
    }

    @Synchronized
    private fun cleanupInternal() {
        running = false
        try { activeRecord?.stop() } catch (_: Exception) {}
        try { activeRecord?.release() } catch (_: Exception) {}
        activeRecord = null

        val am = activeAudioManager
        val pol = activePolicy
        if (am != null && pol != null) {
            unregisterQuietly(am, pol)
        }
        activeAudioManager = null
        activePolicy = null

        try { activePipe?.close() } catch (_: Exception) {}
        activePipe = null

        try { policyThread?.quitSafely() } catch (_: Exception) {}
        policyThread = null
    }

    private fun unregisterQuietly(am: AudioManager, policy: Any) {
        try {
            val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
            AudioManager::class.java.getMethod("unregisterAudioPolicy", policyCls).invoke(am, policy)
        } catch (_: Exception) {
            try {
                val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
                AudioManager::class.java.getMethod("unregisterAudioPolicyAsync", policyCls).invoke(am, policy)
            } catch (_: Exception) {}
        }
    }
}
