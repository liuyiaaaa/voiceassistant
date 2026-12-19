package com.example.voiceassistant

import android.os.Build
import android.util.Log
import java.util.concurrent.TimeUnit

/** 通过 su 执行 root 命令（板子为 userdebug，echo 'cmd' | su 可用） */
object Su {
    private const val TAG = "VoiceAssistant"

    fun run(cmd: String) {
        try {
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            val w = p.outputStream.bufferedWriter()
            w.write(cmd)
            w.write("\n")
            w.write("exit\n")
            w.flush()
            w.close()
            if (Build.VERSION.SDK_INT >= 26) {
                p.waitFor(4, TimeUnit.SECONDS)
            } else {
                p.waitFor()
            }
        } catch (e: Exception) {
            Log.w(TAG, "su run fail: $cmd", e)
        }
    }
}
