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
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.sqrt

/**
 * 前台常驻服务：麦克风采集 → sherpa-onnx 流式中文识别 → 指令解析执行
 *
 * v3.2 相比 v3.0 的三处改动：
 * 1. P0：mic_capture.wav 增加 24MB 文件轮转，防止常驻 tinycap 无限追加撑爆 /data。
 * 2. P1：启动时只读打印 tinymix 采集通路快照；每秒打印 L/R 声道 RMS 便于确认主麦与校准增益。
 * 3. P2：新增 sherpa-onnx 中文 KWS（wenetspeech-3.3M int8）专管唤醒词「你好贝贝」「小科小科」，
 *    isWakeLike 谐音表退为 KWS 加载失败 / endpoint 兜底；指令识别仍由原流式 ASR 负责。
 * 仍然保持 48kHz tinycap 采集 + App 内 3:1 降采样，避免 rk809 声卡时钟冲突。
 */
class VoiceService : Service() {

    companion object {
        private const val TAG = "VoiceAssistant"
        private const val CHANNEL_ID = "va_service"
        private const val NOTI_ID = 3001
        private const val CAPTURE_RATE = 48000
        private const val ASR_RATE = 16000
        // P0：单个 mic_capture.wav 上限 24MB（约 125 秒，48k*2ch*16bit=192KB/s）
        private const val CAP_ROTATE_BYTES = 24L * 1024 * 1024
        // KWS 失效时的 ASR 唤醒兜底词表（含用户新增的「小科小科」）
        private val WAKE_WORDS = listOf(
            "你好贝贝", "小科小科", "您好卑微", "你好卑微", "您好贝贝", "你好北北",
            "您好北北", "贝贝贝贝", "卑微卑微", "你好小车", "你好车机", "你好碑林"
        )
        private val WAKE_HEADS = listOf("你好", "您好", "贝贝", "卑微", "北北", "小车", "小科", "嗨")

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
    private var spotter: KeywordSpotter? = null
    private var kwsStream: OnlineStream? = null
    @Volatile private var kwsReady = false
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
        kwsReady = false
        try { kwsStream?.release() } catch (_: Exception) {}
        kwsStream = null
        try { spotter?.release() } catch (_: Exception) {}
        spotter = null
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

            // 1. 打开 codec 麦克风通路（P1：只读快照，不擅自改动增益/ALC）
            Su.run("tinymix 'Capture MIC Path' ${Prefs.micPath(this)}")
            val mixSnapshot = Su.capture("tinymix | grep -i -E 'capture|mic|alc|volume'")
            if (mixSnapshot.isNotEmpty()) Log.i(TAG, "TINYMIX_CAPTURE:\n$mixSnapshot")
            status = "准备模型…"

            // 2. 准备模型（首次从 assets 解压到 filesDir）
            val modelDir = prepareModel("asr-model")
            status = "加载 sherpa-onnx 模型…"
            val tInit = SystemClock.elapsedRealtime()
            val cfg = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = ASR_RATE, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    zipformer2Ctc = OnlineZipformer2CtcModelConfig(
                        model = File(modelDir, "model.int8.onnx").absolutePath
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    numThreads = 2,
                    provider = "cpu",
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
            Log.i(TAG, "ASR_INIT sherpa-onnx zipformer-ctc-int8 in ${SystemClock.elapsedRealtime() - tInit}ms")

            // 2b. P2：中文 KWS 专管唤醒词（你好贝贝 / 小科小科）；失败则退回 isWakeLike 兜底
            val tKws = SystemClock.elapsedRealtime()
            try {
                val kwsDir = prepareModel("kws-model")
                val kwsCfg = KeywordSpotterConfig(
                    featConfig = FeatureConfig(sampleRate = ASR_RATE, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = File(kwsDir, "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                            decoder = File(kwsDir, "decoder-epoch-12-avg-2-chunk-16-left-64.onnx").absolutePath,
                            joiner = File(kwsDir, "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx").absolutePath,
                        ),
                        tokens = File(kwsDir, "tokens.txt").absolutePath,
                        numThreads = 1,
                        provider = "cpu",
                        modelType = "zipformer2",
                    ),
                    keywordsFile = File(kwsDir, "keywords.txt").absolutePath,
                    keywordsScore = 1.5f,
                    keywordsThreshold = 0.25f,
                    numTrailingBlanks = 2,
                )
                val sp = KeywordSpotter(config = kwsCfg)
                spotter = sp
                kwsStream = sp.createStream()
                kwsReady = true
                Log.i(TAG, "KWS_INIT wenetspeech-3.3M-int8 ok in ${SystemClock.elapsedRealtime() - tKws}ms")
            } catch (t: Throwable) {
                kwsReady = false
                Log.w(TAG, "KWS_INIT failed, fallback to ASR isWakeLike", t)
            }

            status = "正在聆听…"

            // 3. 开始录音
            // 这块 RK3568 车机的 Android audio policy 把 AudioSource.MIC 路由到
            // AUDIO_DEVICE_NONE，AudioRecord 只能读到静音；底层 tinycap（ALSA 直通）
            // 能正常录到主麦。更关键的是 rk809 录音与播放共用 I2S 时钟：16kHz 录音
            // 会把播放能力锁死到 16kHz，而厂商 HAL 固定用 48kHz 打开播放，导致
            // pcm_open 失败、HDMI 句柄泄漏、所有声音消失。故录音统一 48kHz。
            val capturer = Capturer()
            capturer.start()

            // 3072 字节 = 256 个 48kHz 立体声帧 = 16ms 音频 → 256 帧 16kHz 单声道
            val pcmBuf = ByteArray(3072)
            val monoBuf = ShortArray(260)
            val fbuf = FloatArray(260)
            var dbgFrames = 0
            var dbgEnergy = 0.0
            var dbgEnergyL = 0.0
            var dbgEnergyR = 0.0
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
                        capturer.drain()
                        Thread.sleep(5)
                        continue
                    }

                    val got = capturer.read(pcmBuf, pcmBuf.size)
                    if (got <= 0) { Thread.sleep(5); continue }

                    // 48kHz 立体声 → 16kHz 单声道：双声道平均 + 每 3 帧平均（简易抗混叠）
                    val frames = got / 4
                    var outFrames = 0
                    var f = 0
                    while (f + 2 < frames && outFrames < monoBuf.size) {
                        var sum = 0
                        var midL = 0
                        var midR = 0
                        for (k in 0..2) {
                            val b = (f + k) * 4
                            val l = ((pcmBuf[b].toInt() and 0xff) or ((pcmBuf[b + 1].toInt()) shl 8)).toShort().toInt()
                            val r = ((pcmBuf[b + 2].toInt() and 0xff) or ((pcmBuf[b + 3].toInt()) shl 8)).toShort().toInt()
                            sum += (l + r) / 2
                            if (k == 1) { midL = l; midR = r }
                        }
                        // P1：分声道能量，用于确认哪一路接主麦、校准采集增益
                        dbgEnergyL += midL.toDouble() * midL
                        dbgEnergyR += midR.toDouble() * midR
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
                    if (dbgFrames >= ASR_RATE) {
                        val rms = sqrt(dbgEnergy / dbgFrames)
                        val rmsL = sqrt(dbgEnergyL / dbgFrames)
                        val rmsR = sqrt(dbgEnergyR / dbgFrames)
                        Log.d(TAG, "AUDIO_RMS=${rms.toInt()} L=${rmsL.toInt()} R=${rmsR.toInt()} frames=$dbgFrames")
                        dbgFrames = 0; dbgEnergy = 0.0; dbgEnergyL = 0.0; dbgEnergyR = 0.0
                    }

                    // P2：同一份 16kHz 单声道 PCM 同时喂给 KWS（只负责唤醒词）
                    if (kwsReady && Prefs.wake(this)) {
                        val sp = spotter
                        val ks = kwsStream
                        if (sp != null && ks != null) {
                            try {
                                ks.acceptWaveform(fbuf.copyOf(outFrames), ASR_RATE)
                                while (sp.isReady(ks)) {
                                    sp.decode(ks)
                                    val kw = sp.getResult(ks).keyword
                                    if (kw.isNotEmpty()) {
                                        sp.reset(ks)
                                        Log.i(TAG, "KWS_WAKE keyword='$kw'")
                                        onKwsWake()
                                    }
                                }
                            } catch (t: Throwable) {
                                Log.w(TAG, "KWS decode error, fallback to ASR wake", t)
                                kwsReady = false
                            }
                        }
                    }

                    st.acceptWaveform(fbuf.copyOf(outFrames), ASR_RATE)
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
                        val audioMs = feedSamples * 1000.0 / ASR_RATE
                        val rtf = decodeCostMs / audioMs
                        Log.i(TAG, String.format("ASR_PERF decode=%.1fms/block rtf=%.3f", decodeCostMs / 100.0, rtf))
                        decodeCount = 0; decodeCostMs = 0L; feedSamples = 0L
                    }
                }
            } finally {
                capturer.close()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "voice loop error", t)
            status = "错误：${t.message}"
        } finally {
            kwsReady = false
            try { capProcess?.destroy() } catch (_: Exception) {}
            capProcess = null
            Su.run("pkill tinycap")
            try { kwsStream?.release() } catch (_: Exception) {}
            kwsStream = null
            try { spotter?.release() } catch (_: Exception) {}
            spotter = null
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

    /** P2：KWS 命中唤醒词后的统一入口 */
    private fun onKwsWake() {
        val now = SystemClock.elapsedRealtime()
        if (now < awakeUntil) return
        awakeUntil = now + 8000
        wakeConsumed = true
        cmdHits = 0
        sayWake()
        Log.i(TAG, "T_WAKE kws")
    }

    /**
     * P0：常驻 tinycap 采集器 + WAV 文件轮转。
     * 单个文件上限 CAP_ROTATE_BYTES（24MB ≈ 125 秒），读满即停旧进程、删旧文件、起新进程，
     * 读指针回到 44；切换瞬间丢约 100~300ms 音频，不影响识别链路，也不会再撑爆 /data。
     */
    private inner class Capturer {
        private var file: File? = null
        private var raf: RandomAccessFile? = null
        private var pos = 44L

        fun start() {
            Su.run("rm -f ${filesDir}/mic_capture.wav")
            rotate()
        }

        private fun rotate() {
            Su.run("pkill tinycap")
            try { capProcess?.destroy() } catch (_: Exception) {}
            capProcess = null
            try { raf?.close() } catch (_: Exception) {}
            raf = null
            file?.delete()
            val f = File(filesDir, "mic_capture.wav")
            Su.run("rm -f ${f.absolutePath}; touch ${f.absolutePath}; chmod 666 ${f.absolutePath}")
            val cmd = "tinycap ${f.absolutePath} -D 0 -d 0 -c 2 -r $CAPTURE_RATE -b 16"
            capProcess = Su.start(cmd)
            var waited = 0
            while (f.length() < 44 && waited < 5000 && !stopRequested) {
                Thread.sleep(50); waited += 50
            }
            if (f.length() < 44) throw IllegalStateException("tinycap 未生成 WAV 头")
            file = f
            raf = RandomAccessFile(f, "r")
            pos = 44L
            Log.i(TAG, "CAP_ROTATE $cmd")
        }

        /** 按 12 字节（3 个立体声帧）对齐读取，跨轮转自动切文件 */
        fun read(buf: ByteArray, maxBytes: Int): Int {
            val cur = raf ?: return 0
            // 只有文件本身写满上限才轮转；数据暂时没到只是等 tinycap 写入，不能杀进程
            if (pos >= CAP_ROTATE_BYTES || cur.length() >= CAP_ROTATE_BYTES) {
                rotate()
                return 0
            }
            val avail = cur.length() - pos
            if (avail < 12) return 0
            var toRead = minOf(maxBytes.toLong(), avail, CAP_ROTATE_BYTES - pos).toInt()
            toRead = toRead / 12 * 12
            if (toRead <= 0) return 0
            cur.seek(pos)
            val got = cur.read(buf, 0, toRead)
            if (got > 0) pos += got
            return got
        }

        /** 提示音期间丢弃音频，同样受轮转上限约束 */
        fun drain() {
            val cur = raf ?: return
            if (pos >= CAP_ROTATE_BYTES || cur.length() >= CAP_ROTATE_BYTES) { rotate(); return }
            val avail = cur.length() - pos
            if (avail < 12) return
            val skip = minOf(avail, 8192L, CAP_ROTATE_BYTES - pos).toInt()
            cur.seek(pos)
            val buf = ByteArray(skip)
            val got = cur.read(buf)
            if (got > 0) pos += got
        }

        fun close() {
            try { raf?.close() } catch (_: Exception) {}
            raf = null
            file?.delete()
            file = null
        }
    }

    /** 把 assets/<dir> 解压到 filesDir/<dir>（已存在则跳过） */
    private fun prepareModel(dirName: String): File {
        val out = File(filesDir, dirName)
        val marker = File(out, ".extracted")
        if (marker.exists() && out.listFiles()?.any { it.length() > 100000 } == true) return out
        status = "首次解压语音模型…"
        out.deleteRecursively()
        copyAssets(dirName, out)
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
        // P2：KWS 可用时唤醒完全由 KWS 负责，partial 不再走谐音表
        if (wake && !kwsReady && now >= awakeUntil) {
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
                    Log.i(TAG, "T_WAKE asr-fallback partial='$text'")
                }
                cmdHits = 0
                return
            }
            cmdHits = 0
            return
        }
        // 唤醒窗口中（或免唤醒模式）：命中指令关键词，连续 2 块确认后立刻执行
        // v3.2.2：hasCommand 只是粗筛，若 dispatch 实际无可执行动作（如截断前缀「播放音」），
        // 不能消耗唤醒窗口，否则紧随其后的完整指令「播放音乐」会被吞掉
        if (CommandProcessor.hasCommand(text)) {
            cmdHits++
            if (cmdHits >= 2 && !cmdConsumed) {
                cmdConsumed = true
                val executed = dispatchWithFeedback(text, keepWindowOnMiss = true)
                if (executed) {
                    awakeUntil = 0
                    Log.i(TAG, "T_CMD partial='$text' hits=$cmdHits")
                    cmdHits = 0
                } else {
                    cmdHits = 1
                    Log.d(TAG, "T_CMD partial='$text' not executable, keep wake window")
                }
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
    private fun dispatchWithFeedback(text: String, keepWindowOnMiss: Boolean = false): Boolean {
        val result = CommandProcessor.handle(this, text)
        if (result.isNotEmpty()) {
            sayOk()
            return true
        }
        if (keepWindowOnMiss) {
            // 截断前缀未命中任何真实动作：恢复唤醒窗口，等待后续完整 partial
            cmdConsumed = false
            awakeUntil = SystemClock.elapsedRealtime() + 8000
        }
        return false
    }

    /** 是否唤醒词（KWS 失效 / endpoint 兜底用；精确谐音表 + 短句宽松开头） */
    private fun isWakeLike(compact: String): Boolean {
        if (compact.isEmpty()) return false
        return WAKE_WORDS.any { compact.contains(it) } ||
               (compact.length <= 8 && WAKE_HEADS.any { compact.startsWith(it) })
    }

    /** 从句子里去掉唤醒词前缀，剩下指令部分 */
    private fun stripWake(compact: String): String {
        val hit = WAKE_WORDS.firstOrNull { compact.contains(it) }
        if (hit != null) return compact.substringAfter(hit).trim()
        val head = WAKE_HEADS.firstOrNull { compact.startsWith(it) }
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
