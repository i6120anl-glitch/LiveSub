package com.example.livesub

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var keyInput: EditText
    private val reqProjection = 100
    private val reqPerms = 101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "英语视频实时字幕"
            textSize = 22f
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = "\nDeepgram API Key（console.deepgram.com 免费注册获取）"
            textSize = 13f
        })

        keyInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("key", ""))
        }
        root.addView(keyInput)

        root.addView(Button(this).apply {
            text = "开始字幕"
            setOnClickListener { startCapture() }
        })

        root.addView(Button(this).apply {
            text = "停止字幕"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction("STOP"))
            }
        })

        root.addView(TextView(this).apply {
            text = "\n使用方法：先在这里点「开始字幕」，授权后切到 YouTube 等视频 App 播放英语视频，" +
                "屏幕底部会出现中文字幕（上）和英文原文（下）。"
            textSize = 13f
        })

        setContentView(root)
    }

private fun startCapture() {
        val key = keyInput.text.toString().trim()
        if (key.isEmpty()) {
            Toast.makeText(this, "请先填写 API Key", Toast.LENGTH_SHORT).show()
            return
        }
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putString("key", key).apply()

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请开启「显示在其他应用上层」权限，然后返回再点一次", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }

        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)

        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), reqPerms)
        } else {
            askProjection()
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == reqPerms) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                askProjection()
            } else {
                Toast.makeText(this, "需要录音权限才能抓取视频声音", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun askProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), reqProjection)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqProjection) {
            if (resultCode == RESULT_OK && data != null) {
                val key = keyInput.text.toString().trim()
                val i = Intent(this, CaptureService::class.java)
                    .putExtra("resultCode", resultCode)
                    .putExtra("data", data)
                    .putExtra("key", key)
                startForegroundService(i)
                Toast.makeText(this, "已开启，去播放视频吧", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "你取消了授权", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
