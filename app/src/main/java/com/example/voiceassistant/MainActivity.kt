package com.example.voiceassistant

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvLast: TextView
    private lateinit var cbWake: CheckBox
    private lateinit var cbBoot: CheckBox
    private lateinit var btnToggle: Button
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_status)
        tvLast = findViewById(R.id.tv_last)
        cbWake = findViewById(R.id.cb_wake)
        cbBoot = findViewById(R.id.cb_boot)
        btnToggle = findViewById(R.id.btn_toggle)

        cbWake.isChecked = Prefs.wake(this)
        cbBoot.isChecked = Prefs.autostart(this)

        cbWake.setOnCheckedChangeListener { _, v -> Prefs.setWake(this, v) }
        cbBoot.setOnCheckedChangeListener { _, v -> Prefs.setAutostart(this, v) }

        btnToggle.setOnClickListener {
            if (VoiceService.running) {
                VoiceService.stop(this)
            } else {
                requestPermissionsIfNeeded()
                VoiceService.start(this)
            }
        }

        requestPermissionsIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresh)
    }

    private fun updateUi() {
        tvStatus.text = "服务状态：${if (VoiceService.running) "运行中" else "未运行"}（${VoiceService.status}）"
        tvLast.text = "最近识别：${VoiceService.lastHeard.ifEmpty { "无" }}\n最近动作：${VoiceService.lastResult.ifEmpty { "无" }}"
        btnToggle.text = if (VoiceService.running) "停止语音服务" else "启动语音服务"
    }

    private fun requestPermissionsIfNeeded() {
        val need = mutableListOf<String>()
        val reqs = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) reqs.add(Manifest.permission.POST_NOTIFICATIONS)
        for (p in reqs) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) need.add(p)
        }
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, need.toTypedArray(), 100)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val denied = permissions.indices.filter { grantResults.getOrNull(it) != PackageManager.PERMISSION_GRANTED }
        if (denied.isNotEmpty()) {
            val names = denied.map { permissions[it].substringAfterLast('.') }
            Toast.makeText(this, "未授权：${names.joinToString()}", Toast.LENGTH_LONG).show()
        }
    }
}
