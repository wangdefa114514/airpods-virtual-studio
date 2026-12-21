package com.airpodsvirtualstudio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import rikka.shizuku.Shizuku
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * Shared holder so MainActivity and ShizukuDspForegroundService operate on the exact same
 * live RealtimeDSPEngine instance (instant zero-glitch preset/studio/sweep updates on Spotify!).
 */
object DspRuntime {
    @Volatile var hrirEngine: KemarHrirEngine? = null
    @Volatile var dspEngine: RealtimeDSPEngine? = null
    @Volatile var masterGain: Float = 1.0f

    @Synchronized
    fun ensureInitialized(context: Context): RealtimeDSPEngine {
        dspEngine?.let { return it }
        val appCtx = context.applicationContext
        val hrir = KemarHrirEngine(appCtx)
        val dsp = RealtimeDSPEngine(hrir, 48000.0)
        hrirEngine = hrir
        dspEngine = dsp
        return dsp
    }
}

/**
 * Foreground mediaPlayback service that receives raw 48 kHz stereo PCM from
 * PrivilegedLoopbackService (Shizuku shell UID AudioPolicy ROUTE_FLAG_LOOP_BACK),
 * runs it through RealtimeDSPEngine (identical path to local files!), and outputs
 * directly to AirPods Pro 3 via AudioTrack.
 */
class ShizukuDspForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.airpodsvirtualstudio.SHIZUKU_START"
        const val ACTION_STOP = "com.airpodsvirtualstudio.SHIZUKU_STOP"
        private const val CHANNEL_ID = "virtual_studio_shizuku_dsp"
        private const val NOTIF_ID = 3001

        @Volatile var isActive: Boolean = false
            private set
        @Volatile var statusText: String = "未开启（点击用 Shizuku 免 Root 完整接管 Spotify / 全系统）"
            private set
        @Volatile var onStatusChanged: (() -> Unit)? = null

        fun isShizukuReady(): Boolean {
            return try {
                Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        }

        private fun updateStatus(active: Boolean, msg: String) {
            isActive = active
            statusText = msg
            onStatusChanged?.invoke()
        }
    }

    private var userService: ILoopbackService? = null
    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var readPipe: ParcelFileDescriptor? = null
    private var renderThread: Thread? = null
    @Volatile private var running = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = ILoopbackService.Stub.asInterface(binder)
            userService = svc
            beginLoopbackStream(svc)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            userService = null
            if (running) {
                stopPipeline("Shizuku 服务断开，已恢复系统默认音频输出")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopPipeline("已关闭 Shizuku 全局完整 DSP 接管")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundCompat("正在连接 Shizuku 完整 DSP 接管...")
                startShizukuBinding()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopPipeline(statusText)
        super.onDestroy()
    }

    private fun startForegroundCompat(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "Virtual Studio Shizuku DSP", NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AirPods Pro 3 Virtual Studio")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startShizukuBinding() {
        if (running) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            updateStatus(false, "需要 Android 13+ 才能使用 Shizuku 动态 AudioPolicy（当前 API ${Build.VERSION.SDK_INT}）")
            stopSelf()
            return
        }
        if (!Shizuku.pingBinder()) {
            updateStatus(false, "未检测到 Shizuku 服务：请先打开 Shizuku 并用「无线调试」启动")
            stopSelf()
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            updateStatus(false, "尚未授权 Shizuku，请在上方点击授权后重试")
            stopSelf()
            return
        }

        updateStatus(false, "正在启动 Shizuku shell 权限 AudioPolicy 路由...")
        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(packageName, PrivilegedLoopbackService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("loopback")
                .debuggable(false)
                .version(4)
            userServiceArgs = args
            Shizuku.bindUserService(args, serviceConnection)
        } catch (e: Throwable) {
            updateStatus(false, "绑定 Shizuku 失败: ${e.message}")
            stopSelf()
        }
    }

    private fun beginLoopbackStream(svc: ILoopbackService) {
        val dsp = DspRuntime.ensureInitialized(this)
        val sampleRate = 48000
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            val rFd = pipe[0]
            val wFd = pipe[1]
            readPipe = rFd

            val res = svc.startLoopback(wFd, Process.myUid(), sampleRate)
            // Close our copy of the write end so EOF is detected cleanly if remote dies
            try { wFd.close() } catch (_: Exception) {}

            if (res != "OK") {
                try { rFd.close() } catch (_: Exception) {}
                readPipe = null
                updateStatus(false, "Shizuku 劫持失败: $res")
                stopSelf()
                return
            }

            running = true
            startForegroundCompat("Shizuku 完整 DSP 接管运行中 (Spotify / 全系统)")
            updateStatus(true, "运行中 · Spotify / 网易云 / 全系统正实时通过完整 DSP (BRIR + 耳罩 + 胆味 + 校准)")

            renderThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT
                )
                val bufBytes = max(minBuf * 3, 2048 * 2 * 4)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                val inStream = FileInputStream(rFd.fileDescriptor)
                val framesPerBlock = 512
                val blockBytes = framesPerBlock * 2 * 4
                val rawBytes = ByteArray(blockBytes)
                val bb = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
                val floatBuf = FloatArray(framesPerBlock * 2)
                var silentBlocks = 0

                try {
                    track.play()
                    while (running) {
                        var offset = 0
                        while (offset < blockBytes && running) {
                            val n = inStream.read(rawBytes, offset, blockBytes - offset)
                            if (n <= 0) {
                                running = false
                                break
                            }
                            offset += n
                        }
                        if (!running || offset < blockBytes) break

                        bb.clear()
                        var peak = 0f
                        for (i in floatBuf.indices) {
                            val v = bb.float
                            floatBuf[i] = v
                            val av = abs(v)
                            if (av > peak) peak = av
                        }

                        if (peak < 1e-6f) {
                            silentBlocks++
                        } else {
                            silentBlocks = 0
                        }

                        // Silence gate (>1.5s pure silence -> skip DSP to save tablet battery)
                        if (silentBlocks < 140) {
                            dsp.processInterleaved(floatBuf, framesPerBlock)
                            val g = DspRuntime.masterGain
                            if (abs(g - 1f) > 0.01f) {
                                for (i in floatBuf.indices) floatBuf[i] *= g
                            }
                        } else {
                            floatBuf.fill(0f)
                        }
                        track.write(floatBuf, 0, floatBuf.size, AudioTrack.WRITE_BLOCKING)
                    }
                } catch (_: Exception) {
                } finally {
                    try { inStream.close() } catch (_: Exception) {}
                    try { track.stop(); track.release() } catch (_: Exception) {}
                }
            }, "ShizukuDspRenderThread").also { it.start() }
        } catch (e: Throwable) {
            stopPipeline("启动 Shizuku 管道失败: ${e.message}")
            stopSelf()
        }
    }

    private fun stopPipeline(msg: String) {
        running = false
        try { userService?.stopLoopback() } catch (_: Exception) {}
        try { readPipe?.close() } catch (_: Exception) {}
        readPipe = null
        try { renderThread?.join(500) } catch (_: Exception) {}
        renderThread = null

        val args = userServiceArgs
        if (args != null) {
            try { Shizuku.unbindUserService(args, serviceConnection, true) } catch (_: Exception) {}
            userServiceArgs = null
        }
        userService = null
        updateStatus(false, msg)
    }
}
