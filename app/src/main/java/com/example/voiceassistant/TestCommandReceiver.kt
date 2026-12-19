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
        Thread { CommandProcessor.handle(context.applicationContext, text) }.start()
    }
}
