package com.example.jarvis

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.IOException
import java.util.Locale

class JarvisService : Service(), TextToSpeech.OnInitListener {

    companion object {
        @Volatile var running = false
        @Volatile var debug = "запуск…"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var web: WebView? = null
    private var overlayReady = false
    private var model: Model? = null
    private var speech: SpeechService? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var alive = false
    private var lastPartial = ""

    private fun dbg(s: String) {
        debug = "оверлей: ${if (overlayReady) "ок" else "НЕ загружен"} · $s"
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("jarvis", "Джарвис", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "jarvis")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Джарвис слушает")
            .setContentText("Скажите «Джарвис»")
            .setContentIntent(open).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

        if (!alive) {
            alive = true; running = true
            dbg("запускаюсь…")
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            tts = TextToSpeech(this, this)
            main.postDelayed({
                if (alive) { addOverlay(); loadModel() }
            }, 400)
        }
        return START_STICKY
    }

    /* ---------- Оверлей ---------- */
    private fun addOverlay() {
        val w = WebView(applicationContext).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "Android")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) { overlayReady = true }
            }
            visibility = View.INVISIBLE
            loadUrl("file:///android_asset/jarvis.html?mode=overlay")
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        try {
            wm.addView(w, lp)
            w.onResume()
            w.resumeTimers()
            web = w
        } catch (e: Exception) {
            dbg("ОШИБКА оверлея: ${e.message}")
        }
    }

    private fun js(code: String) = main.post { web?.evaluateJavascript(code, null) }

    /* ---------- Офлайн-распознавание Vosk ---------- */
    private fun loadModel() {
        dbg("распаковываю голосовую модель (первый раз до минуты)…")
        StorageService.unpack(this, "model", "model",
            { m: Model ->
                model = m
                if (alive) startVosk()
            },
            { e: IOException -> dbg("ОШИБКА модели: ${e.message}") }
        )
    }

    private fun startVosk() {
        if (!alive) return
        try {
            speech?.stop()
            speech?.shutdown()
            val rec = Recognizer(model, 16000.0f)
            speech = SpeechService(rec, 16000.0f)
            speech?.startListening(listener)
            dbg("микрофон включён, говорите")
        } catch (e: Exception) {
            dbg("ОШИБКА микрофона: ${e.message}")
            main.postDelayed({ startVosk() }, 3000)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            val t = try { JSONObject(hypothesis ?: "").optString("partial") } catch (e: Exception) { "" }
            if (t.isNotEmpty() && t != lastPartial) {
                lastPartial = t
                dbg("слышу: $t")
                js("window.JarvisCore&&JarvisCore.onSpeech(${JSONObject.quote(t)},false)")
            }
        }

        override fun onResult(hypothesis: String?) {
            lastPartial = ""
            val t = try { JSONObject(hypothesis ?: "").optString("text") } catch (e: Exception) { "" }
            if (t.isNotEmpty()) {
                dbg("итог: $t")
                js("window.JarvisCore&&JarvisCore.onSpeech(${JSONObject.quote(t)},true)")
            }
        }

        override fun onFinalResult(hypothesis: String?) {}

        override fun onError(exception: Exception?) {
            dbg("ОШИБКА: ${exception?.message}")
            main.postDelayed({ startVosk() }, 3000)
        }

        override fun onTimeout() {}
    }

    /* ---------- Голос ---------- */
    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts?.language = Locale("ru", "RU")
        tts?.setPitch(0.8f)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { js("window.JarvisCore&&JarvisCore.onTtsDone($id)") }
            @Deprecated("") override fun onError(id: String?) { js("window.JarvisCore&&JarvisCore.onTtsDone($id)") }
        })
        ttsReady = true
    }

    /* ---------- Мост JS → Android ---------- */
    inner class Bridge {
        @JavascriptInterface fun setActive(v: Boolean) {
            main.post { web?.visibility = if (v) View.VISIBLE else View.INVISIBLE }
        }

        @JavascriptInterface fun speak(text: String, id: Int) {
            main.post {
                if (!ttsReady) js("window.JarvisCore&&JarvisCore.onTtsDone($id)")
                else tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id.toString())
            }
        }

        @JavascriptInterface fun openUrl(url: String) {
            launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }

        @JavascriptInterface fun openApp(query: String, pkgsJson: String): Boolean {
            val pm = packageManager
            val arr = JSONArray(pkgsJson)
            for (i in 0 until arr.length()) {
                val li = pm.getLaunchIntentForPackage(arr.getString(i))
                if (li != null) return launch(li)
            }
            val q = query.lowercase().trim()
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val best = pm.queryIntentActivities(launcher, 0)
                .map { it to it.loadLabel(pm).toString().lowercase() }
                .filter { (_, l) -> l == q || l.contains(q) || (l.length > 2 && q.contains(l)) }
                .minByOrNull { (_, l) -> if (l == q) 0 else if (l.startsWith(q)) 1 else 2 }
                ?: return false
            val ai = best.first.activityInfo
            return launch(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(ai.packageName, ai.name))
        }
    }

    private fun launch(i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(i); true
    } catch (e: Exception) { false }

    override fun onDestroy() {
        alive = false; running = false
        main.removeCallbacksAndMessages(null)
        try { speech?.stop(); speech?.shutdown() } catch (_: Exception) {}
        try { model?.close() } catch (_: Exception) {}
        tts?.shutdown()
        web?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
            it.destroy()
        }
        super.onDestroy()
    }
}
