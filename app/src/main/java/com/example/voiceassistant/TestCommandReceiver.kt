package com.example.voiceassistant

import android.content.Context
import android.content.Intent

/**
 * 测试入口：adb shell am broadcast -a com.example.voiceassistant.TEST_CMD --es text "导航到天安门"
 * 不依赖麦克风，直接验证指令解析与执行。
 */
class TestCommandReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text") ?: return
        // 测试语音反馈：--es text "__wake__" 播“干啥”，"__ok__" 播“好耶”
        when (text) {
            "__wake__" -> { VoiceFeedback.sayWake(context.applicationContext); return }
            "__ok__" -> { VoiceFeedback.sayOk(context.applicationContext); return }
        }
        Thread { CommandProcessor.handle(context.applicationContext, text) }.start()
    }
}
