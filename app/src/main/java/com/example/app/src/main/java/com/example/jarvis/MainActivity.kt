package com.example.jarvis

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private var pendingEnable = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { if (has(Manifest.permission.RECORD_AUDIO)) startFlow() else pushState() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "Android")
            loadUrl("file:///android_asset/jarvis.html")
        }
        setContentView(web)
    }

    override fun onResume() {
        super.onResume()
        if (pendingEnable && Settings.canDrawOverlays(this)) startFlow() else pushState()
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun startFlow() {
        pendingEnable = true
        val need = mutableListOf<String>()
        if (!has(Manifest.permission.RECORD_AUDIO)) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isNotEmpty()) { permLauncher.launch(need.toTypedArray()); return }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разрешите «Поверх других окон» для Джарвиса", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        pendingEnable = false
        // Микрофонный foreground-сервис можно стартовать только пока приложение на экране
        ContextCompat.startForegroundService(this, Intent(this, JarvisService::class.java))
        web.postDelayed({ pushState() }, 600)
    }

    private fun stateJson(): String = JSONObject().apply {
        put("running", JarvisService.running)
        put("mic", has(Manifest.permission.RECORD_AUDIO))
        put("overlay", Settings.canDrawOverlays(this@MainActivity))
        put("notif", Build.VERSION.SDK_INT < 33 || has(Manifest.permission.POST_NOTIFICATIONS))
    }.toString()

    private fun pushState() =
        web.evaluateJavascript("window.onNativeState&&onNativeState(${stateJson()})", null)

    inner class Bridge {
        @JavascriptInterface fun setEnabled(on: Boolean) = runOnUiThread {
            if (on) startFlow() else {
                pendingEnable = false
                stopService(Intent(this@MainActivity, JarvisService::class.java))
                web.postDelayed({ pushState() }, 300)
            }
        }
        @JavascriptInterface fun getState(): String = stateJson()
    }
}
