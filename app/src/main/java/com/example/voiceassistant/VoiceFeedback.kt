package com.example.voiceassistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.util.Log

/**
 * 语音提示音：唤醒后播“干啥”，指令执行后播“好耶”。
 * 车机没有系统中文 TTS 引擎，这里用预打包的 mp3（app/src/main/res/raw），
 * 任何设备都能播放，不依赖网络和系统语音包。
 */
object VoiceFeedback {
    private const val TAG = "VoiceAssistant"
    @Volatile private var current: MediaPlayer? = null

    @Volatile private var lastStartAt = 0L

    fun sayWake(ctx: Context) = play(ctx, R.raw.gansha, "干啥")

    fun sayOk(ctx: Context) = play(ctx, R.raw.haoye, "好耶")

    /** 提示音是否正在播放：识别循环据此丢弃这段音频，避免把"干啥/好耶"自己识别成指令。
     *  比固定 900ms 抑制精确得多，播完即可立刻继续听指令。 */
    fun isSpeaking(): Boolean = try { current?.isPlaying == true } catch (_: Exception) { false }

    /** 距上一次提示音开始的毫秒数，用于播完后的短尾音保护 */
    fun sinceLastStartMs(): Long = System.currentTimeMillis() - lastStartAt

    private fun play(ctx: Context, resId: Int, label: String) {
        try {
            // 上一条还在播就先停掉，避免“干啥”“好耶”叠在一起
            current?.let { old ->
                try { if (old.isPlaying) old.stop() } catch (_: Exception) {}
                try { old.release() } catch (_: Exception) {}
            }
            val mp = MediaPlayer.create(ctx.applicationContext, resId) ?: run {
                Log.w(TAG, "VoiceFeedback: create failed for $label")
                return
            }
            current = mp
            lastStartAt = System.currentTimeMillis()
            if (Build.VERSION.SDK_INT >= 21) {
                // 关键：必须用 USAGE_MEDIA + CONTENT_TYPE_MUSIC，与飞牛音乐同走 STREAM_MUSIC。
                // 之前用 USAGE_ASSISTANCE_SONIFICATION + FLAG_AUDIBILITY_ENFORCED 时，
                // RK3568 的 audio policy 会把 Playback Path 切成 OFF，导致播完提示音后
                // 所有声音（含音乐）全部消失。改成 MEDIA 后播放/暂停都不会切通路。
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
            }
            mp.setVolume(1f, 1f)
            mp.setOnCompletionListener {
                try { it.release() } catch (_: Exception) {}
                if (current === it) current = null
            }
            mp.start()
            Log.i(TAG, "VoiceFeedback: play $label")
        } catch (t: Throwable) {
            Log.w(TAG, "VoiceFeedback: play $label error", t)
        }
    }
}
