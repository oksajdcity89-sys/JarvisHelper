package com.example.jarvis

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.IOException
import java.util.Locale

/** Открывает установленное приложение: сначала по списку пакетов, потом по названию. */
fun launchApp(ctx: Context, query: String, pkgsJson: String): Boolean {
    val pm = ctx.packageManager

    fun go(pkg: String): Boolean {
        val i = pm.getLaunchIntentForPackage(pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(i)
            true
        } catch (e: Exception) {
            false
        }
    }

    try {
        val arr = JSONArray(pkgsJson)
        for (n in 0 until arr.length()) {
            if (go(arr.getString(n))) return true
        }
    } catch (e: Exception) {
    }

    val q = query.lowercase().trim()
    if (q.length >= 2) {
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        for (ri in pm.queryIntentActivities(main, 0)) {
            val label = ri.loadLabel(pm).toString().lowercase()
            if (label.contains(q) && go(ri.activityInfo.packageName)) return true
        }
    }
    return false
}

class JarvisService : Service(), RecognitionListener {

    companion object {
        @Volatile var running: Boolean = false
        @Volatile var debug: String = ""
    }

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var web: WebView? = null
    private var model: Model? = null
    private var speech: SpeechService? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            startFg()
        } catch (e: Exception) {
            debug = "ОШИБКА службы: ${e.message}"
            stopSelf()
            return
        }
        running = true
        debug = "запускаюсь…"
        createOverlay()
        initTts()
        loadModel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    private fun startFg() {
        val chId = "jarvis"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(chId, "Jarvis", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, chId)
            .setContentTitle("Jarvis слушает")
            .setContentText("Скажите «Джарвис»")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createOverlay() {
        try {
            val manager = getSystemService(WINDOW_SERVICE) as WindowManager
            wm = manager
            val w = WebView(this)
            w.setBackgroundColor(Color.TRANSPARENT)
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.mediaPlaybackRequiresUserGesture = false
            w.webChromeClient = WebChromeClient()
            w.addJavascriptInterface(Bridge(), "Android")
            w.visibility = View.INVISIBLE

            val h = (380 * resources.displayMetrics.density).toInt()
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            manager.addView(w, lp)
            web = w
            w.loadUrl("file:///android_asset/jarvis.html?mode=overlay")
        } catch (e: Exception) {
            debug = "оверлей: НЕ загружен (${e.message})"
        }
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val t = tts
                if (t != null) {
                    t.language = Locale("ru", "RU")
                    t.setPitch(0.8f)
                    t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            ttsDone(utteranceId ?: "")
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            ttsDone(utteranceId ?: "")
                        }
                    })
                    ttsReady = true
                }
            }
        }
    }

    private fun loadModel() {
        debug = "распаковываю голосовую модель…"
        StorageService.unpack(
            this, "model", "model",
            { m: Model ->
                model = m
                main.post { startListening() }
            },
            { e: IOException ->
                debug = "ОШИБКА модели: ${e.message}"
            }
        )
    }

    private fun startListening() {
        try {
            val m = model ?: return
            val rec = Recognizer(m, 16000.0f)
            val s = SpeechService(rec, 16000.0f)
            speech = s
            s.startListening(this)
            debug = "слушаю… скажите «Джарвис»"
        } catch (e: Exception) {
            debug = "ОШИБКА микрофона: ${e.message}"
        }
    }

    private fun parse(h: String?, key: String): String {
        return try {
            JSONObject(h ?: "{}").optString(key, "")
        } catch (e: Exception) {
            ""
        }
    }

    private fun push(text: String, fin: Boolean) {
        if (text.isEmpty() && !fin) return
        if (text.isNotEmpty()) debug = "слышу: $text"
        val js = "if(window.JarvisCore){JarvisCore.onSpeech(" +
            JSONObject.quote(text) + "," + fin + ");}"
        main.post { web?.evaluateJavascript(js, null) }
    }

    override fun onPartialResult(hypothesis: String?) {
        push(parse(hypothesis, "partial"), false)
    }

    override fun onResult(hypothesis: String?) {
        push(parse(hypothesis, "text"), true)
    }

    override fun onFinalResult(hypothesis: String?) {
        push(parse(hypothesis, "text"), true)
    }

    override fun onError(exception: Exception?) {
        debug = "ОШИБКА: ${exception?.message}"
    }

    override fun onTimeout() {}

    private fun doSpeak(text: String, id: String) {
        val t = tts
        if (t == null || !ttsReady) {
            ttsDone(id)
            return
        }
        speech?.setPause(true)
        val r = t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (r != TextToSpeech.SUCCESS) ttsDone(id)
    }

    private fun ttsDone(id: String) {
        main.post {
            speech?.setPause(false)
            web?.evaluateJavascript(
                "if(window.JarvisCore){JarvisCore.onTtsDone(" + JSONObject.quote(id) + ");}",
                null
            )
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun setActive(on: Boolean) {
            main.post { web?.visibility = if (on) View.VISIBLE else View.INVISIBLE }
        }

        @JavascriptInterface
        fun speak(text: String, id: String) {
            main.post { doSpeak(text, id) }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            try {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            } catch (e: Exception) {
            }
        }

        @JavascriptInterface
        fun openApp(query: String, pkgsJson: String): Boolean {
            return launchApp(this@JarvisService, query, pkgsJson)
        }
    }

    override fun onDestroy() {
        running = false
        debug = ""
        try { speech?.stop(); speech?.shutdown() } catch (e: Exception) {}
        try { model?.close() } catch (e: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (e: Exception) {}
        try {
            val w = web
            if (w != null) {
                wm?.removeView(w)
                w.destroy()
            }
        } catch (e: Exception) {}
        web = null
        super.onDestroy()
    }
}
