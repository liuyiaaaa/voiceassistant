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

    /** 执行 root 命令并取回输出（只读诊断用，如 tinymix 查询） */
    fun capture(cmd: String): String {
        return try {
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            val w = p.outputStream.bufferedWriter()
            w.write(cmd)
            w.write("\n")
            w.write("exit\n")
            w.flush()
            w.close()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor(4, TimeUnit.SECONDS)
            out.trim()
        } catch (e: Exception) {
            Log.w(TAG, "su capture fail: $cmd", e)
            ""
        }
    }

    /** 常驻方式启动命令：通过 su 的 stdin 写入命令，不写 exit，保持进程运行。
     *  注意：这块板子的 su 不支持 -c 参数（invalid uid/gid '-c'），必须用 stdin 管道。 */
    fun start(cmd: String): Process? {
        return try {
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            val w = p.outputStream.bufferedWriter()
            w.write(cmd)
            w.write("\n")
            w.flush() // 不关闭、不写 exit，让 tinycap 持续运行
            Log.i(TAG, "su started: $cmd")
            p
        } catch (e: Exception) {
            Log.w(TAG, "su start fail: $cmd", e)
            null
        }
    }
}
