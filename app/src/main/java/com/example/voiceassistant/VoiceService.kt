package com.example.voiceassistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
import java.io.RandomAccessFile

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
    private var capProcess: Process? = null
    private var record: AudioRecord? = null
    private var recognizer: Recognizer? = null
    private var model: Model? = null
    @Volatile private var awakeUntil = 0L
    // 播放提示音期间抑制识别，避免把“干啥/好耶”自己录进去误触发指令
    @Volatile private var suppressUntil = 0L
    // partial 实时识别已触发过唤醒，避免 final 结果重复播“干啥”
    @Volatile private var wakeAlertedForPartial = false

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
            .setContentText("说“你好贝贝”，听到“干啥”后说指令（导航/下一首/音量…）")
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
        // 唤醒可能阻塞在 read() 的线程，并停止 tinycap
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
        try { capProcess?.destroy() } catch (_: Exception) {}
        capProcess = null
        Su.run("pkill tinycap")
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
            // 关键：这块 RK3568 车机的 Android audio policy 把 AudioSource.MIC 路由到
            // AUDIO_DEVICE_NONE，AudioRecord 只能读到静音（RMS≈11）；而底层 tinycap
            // （ALSA 直通）能正常录到主麦（RMS≈541）。因此改用 root 启动 tinycap 写
            // WAV 文件，App 读取新增 PCM 数据送 Vosk。
            // 更关键：rk809 的录音和播放共用同一个 I2S 时钟。若 tinycap 以 16kHz 录音，
            // 会把 card0 的播放能力锁死到 16kHz，而厂商音频 HAL 固定用 48kHz 打开播放，
            // 于是 pcm_open(PCM_CARD) 报 "cannot set hw params: Invalid argument"，
            // 接着 HDMI 句柄泄漏、HAL 反复重试，飞牛音乐和提示音全部无声。
            // 因此录音统一 48kHz（与 HAL 播放一致），App 内 3:1 降采样到 Vosk 的 16kHz。
            val captureRate = 48000
            val asrRate = 16000
            val wavFile = File(filesDir, "mic_capture.wav")
            val wavPath = wavFile.absolutePath
            // tinycap 以 root 创建的文件默认 600，App 读不了；先用 root 预创建并 chmod 666
            Su.run("rm -f $wavPath; touch $wavPath; chmod 666 $wavPath")
            val capCmd = "tinycap $wavPath -D 0 -d 0 -c 2 -r $captureRate -b 16"
            capProcess = Su.start(capCmd)
            Log.i(TAG, "tinycap started: $capCmd proc=$capProcess")

            // 等 WAV 头（44 字节）写入
            var waited = 0
            while (wavFile.length() < 44 && waited < 5000 && !stopRequested) {
                Thread.sleep(100); waited += 100
            }
            if (wavFile.length() < 44) {
                status = "录音启动失败（tinycap 未生成文件）"
                running = false
                return
            }
            status = "正在聆听…"

            val raf = RandomAccessFile(wavFile, "r")
            var readPos = 44L // 跳过 WAV 头
            val pcmBuf = ByteArray(8192)              // 48kHz 立体声交错，16bit
            val monoBuf = ShortArray(pcmBuf.size / 12 + 4) // 3:1 降采样后 16kHz 单声道
            var dbgFrames = 0
            var dbgEnergy = 0.0
            try {
                while (!stopRequested) {
                    val avail = raf.length() - readPos
                    if (avail < 12) { Thread.sleep(20); continue }
                    raf.seek(readPos)
                    var toRead = minOf(pcmBuf.size.toLong(), avail).toInt()
                    toRead = toRead / 12 * 12 // 按 3 个立体声帧(12字节)对齐，保证 3:1 无余数
                    if (toRead <= 0) { Thread.sleep(20); continue }
                    val got = raf.read(pcmBuf, 0, toRead)
                    if (got <= 0) { Thread.sleep(20); continue }
                    readPos += got
                    // 48kHz 立体声 → 16kHz 单声道：双声道取平均 + 每 3 帧取平均（简易抗混叠）
                    val frames = got / 4
                    var outFrames = 0
                    var f = 0
                    while (f + 2 < frames) {
                        var sum = 0
                        for (k in 0..2) {
                            val b = (f + k) * 4
                            val l = ((pcmBuf[b].toInt() and 0xff) or ((pcmBuf[b + 1].toInt()) shl 8)).toShort().toInt()
                            val r = ((pcmBuf[b + 2].toInt() and 0xff) or ((pcmBuf[b + 3].toInt()) shl 8)).toShort().toInt()
                            sum += (l + r) / 2
                        }
                        monoBuf[outFrames++] = (sum / 3).toShort()
                        f += 3
                    }
                    // 每秒打印一次 RMS，便于判断咪头是否有声音进来
                    var e = 0.0
                    for (i in 0 until outFrames) { val v = monoBuf[i].toDouble(); e += v * v }
                    dbgEnergy += e
                    dbgFrames += outFrames
                    if (dbgFrames >= asrRate) {
                        val rms = kotlin.math.sqrt(dbgEnergy / dbgFrames)
                        Log.d(TAG, "AUDIO_RMS=${rms.toInt()} frames=$dbgFrames")
                        dbgFrames = 0; dbgEnergy = 0.0
                    }
                    // 实时部分识别：唤醒词一说出口就立即响应，不用等静音切分（大幅降低延迟）
                    if (Prefs.wake(this) && SystemClock.elapsedRealtime() >= suppressUntil
                        && SystemClock.elapsedRealtime() >= awakeUntil) {
                        val partial = try {
                            JSONObject(rec.partialResult).optString("partial", "").replace(" ", "")
                        } catch (_: Exception) { "" }
                        if (isWakeLike(partial)) {
                            wakeAlertedForPartial = true
                            awakeUntil = SystemClock.elapsedRealtime() + 8000
                            sayWake()
                            Log.i(TAG, "WAKE(partial) '$partial' -> 立即播干啥")
                        }
                    }
                    if (outFrames > 0 && rec.acceptWaveForm(monoBuf, outFrames)) {
                        val json = rec.result
                        val text = JSONObject(json).optString("text", "").replace(" ", "")
                        if (text.isNotEmpty()) onFinalText(text)
                    }
                }
            } finally {
                try { raf.close() } catch (_: Exception) {}
            }
        } catch (t: Throwable) {
            Log.e(TAG, "voice loop error", t)
            status = "错误：${t.message}"
        } finally {
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            record = null
            // 停止 tinycap 录音进程
            try { capProcess?.destroy() } catch (_: Exception) {}
            capProcess = null
            Su.run("pkill tinycap")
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
        // 播放“干啥/好耶”期间，tinycap 会把提示音自己录进去，这段识别结果丢弃
        if (SystemClock.elapsedRealtime() < suppressUntil) {
            Log.d(TAG, "ignored (prompt playing): $text")
            return
        }
        lastHeard = text
        Log.i(TAG, "HEARD: $text")
        val wake = Prefs.wake(this)
        if (!wake) {
            // 免唤醒模式：直接执行，执行成功也播“好耶”
            dispatchWithFeedback(text)
            return
        }
        val compact = text.replace(" ", "")
        if (isWakeLike(compact)) {
            Log.i(TAG, "WAKE(final) text='$text' partialAlerted=$wakeAlertedForPartial")
            val toDispatch = stripWake(compact)
            // 连读：同一句里唤醒词后面还带了指令，直接执行（兼容老习惯）
            if (toDispatch.length >= 2 && CommandProcessor.hasCommand(toDispatch)) {
                awakeUntil = 0
                wakeAlertedForPartial = false
                dispatchWithFeedback(toDispatch)
                return
            }
            // partial 已经播过“干啥”了，final 就不再重复播，只重置标志
            if (wakeAlertedForPartial) {
                wakeAlertedForPartial = false
                awakeUntil = SystemClock.elapsedRealtime() + 8000
                return
            }
            // 纯唤醒：播“干啥”，进入等待指令窗口，本句不执行任何指令
            awakeUntil = SystemClock.elapsedRealtime() + 8000
            sayWake()
            return
        }
        // 等待指令窗口内：把整句当指令执行
        if (SystemClock.elapsedRealtime() < awakeUntil) {
            awakeUntil = 0
            dispatchWithFeedback(text)
        } else {
            Log.d(TAG, "ignored (no wake word): $text")
        }
    }

    /** 执行指令；执行成功播“好耶”，播放期间抑制识别避免自录误触发 */
    private fun dispatchWithFeedback(text: String) {
        val result = CommandProcessor.handle(this, text)
        if (result.isNotEmpty()) {
            sayOk()
        }
    }

    /** 是否唤醒词（精确谐音表 + 短句宽松开头），供 partial 实时识别与 final 共用 */
    private fun isWakeLike(compact: String): Boolean {
        if (compact.isEmpty()) return false
        val wakes = listOf(
            "你好贝贝", "您好卑微", "你好卑微", "您好贝贝", "你好北北",
            "您好北北", "贝贝贝贝", "卑微卑微", "你好小车", "你好车机", "你好碑林"
        )
        val wakeHeads = listOf("你好", "您好", "贝贝", "卑微", "北北", "小车", "嗨")
        return wakes.any { compact.contains(it) } ||
               (compact.length <= 8 && wakeHeads.any { compact.startsWith(it) })
    }

    /** 从句子里去掉唤醒词前缀，剩下指令部分 */
    private fun stripWake(compact: String): String {
        val wakes = listOf(
            "你好贝贝", "您好卑微", "你好卑微", "您好贝贝", "你好北北",
            "您好北北", "贝贝贝贝", "卑微卑微", "你好小车", "你好车机", "你好碑林"
        )
        val hit = wakes.firstOrNull { compact.contains(it) }
        if (hit != null) return compact.substringAfter(hit).trim()
        // loose 命中：去掉开头的“你好/您好/贝贝…”两个字
        val wakeHeads = listOf("你好", "您好", "贝贝", "卑微", "北北", "小车", "嗨")
        val head = wakeHeads.firstOrNull { compact.startsWith(it) }
        return if (head != null) compact.substring(head.length).trim() else compact
    }

    private fun sayWake() {
        suppressUntil = SystemClock.elapsedRealtime() + 900
        VoiceFeedback.sayWake(this)
    }

    private fun sayOk() {
        suppressUntil = SystemClock.elapsedRealtime() + 900
        VoiceFeedback.sayOk(this)
    }
}
