package com.anass.voiture360

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.WebView
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var web: WebView

    // Reçoit l'état de la voiture : adb shell am broadcast -a com.passatcc.CAN --ez door_fl true
    private val receiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(c: Context, i: Intent) {
            val b = i.extras ?: return
            val o = JSONObject()
            for (k in b.keySet()) {
                when (val v = b.get(k)) {
                    is Boolean -> o.put(k, v)
                    is Int -> o.put(k, v != 0)
                    is String -> o.put(k, v == "1" || v.equals("true", true))
                }
            }
            web.post { web.evaluateJavascript("window.setState($o)", null) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.allowFileAccess = true
        web.setBackgroundColor(0xFF0B0E13.toInt())
        web.loadUrl("file:///android_asset/index.html")
        setContentView(web)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        val f = IntentFilter("com.passatcc.CAN")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
        else registerReceiver(receiver, f)
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { /* launcher : on ne quitte pas */ }
}
