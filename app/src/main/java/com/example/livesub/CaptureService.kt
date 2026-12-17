package com.example.livesub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CaptureService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val translateExec = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var ws: WebSocket? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    private lateinit var wm: WindowManager
    private var overlay: LinearLayout? = null
    private var zhView: TextView? = null
    private var enView: TextView? = null
    private val hideRunnable = Runnable { overlay?.visibility = View.GONE }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        val data = intent?.getParcelableExtra<Intent>("data")
        val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        val key = intent?.getStringExtra("key") ?: ""
        if (data == null || key.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat()
        cleanup()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createOverlay()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(resultCode, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)

        try {
            setupRecorder()
            connect(key)
        } catch (e: Exception) {
            showCaption("⚠ 启动失败：${e.message}", "")
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("live", "实时字幕", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "live")
            .setContentTitle("实时字幕运行中")
            .setContentText("在应用里点「停止字幕」可关闭")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun setupRecorder() {
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(16000)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        record = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(minBuf, 16000))
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
    }

    private fun connect(key: String) {
        val url = "wss://api.deepgram.com/v1/listen?model=nova-2&language=en" +
            "&encoding=linear16&sample_rate=16000&channels=1" +
            "&punctuate=true&smart_format=true&interim_results=true&endpointing=300"
        val req = Request.Builder().url(url).header("Authorization", "Token $key").build()

        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                running = true
                thread = Thread {
                    val rec = record ?: return@Thread
                    val buf = ByteArray(3200) // 约 100 毫秒音频
                    try {
                        rec.startRecording()
                        while (running) {
                            val n = rec.read(buf, 0, buf.size)
                            if (n > 0) webSocket.send(buf.toByteString(0, n))
                        }
                    } catch (_: Exception) {
                    }
                }.also { it.start() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val j = JSONObject(text)
                    val alt = j.optJSONObject("channel")
                        ?.optJSONArray("alternatives")?.optJSONObject(0) ?: return
                    val en = alt.optString("transcript", "")
                    if (en.isEmpty()) return
                    if (j.optBoolean("is_final", false)) {
                        translateExec.execute {
                            val zh = translate(en)
                            handler.post { showCaption(zh, en) }
                        }
                    } else {
                        handler.post { showInterim(en) }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handler.post { showCaption("⚠ 连接失败，请检查网络和 API Key", "") }
            }
        })
    }

    private fun translate(text: String): String {
        return try {
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=zh-CN&dt=t&q=" +
                URLEncoder.encode(text, "UTF-8")
            val body = client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() ?: "" }
            val arr = JSONArray(body).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until arr.length()) sb.append(arr.getJSONArray(i).getString(0))
            sb.toString()
        } catch (e: Exception) {
            "(翻译失败)"
        }
    }

    private fun createOverlay() {
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
            visibility = View.GONE
        }
        zhView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
        }
        enView = TextView(this).apply {
            setTextColor(Color.LTGRAY); textSize = 13f; gravity = Gravity.CENTER
        }
        box.addView(zhView)
        box.addView(enView)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = (60 * d).toInt()
        }
        wm.addView(box, lp)
        overlay = box
    }

    private fun showCaption(zh: String, en: String) {
        zhView?.text = zh
        enView?.text = en
        overlay?.visibility = View.VISIBLE
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, 6000)
    }

    private fun showInterim(en: String) {
        enView?.text = en
        overlay?.visibility = View.VISIBLE
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, 6000)
    }

    private fun cleanup() {
        running = false
        try { ws?.close(1000, null) } catch (_: Exception) {}
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { overlay?.let { wm.removeView(it) } } catch (_: Exception) {}
        ws = null; record = null; projection = null; overlay = null
    }

    override fun onDestroy() {
        cleanup()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
