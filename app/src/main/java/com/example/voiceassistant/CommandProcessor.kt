package com.example.voiceassistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.ContactsContract
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * 指令解析与执行。
 * 支持：导航到XX / 下一首 / 上一首 / 暂停 / 播放 / 音量加大 / 音量减小 / 静音 / 最大音量 /
 *      打电话给XX / 拨打10086 / 打开倒车影像 / 关闭倒车影像 / 打开音乐 / 打开地图 / 返回桌面
 */
object CommandProcessor {
    private const val TAG = "VoiceAssistant"
    private const val AMAP_PKG = "com.autonavi.amapauto"
    private const val MUSIC_PKG = "com.trim.music"
    private val main = Handler(Looper.getMainLooper())

    /** 实机日志中反复出现的同音误识别，仅收录已确认的映射 */
    private val HOMOPHONES = listOf(
        "大开" to "打开",
        "打开地补" to "打开地图",
        "一量" to "音量",
        "一二" to "音量",
        "代道" to "导航到",
        "播发" to "播放"
    )

    /** 归一化：去空格 + 同音纠错，hasCommand 与 handle 共用，避免判定与执行不一致 */
    private fun normalize(raw: String): String {
        var t = raw.replace(" ", "").trim()
        for ((wrong, right) in HOMOPHONES) {
            if (t.contains(wrong)) t = t.replace(wrong, right)
        }
        return t
    }

    /** 判断文本里是否含有可执行的指令关键词（用于唤醒后判断是否有指令） */
    fun hasCommand(raw: String): Boolean {
        val t = normalize(raw)
        if (t.isEmpty()) return false
        return containsAny(
            t,
            "倒车", "下一首", "下一曲", "切歌", "换一首", "上一首", "上一曲",
            "暂停", "停止播放", "播放", "静音", "音量", "大声", "小声", "声音大", "声音小", "大点声", "小点声", "加大", "减小", "增大", "缩小",
            "打电话", "拨打", "打给", "呼叫", "回家", "去公司", "回公司",
            "导航", "我要去", "带我去", "打开音乐", "打开地图", "返回桌面", "回桌面", "主界面", "主页"
        )
    }

    /** 返回识别到的动作描述，未识别返回空串 */
    fun handle(ctx: Context, raw: String): String {
        val t = normalize(raw)
        if (t.isEmpty()) return ""
        val app = ctx.applicationContext
        val result = dispatch(app, t)
        if (result.isNotEmpty()) {
            VoiceService.lastResult = result
            Log.i(TAG, "CMD [$t] -> $result")
            toast(app, result)
        }
        return result
    }

    private fun containsAny(s: String, vararg keys: String) = keys.any { s.contains(it) }

    private fun dispatch(ctx: Context, t: String): String {
        // 倒车影像
        if (containsAny(t, "关闭倒车", "退出倒车", "关掉倒车")) {
            Su.run("am broadcast -a com.example.reversecam.REVERSE_OFF")
            return "关闭倒车影像"
        }
        if (containsAny(t, "打开倒车", "倒车影像", "看倒车")) {
            Su.run("am start -n com.example.reversecam/.ReverseActivity")
            return "打开倒车影像"
        }
        // 音乐控制
        if (containsAny(t, "下一首", "下一曲", "切歌", "换一首", "下一首歌")) {
            mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT); return "下一首"
        }
        if (containsAny(t, "上一首", "上一曲")) {
            mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS); return "上一首"
        }
        if (containsAny(t, "暂停", "停止播放")) {
            mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE); return "暂停"
        }
        if (containsAny(t, "继续播放", "继续放") || t == "播放") {
            mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY); return "播放"
        }
        // 音量
        if (t.contains("静音")) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
            return "已静音"
        }
        if (containsAny(t, "最大音量", "音量最大", "音量调到最大")) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), AudioManager.FLAG_SHOW_UI)
            return "音量最大"
        }
        if (containsAny(t, "音量加大", "音量加", "调大音量", "加大音量", "大声点", "声音大", "音量大", "大点声", "加大", "增大", "加音量")
            || (t.contains("音量") && containsAny(t, "大", "加", "高"))) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            return "音量加大"
        }
        if (containsAny(t, "音量减小", "音量减", "调小音量", "减小音量", "小声点", "声音小", "音量小", "小点声", "减小", "缩小", "减音量")
            || (t.contains("音量") && containsAny(t, "小", "减", "低"))) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            return "音量减小"
        }
        // 电话
        if (containsAny(t, "打电话", "拨打", "打给", "呼叫")) {
            return handleCall(ctx, t)
        }
        // 回家 / 去公司（必须放在通用“导航”之前，否则“导航回家”会被当地名去地理编码）
        if (t.contains("回家")) {
            launchUri(ctx, "androidauto://navi2SpecialDest?sourceApplication=voiceassistant&dest=home", AMAP_PKG)
            return "导航回家"
        }
        if (containsAny(t, "去公司", "回公司", "到公司")) {
            launchUri(ctx, "androidauto://navi2SpecialDest?sourceApplication=voiceassistant&dest=crop", AMAP_PKG)
            return "导航去公司"
        }
        // 导航
        if (containsAny(t, "导航", "我要去", "带我去") || t.startsWith("去")) {
            val dest = extractDest(t)
            if (dest.isEmpty()) {
                launchUri(ctx, "androidauto://rootmap?sourceApplication=voiceassistant", AMAP_PKG)
                return "打开地图"
            }
            startNav(ctx, dest)
            return "导航到$dest"
        }
        // 应用
        if (containsAny(t, "打开音乐", "打开飞牛", "播放音乐")) {
            if (launchApp(ctx, MUSIC_PKG)) return "打开音乐" else return "未找到音乐App"
        }
        if (containsAny(t, "打开地图", "打开高德")) {
            launchUri(ctx, "androidauto://rootmap?sourceApplication=voiceassistant", AMAP_PKG)
            return "打开地图"
        }
        if (containsAny(t, "返回桌面", "回到桌面", "回桌面")) {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { ctx.startActivity(i) } catch (_: Exception) {}
            return "返回桌面"
        }
        return ""
    }

    private fun extractDest(t: String): String {
        for (p in listOf("导航到", "导航去", "带我去", "我要去", "导航", "去")) {
            val i = t.indexOf(p)
            if (i >= 0) {
                val rest = t.substring(i + p.length).trim()
                if (rest.isNotEmpty()) return rest
            }
        }
        return ""
    }

    private fun startNav(ctx: Context, dest: String) {
        Thread {
            val r = Geocoder.search(dest)
            main.post {
                if (r != null) {
                    val gcj = Geocoder.wgs84ToGcj02(r.lat, r.lon)
                    val enc = Uri.encode(dest)
                    val uri = "androidauto://navi?sourceApplication=voiceassistant&poiname=$enc" +
                            "&lat=${gcj[0]}&lon=${gcj[1]}&dev=0&style=2"
                    if (launchUri(ctx, uri, AMAP_PKG)) {
                        toast(ctx, "开始导航：$dest")
                    } else {
                        toast(ctx, "高德打开失败")
                    }
                } else {
                    val enc = Uri.encode(dest)
                    val uri = "androidauto://keywordNavi?sourceApplication=voiceassistant&keywords=$enc&style=2"
                    launchUri(ctx, uri, AMAP_PKG)
                    toast(ctx, "未找到坐标，已打开搜索")
                }
            }
        }.start()
    }

    private fun launchUri(ctx: Context, uri: String, pkg: String): Boolean {
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchUri fail: $uri", e)
            false
        }
    }

    private fun launchApp(ctx: Context, pkg: String): Boolean {
        return try {
            val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchApp fail: $pkg", e)
            false
        }
    }

    private fun mediaKey(ctx: Context, keyCode: Int) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        } catch (e: Exception) {
            Log.w(TAG, "mediaKey fail", e)
        }
    }

    private fun handleCall(ctx: Context, t: String): String {
        var target = t
        for (k in listOf("打电话给", "打电话", "拨打", "打给", "呼叫")) target = target.replace(k, "")
        target = target.trim()
        if (target.isEmpty()) return "请说联系人姓名或号码"

        val digits = target.filter { it.isDigit() || it == '+' }
        if (digits.length >= 3 && digits.length == target.length) {
            callNumber(ctx, digits, digits)
            return "拨打 $digits"
        }
        val contact = findContact(ctx, target)
        if (contact != null) {
            callNumber(ctx, contact.first, contact.second)
            return "拨打 ${contact.second}"
        }
        return "未找到联系人：$target"
    }

    private fun findContact(ctx: Context, name: String): Pair<String, String>? {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        var cursor: android.database.Cursor? = null
        try {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            )
            val sel = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?"
            cursor = ctx.contentResolver.query(uri, proj, sel, arrayOf("%$name%"), null)
            if (cursor != null && cursor.moveToFirst()) {
                val number = cursor.getString(0) ?: return null
                val display = cursor.getString(1) ?: name
                return Pair(number, display)
            }
        } catch (e: Exception) {
            Log.w(TAG, "findContact fail", e)
        } finally {
            cursor?.close()
        }
        return null
    }

    private fun callNumber(ctx: Context, number: String, label: String) {
        try {
            val canCall = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
            val action = if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
            val i = Intent(action, Uri.parse("tel:" + Uri.encode(number))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        } catch (e: Exception) {
            Log.w(TAG, "call fail", e)
            toast(ctx, "无法拨号：${e.message}")
        }
    }

    private fun toast(ctx: Context, msg: String) {
        main.post {
            try {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }
}
