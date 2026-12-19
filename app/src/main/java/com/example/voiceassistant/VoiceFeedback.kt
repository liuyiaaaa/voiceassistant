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

    fun sayWake(ctx: Context) = play(ctx, R.raw.gansha, "干啥")

    fun sayOk(ctx: Context) = play(ctx, R.raw.haoye, "好耶")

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
            if (Build.VERSION.SDK_INT >= 21) {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setFlags(AudioAttributes.FLAG_AUDIBILITY_ENFORCED)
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
