package com.example.voiceassistant

import android.content.Context

object Prefs {
    private const val NAME = "va_prefs"
    private fun sp(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun wake(ctx: Context): Boolean = sp(ctx).getBoolean("wake_required", true)
    fun setWake(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("wake_required", v).apply()

    fun autostart(ctx: Context): Boolean = sp(ctx).getBoolean("autostart", true)
    fun setAutostart(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("autostart", v).apply()

    /** tinymix Capture MIC Path 索引：1=Main Mic 2=Hands Free Mic 3=BT Sco Mic */
    fun micPath(ctx: Context): Int = sp(ctx).getInt("mic_path", 1)
    fun setMicPath(ctx: Context, v: Int) = sp(ctx).edit().putInt("mic_path", v).apply()
}
