package com.example.jarvis

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.*
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class JarvisService : Service(), TextToSpeech.OnInitListener {

    companion object { @Volatile var running = false }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var web: WebView? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var alive = false
    private var lastRms = 0L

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
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            tts = TextToSpeech(this, this)
            addOverlay()
            listenLoop()
        }
        return START_STICKY
    }

    private fun addOverlay() {
        val w = WebView(applicationContext).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "Android")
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
        wm.addView(w, lp)
        web = w
    }

    private fun js(code: String) = main.post { web?.evaluateJavascript(code, null) }

    private fun listenLoop(delay: Long = 0) {
        if (!alive) return
        main.postDelayed({
            if (!alive) return@postDelayed
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { r ->
                r.setRecognitionListener(listener)
                r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                })
            }
        }, delay)
    }

    private val listener = object : RecognitionListener {
        private fun text(b: Bundle?) =
            b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
        override fun onPartialResults(b: Bundle?) {
            val t = text(b); if (t.isNotEmpty()) js("JarvisCore.onSpeech(${JSONObject.quote(t)},false)")
        }
        override fun onResults(b: Bundle?) {
            val t = text(b); if (t.isNotEmpty()) js("JarvisCore.onSpeech(${JSONObject.quote(t)},true)")
            listenLoop(150)
        }
        override fun onError(e: Int) =
            listenLoop(if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200 else 250)
        override fun onRmsChanged(v: Float) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRms > 60) { lastRms = now; js("JarvisCore.onRms($v)") }
        }
        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(t: Int, b: Bundle?) {}
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts?.language = Locale("ru", "RU")
        tts?.setPitch(0.8f)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { js("JarvisCore.onTtsDone($id)") }
            @Deprecated("") override fun onError(id: String?) { js("JarvisCore.onTtsDone($id)") }
        })
        ttsReady = true
    }

    inner class Bridge {
        @JavascriptInterface fun speak(text: String, id: Int) {
            main.post {
                if (!ttsReady) js("JarvisCore.onTtsDone($id)")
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
        recognizer?.destroy()
        tts?.shutdown()
        web?.let { wm.removeView(it); it.destroy() }
        super.onDestroy()
    }
}
