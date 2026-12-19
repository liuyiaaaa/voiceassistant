package com.example.voiceassistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * 前台常驻服务：麦克风采集 → Vosk 离线中文识别 → 指令解析执行
 */
class VoiceService : Service() {

    companion object {
        private const val TAG = "VoiceAssistant"
        private const val CHANNEL_ID = "va_service"
        private const val NOTI_ID = 3001

        @Volatile var running = false
        @Volatile var status = "未启动"
        @Volatile var lastHeard = ""
        @Volatile var lastResult = ""

        fun start(ctx: Context) {
            val i = Intent(ctx, VoiceService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, VoiceService::class.java))
        }
    }

    @Volatile private var stopRequested = false
    private var worker: Thread? = null
    private var record: AudioRecord? = null
    private var recognizer: Recognizer? = null
    private var model: Model? = null
    @Volatile private var awakeUntil = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val noti = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("语音助手运行中")
            .setContentText("说：导航到天安门 / 下一首 / 音量加大 …")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(NOTI_ID, noti)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL_ID, "语音助手", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker == null) {
            stopRequested = false
            running = true
            worker = Thread { runLoop() }.also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopRequested = true
        worker?.interrupt()
        worker = null
        running = false
        status = "已停止"
        super.onDestroy()
    }

    private fun runLoop() {
        try {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                status = "没有麦克风权限，请在设置页点启动并授权"
                running = false
                return
            }

            // 1. 打开 codec 麦克风通路
            Su.run("tinymix 'Capture MIC Path' ${Prefs.micPath(this)}")
            status = "准备模型…"

            // 2. 准备模型（首次从 assets 解压到 filesDir）
            val modelDir = prepareModel()
            status = "加载模型…"
            val m = Model(modelDir.absolutePath)
            model = m
            val rec = Recognizer(m, 16000.0f)
            recognizer = rec
            status = "正在聆听…"

            // 3. 开始录音
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf, 16000 * 2)
            val ar = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                status = "麦克风初始化失败（检查是否接了麦克风）"
                running = false
                return
            }
            record = ar
            ar.startRecording()

            val buf = ShortArray(4000)
            while (!stopRequested) {
                val n = ar.read(buf, 0, buf.size)
                if (n <= 0) continue
                if (rec.acceptWaveForm(buf, n)) {
                    val json = rec.result
                    val text = JSONObject(json).optString("text", "").replace(" ", "")
                    if (text.isNotEmpty()) onFinalText(text)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "voice loop error", t)
            status = "错误：${t.message}"
        } finally {
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            record = null
            try { recognizer?.close() } catch (_: Exception) {}
            recognizer = null
            try { model?.close() } catch (_: Exception) {}
            model = null
            running = false
        }
    }

    /** 把 assets/model-cn 解压到 filesDir/model-cn（已存在则跳过） */
    private fun prepareModel(): File {
        val out = File(filesDir, "model-cn")
        val marker = File(out, ".extracted")
        if (marker.exists()) return out
        status = "首次解压语音模型…"
        out.deleteRecursively()
        copyAssets("model-cn", out)
        marker.writeText("ok")
        return out
    }

    private fun copyAssets(path: String, outDir: File) {
        val list = assets.list(path) ?: return
        outDir.mkdirs()
        for (name in list) {
            val sub = "$path/$name"
            val children = assets.list(sub)
            if (children != null && children.isNotEmpty()) {
                copyAssets(sub, File(outDir, name))
            } else {
                assets.open(sub).use { input ->
                    File(outDir, name).outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }

    private fun onFinalText(text: String) {
        lastHeard = text
        Log.i(TAG, "HEARD: $text")
        val wake = Prefs.wake(this)
        if (!wake) {
            CommandProcessor.handle(this, text)
            return
        }
        val wakes = listOf("你好小车", "你好小助手", "你好语音助手", "小车小车", "你好车机")
        val hit = wakes.firstOrNull { text.contains(it) }
        if (hit != null) {
            awakeUntil = SystemClock.elapsedRealtime() + 8000
            beep()
            val rest = text.substringAfter(hit).trim()
            if (rest.length >= 2) {
                awakeUntil = 0
                CommandProcessor.handle(this, rest)
            }
            return
        }
        if (SystemClock.elapsedRealtime() < awakeUntil) {
            awakeUntil = 0
            CommandProcessor.handle(this, text)
        } else {
            Log.d(TAG, "ignored (no wake word): $text")
        }
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            Thread.sleep(150)
            tg.release()
        } catch (_: Exception) {}
    }
}
