package com.example.voiceassistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.io.RandomAccessFile

/**
 * 前台常驻服务：麦克风采集 → sherpa-onnx 流式中文识别 → 指令解析执行
 *
 * v3.0 相比 v2.1 的三处关键改动：
 * 1. Vosk small(0.22) → sherpa-onnx streaming zipformer CTC int8 中文模型（流式逐字出结果）。
 * 2. 指令不再等 endpoint 静音切分，partial 文本命中关键词即执行（连续 2 块确认）。
 * 3. 提示音期间不喂音频给解码器 + 120ms 尾音保护，取代固定 900ms 抑制窗口。
 * v3.1-npu：识别后端换成 RKNN（板载 NPU），模型为 rk3568 预转换
 * streaming-zipformer-small-bilingual-zh-en transducer，librknnrt.so 随 APK 打包。
 * 仍然保持 48kHz tinycap 采集 + App 内 3:1 降采样，避免 rk809 声卡时钟冲突。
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
        // 供 adb 注入识别文本，端到端自测状态机（不依赖麦克风）
        @Volatile var injectedText: String? = null
        @Volatile var injectedPartial: String? = null
        fun inject(t: String) { injectedText = t }
        fun injectPartial(t: String) { injectedPartial = t }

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
    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    @Volatile private var awakeUntil = 0L
    // 提示音播完后的短尾音保护（比旧的固定 900ms 抑制精确得多）
    @Volatile private var tailGuardUntil = 0L
    // 当前这句是否已处理唤醒 / 已执行指令，避免 endpoint 重复动作
    private var wakeConsumed = false
    private var cmdConsumed = false
    private var lastPartial = ""
    private var cmdHits = 0
    private var decodeCount = 0
    private var decodeCostMs = 0L
    private var feedSamples = 0L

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
            status = "加载 sherpa-onnx 模型…"
            val tInit = SystemClock.elapsedRealtime()
            val cfg = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    // RKNN 只支持 zipformer transducer / CTC；这里用 rk3568 预转换的
                    // streaming zipformer small 中英双语 transducer，三个 .rknn 跑在 NPU 上。
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(modelDir, "encoder.rknn").absolutePath,
                        decoder = File(modelDir, "decoder.rknn").absolutePath,
                        joiner = File(modelDir, "joiner.rknn").absolutePath,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    // RKNN 下 numThreads=1 对应 RKNN_NPU_CORE_AUTO
                    numThreads = 1,
                    provider = "rknn",
                    modelType = "zipformer",
                    debug = false,
                ),
                // 断句只作兜底；短指令靠 partial 立即命中，不等静音
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 1.6f, 0.0f),
                    rule2 = EndpointRule(true, 0.8f, 0.0f),
                    rule3 = EndpointRule(false, 0.0f, 12.0f),
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search",
                maxActivePaths = 4,
            )
            val rec = OnlineRecognizer(assetManager = null, config = cfg)
            recognizer = rec
            val st = rec.createStream()
            stream = st
            Log.i(TAG, "ASR_INIT sherpa-onnx rknn zipformer-small-bilingual in ${SystemClock.elapsedRealtime() - tInit}ms")
            status = "正在聆听…"

            // 3. 开始录音
            // 这块 RK3568 车机的 Android audio policy 把 AudioSource.MIC 路由到
            // AUDIO_DEVICE_NONE，AudioRecord 只能读到静音；底层 tinycap（ALSA 直通）
            // 能正常录到主麦。更关键的是 rk809 录音与播放共用 I2S 时钟：16kHz 录音
            // 会把播放能力锁死到 16kHz，而厂商 HAL 固定用 48kHz 打开播放，导致
            // pcm_open 失败、HDMI 句柄泄漏、所有声音消失。故录音统一 48kHz。
            val captureRate = 48000
            val asrRate = 16000
            val wavFile = File(filesDir, "mic_capture.wav")
            val wavPath = wavFile.absolutePath
            Su.run("rm -f $wavPath; touch $wavPath; chmod 666 $wavPath")
            val capCmd = "tinycap $wavPath -D 0 -d 0 -c 2 -r $captureRate -b 16"
            capProcess = Su.start(capCmd)
            Log.i(TAG, "tinycap started: $capCmd proc=$capProcess")

            var waited = 0
            while (wavFile.length() < 44 && waited < 5000 && !stopRequested) {
                Thread.sleep(50); waited += 50
            }
            if (wavFile.length() < 44) {
                status = "录音启动失败（tinycap 未生成文件）"
                running = false
                return
            }

            val raf = RandomAccessFile(wavFile, "r")
            var readPos = 44L
            // 3072 字节 = 256 个 48kHz 立体声帧 = 16ms 音频 → 256 帧 16kHz 单声道
            val pcmBuf = ByteArray(3072)
            val monoBuf = ShortArray(260)
            val fbuf = FloatArray(260)
            var dbgFrames = 0
            var dbgEnergy = 0.0
            try {
                while (!stopRequested) {
                    // adb 注入文本：走与真实识别完全相同的状态机，便于自测
                    injectedText?.let {
                        injectedText = null
                        wakeConsumed = false
                        cmdConsumed = false
                        cmdHits = 0
                        Log.i(TAG, "INJECT: $it")
                        onRecognizedText(normalize(it), final = true)
                    }
                    // 模拟一次流式 partial 文本，验证唤醒/指令的即时判定分支
                    injectedPartial?.let {
                        injectedPartial = null
                        Log.i(TAG, "INJECT_PARTIAL: $it")
                        onStreamText(normalize(it))
                    }

                    val speaking = VoiceFeedback.isSpeaking()
                    if (speaking || SystemClock.elapsedRealtime() < tailGuardUntil) {
                        // 提示音期间把文件读指针推进但不喂解码器，避免自录回声；
                        // 播完后再留 120ms 尾音保护
                        if (speaking) tailGuardUntil = SystemClock.elapsedRealtime() + 120
                        drain(raf, readPos)?.let { readPos = it }
                        Thread.sleep(5)
                        continue
                    }

                    val avail = raf.length() - readPos
                    if (avail < 12) { Thread.sleep(5); continue }
                    raf.seek(readPos)
                    var toRead = minOf(pcmBuf.size.toLong(), avail).toInt()
                    toRead = toRead / 12 * 12 // 按 3 个立体声帧对齐，保证 3:1 无余数
                    if (toRead <= 0) { Thread.sleep(5); continue }
                    val got = raf.read(pcmBuf, 0, toRead)
                    if (got <= 0) { Thread.sleep(5); continue }
                    readPos += got

                    // 48kHz 立体声 → 16kHz 单声道：双声道平均 + 每 3 帧平均（简易抗混叠）
                    val frames = got / 4
                    var outFrames = 0
                    var f = 0
                    while (f + 2 < frames && outFrames < monoBuf.size) {
                        var sum = 0
                        for (k in 0..2) {
                            val b = (f + k) * 4
                            val l = ((pcmBuf[b].toInt() and 0xff) or ((pcmBuf[b + 1].toInt()) shl 8)).toShort().toInt()
                            val r = ((pcmBuf[b + 2].toInt() and 0xff) or ((pcmBuf[b + 3].toInt()) shl 8)).toShort().toInt()
                            sum += (l + r) / 2
                        }
                        monoBuf[outFrames] = (sum / 3).toShort()
                        fbuf[outFrames] = monoBuf[outFrames] / 32768.0f
                        outFrames++
                        f += 3
                    }
                    if (outFrames <= 0) continue

                    var e = 0.0
                    for (i in 0 until outFrames) { val v = monoBuf[i].toDouble(); e += v * v }
                    dbgEnergy += e
                    dbgFrames += outFrames
                    if (dbgFrames >= asrRate) {
                        val rms = kotlin.math.sqrt(dbgEnergy / dbgFrames)
                        Log.d(TAG, "AUDIO_RMS=${rms.toInt()} frames=$dbgFrames")
                        dbgFrames = 0; dbgEnergy = 0.0
                    }

                    st.acceptWaveform(fbuf.copyOf(outFrames), asrRate)
                    feedSamples += outFrames
                    val t0 = SystemClock.elapsedRealtime()
                    while (rec.isReady(st)) rec.decode(st)
                    decodeCostMs += SystemClock.elapsedRealtime() - t0
                    decodeCount++

                    val text = normalize(rec.getResult(st).text)
                    if (text != lastPartial) {
                        lastPartial = text
                        if (text.isNotEmpty()) Log.d(TAG, "PARTIAL: $text")
                    }
                    onStreamText(text)

                    if (rec.isEndpoint(st)) {
                        val finalText = normalize(rec.getResult(st).text)
                        if (finalText.isNotEmpty() && !cmdConsumed && !wakeConsumed) {
                            Log.i(TAG, "ENDPOINT: $finalText")
                            onRecognizedText(finalText, final = true)
                        }
                        resetStream()
                    }

                    if (decodeCount >= 100) {
                        val audioMs = feedSamples * 1000.0 / asrRate
                        val rtf = decodeCostMs / audioMs
                        Log.i(TAG, String.format("ASR_PERF decode=%.1fms/block rtf=%.3f", decodeCostMs / 100.0, rtf))
                        decodeCount = 0; decodeCostMs = 0L; feedSamples = 0L
                    }
                }
            } finally {
                try { raf.close() } catch (_: Exception) {}
            }
        } catch (t: Throwable) {
            Log.e(TAG, "voice loop error", t)
            status = "错误：${t.message}"
        } finally {
            try { capProcess?.destroy() } catch (_: Exception) {}
            capProcess = null
            Su.run("pkill tinycap")
            try { stream?.release() } catch (_: Exception) {}
            stream = null
            try { recognizer?.release() } catch (_: Exception) {}
            recognizer = null
            running = false
        }
    }

    /** 开新的一句话：清空解码器状态与本句标志 */
    private fun resetStream() {
        try { stream?.let { recognizer?.reset(it) } } catch (_: Exception) {}
        lastPartial = ""
        wakeConsumed = false
        cmdConsumed = false
        cmdHits = 0
    }

    /** 丢弃一段录音数据，返回新的读位置（提示音期间用） */
    private fun drain(raf: RandomAccessFile, pos: Long): Long? {
        val avail = raf.length() - pos
        if (avail < 12) return null
        val skip = minOf(avail, 8192L)
        raf.seek(pos)
        val buf = ByteArray(skip.toInt())
        val got = raf.read(buf)
        return if (got > 0) pos + got else null
    }

    /** 把 assets/asr-model 解压到 filesDir/asr-model（已存在则跳过） */
    private fun prepareModel(): File {
        val out = File(filesDir, "asr-model")
        val marker = File(out, ".extracted")
        if (marker.exists() && File(out, "encoder.rknn").length() > 100000) return out
        status = "首次解压语音模型…"
        out.deleteRecursively()
        copyAssets("asr-model", out)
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

    /** 规范化识别文本：去掉空格、常见标点 */
    private fun normalize(s: String): String =
        s.replace(" ", "").replace("，", "").replace("。", "")
            .replace("、", "").replace("？", "").replace("！", "").trim()

    /** 流式文本即时判定：唤醒词/指令关键词一出现就动作，不等 endpoint */
    private fun onStreamText(text: String) {
        if (text.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val wake = Prefs.wake(this)
        if (wake && now >= awakeUntil) {
            if (isWakeLike(text)) {
                val rest = stripWake(text)
                // 连读「你好贝贝音量加大」：同一句唤醒+指令，直接执行
                if (rest.length >= 2 && CommandProcessor.hasCommand(rest)) {
                    awakeUntil = 0
                    cmdConsumed = true
                    dispatchWithFeedback(rest)
                } else {
                    awakeUntil = now + 8000
                    wakeConsumed = true
                    sayWake()
                    Log.i(TAG, "T_WAKE partial='$text'")
                }
                cmdHits = 0
                return
            }
            cmdHits = 0
            return
        }
        // 唤醒窗口中（或免唤醒模式）：命中指令关键词，连续 2 块确认后立刻执行
        if (CommandProcessor.hasCommand(text)) {
            cmdHits++
            if (cmdHits >= 2 && !cmdConsumed) {
                cmdConsumed = true
                awakeUntil = 0
                Log.i(TAG, "T_CMD partial='$text' hits=$cmdHits")
                dispatchWithFeedback(text)
                cmdHits = 0
            }
        } else {
            cmdHits = 0
        }
    }

    /** endpoint 最终文本兜底 / adb 注入文本入口 */
    private fun onRecognizedText(text: String, final: Boolean) {
        if (text.isEmpty()) return
        lastHeard = text
        Log.i(TAG, "HEARD${if (final) "(final)" else ""}: $text")
        val wake = Prefs.wake(this)
        if (!wake) {
            cmdConsumed = true
            dispatchWithFeedback(text)
            return
        }
        if (isWakeLike(text)) {
            val toDispatch = stripWake(text)
            if (toDispatch.length >= 2 && CommandProcessor.hasCommand(toDispatch)) {
                awakeUntil = 0
                cmdConsumed = true
                dispatchWithFeedback(toDispatch)
                return
            }
            awakeUntil = SystemClock.elapsedRealtime() + 8000
            wakeConsumed = true
            sayWake()
            Log.i(TAG, "T_WAKE final='$text'")
            return
        }
        if (SystemClock.elapsedRealtime() < awakeUntil) {
            awakeUntil = 0
            cmdConsumed = true
            Log.i(TAG, "T_CMD final='$text'")
            dispatchWithFeedback(text)
        } else {
            Log.d(TAG, "ignored (no wake word): $text")
        }
    }

    /** 执行指令；执行成功播“好耶”，播放期间不喂音频避免自录误触发 */
    private fun dispatchWithFeedback(text: String) {
        val result = CommandProcessor.handle(this, text)
        if (result.isNotEmpty()) {
            sayOk()
        }
    }

    /** 是否唤醒词（精确谐音表 + 短句宽松开头） */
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
        val wakeHeads = listOf("你好", "您好", "贝贝", "卑微", "北北", "小车", "嗨")
        val head = wakeHeads.firstOrNull { compact.startsWith(it) }
        return if (head != null) compact.substring(head.length).trim() else compact
    }

    private fun sayWake() {
        tailGuardUntil = SystemClock.elapsedRealtime() + 120
        VoiceFeedback.sayWake(this)
        // 唤醒词本身的音频不再参与后续指令识别，新句子可立即流式命中指令
        resetStream()
    }

    private fun sayOk() {
        tailGuardUntil = SystemClock.elapsedRealtime() + 120
        VoiceFeedback.sayOk(this)
        resetStream()
    }
}
