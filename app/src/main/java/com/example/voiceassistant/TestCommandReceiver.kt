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
        // "__asr__<文本>"：把文本当作识别结果注入 VoiceService 状态机，
        // 用于在没有麦克风输入时自测「唤醒→指令」链路与提示音
        if (text.startsWith("__asr__")) {
            VoiceService.inject(text.removePrefix("__asr__"))
            return
        }
        // "__partial__<文本>"：模拟一次流式 partial 结果（连续两次即触发指令）
        if (text.startsWith("__partial__")) {
            VoiceService.injectPartial(text.removePrefix("__partial__"))
            return
        }
        Thread { CommandProcessor.handle(context.applicationContext, text) }.start()
    }
}
