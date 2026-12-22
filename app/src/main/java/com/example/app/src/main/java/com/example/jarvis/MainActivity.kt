package com.example.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var pendingStart = false

    private val poll = object : Runnable {
        override fun run() {
            pushState()
            handler.postDelayed(this, 700)
        }
    }

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotif() =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasOverlay() = Settings.canDrawOverlays(this)

    private fun askBasicPermissions() {
        val need = ArrayList<String>()
        if (!hasMic()) need.add(Manifest.permission.RECORD_AUDIO)
        if (!hasNotif()) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, need.toTypedArray(), 100)
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
        }
    }

    private fun stateJson(): JSONObject {
        val o = JSONObject()
        o.put("mic", hasMic())
        o.put("overlay", hasOverlay())
        o.put("notif", hasNotif())
        o.put("service", JarvisService.running)
        return o
    }

    private fun pushState() {
        val json = stateJson().toString()
        val dbg = JSONObject.quote(JarvisService.debug)
        val js = "try{if(window.onNativeState){window.onNativeState($json);}" +
            "var s=document.getElementById('stateText');" +
            "if(s&&$dbg!==''){s.textContent=$dbg;}}catch(e){}"
        web.evaluateJavascript(js, null)
    }

    private fun launchService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, JarvisService::class.java))
        } catch (e: Exception) {
        }
    }

    private fun resumePending() {
        if (pendingStart && hasMic() && hasOverlay()) {
            pendingStart = false
            launchService()
        }
    }

    private fun startJarvis() {
        pendingStart = true
        if (!hasMic() || !hasNotif()) {
            askBasicPermissions()
            return
        }
        if (!hasOverlay()) {
            openOverlaySettings()
            return
        }
        resumePending()
    }

    private fun stopJarvis() {
        pendingStart = false
        stopService(Intent(this, JarvisService::class.java))
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/jarvis.html")

        askBasicPermissions()
    }

    override fun onResume() {
        super.onResume()
        resumePending()
        handler.post(poll)
    }

    override fun onPause() {
        handler.removeCallbacks(poll)
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (pendingStart) {
            if (hasMic() && !hasOverlay()) openOverlaySettings() else resumePending()
        }
        pushState()
    }

    inner class Bridge {
        @JavascriptInterface
        fun setEnabled(on: Boolean) {
            runOnUiThread { if (on) startJarvis() else stopJarvis() }
        }

        @JavascriptInterface
        fun getState(): String = stateJson().toString()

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
            return launchApp(this@MainActivity, query, pkgsJson)
        }
    }
}
