package com.anass.voiture360

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MainActivity : Activity() {
    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var lastTrack = ""
    private lateinit var can: SyuCan

    // ---------- Diagnostic : combien de fois l'appli a redémarré, et quels changements de config elle a absorbés ----------
    private fun bump(key: String, info: String) {
        val p = getSharedPreferences("diag", MODE_PRIVATE)
        val t = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.FRANCE).format(java.util.Date())
        p.edit().putInt(key, p.getInt(key, 0) + 1).putString(key + "_t", "$t $info".trim()).apply()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        bump("conf", if (night) "(mode nuit)" else "(mode jour)")
    }

    // ---------- CAN : adb shell am broadcast -a com.passatcc.CAN --ez door_fl true --ei speed 87 ----------
    private val receiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(c: Context, i: Intent) {
            val b = i.extras ?: return
            val o = JSONObject()
            for (k in b.keySet()) {
                when (val v = b.get(k)) {
                    is Boolean -> o.put(k, v)
                    is Int -> o.put(k, v)
                    is Long -> o.put(k, v)
                    is Float -> o.put(k, v.toDouble())
                    is Double -> o.put(k, v)
                    is String -> o.put(k, v)
                }
            }
            web.post { web.evaluateJavascript("window.setState($o)", null) }
        }
    }

    // ---------- GPS : vitesse de secours ----------
    private val locListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val kmh = if (l.hasSpeed()) l.speed * 3.6 else -1.0
            val br = if (l.hasBearing()) l.bearing.toDouble() else -1.0
            web.post { web.evaluateJavascript("window.setPos(${l.latitude},${l.longitude},$kmh,$br)", null) }
        }
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    private fun startLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, 2000L, 5f, locListener, Looper.getMainLooper())
            }
        } catch (e: SecurityException) { }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        startLocation()
    }

    // ---------- Musique en cours (lecture + commandes) ----------
    private fun hasMediaAccess(): Boolean {
        val s = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return s.contains(packageName)
    }

    private fun controller(): MediaController? {
        if (!hasMediaAccess()) return null
        return try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = msm.getActiveSessions(ComponentName(this, MediaListener::class.java))
            list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        } catch (e: Exception) { null }
    }

    private fun bmp64(b: Bitmap): String {
        val s = Bitmap.createScaledBitmap(b, 120, 120, true)
        val o = ByteArrayOutputStream()
        s.compress(Bitmap.CompressFormat.JPEG, 80, o)
        return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
    }

    private val mediaPoll = object : Runnable {
        override fun run() {
            val o = JSONObject()
            val access = hasMediaAccess()
            o.put("a", access)
            val c = controller()
            if (c != null) {
                val md = c.metadata
                val ps = c.playbackState
                val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
                val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
                val playing = ps?.state == PlaybackState.STATE_PLAYING
                var pos = ps?.position ?: 0L
                if (ps != null && playing) pos += ((SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
                o.put("t", title); o.put("r", artist); o.put("p", playing)
                o.put("pos", pos); o.put("dur", md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
                val key = "$title|$artist"
                if (key != lastTrack) {
                    lastTrack = key
                    val bmp = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                    o.put("i", if (bmp != null) bmp64(bmp) else "")
                }
            }
            web.evaluateJavascript("window.setMedia($o)", null)
            handler.postDelayed(this, 1000)
        }
    }

    // ---------- Fonctions appelées depuis la page : Android.launch("com.waze") etc. ----------
    inner class Bridge {
        private fun start(i: Intent) {
            runOnUiThread {
                try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i) } catch (e: Exception) { }
            }
        }

        @JavascriptInterface
        fun launch(pkg: String): Boolean {
            val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
            start(i); return true
        }

        @JavascriptInterface fun url(u: String) { start(Intent(Intent.ACTION_VIEW, Uri.parse(u))) }
        @JavascriptInterface fun dial() { start(Intent(Intent.ACTION_DIAL)) }
        @JavascriptInterface fun settings() { start(Intent(Settings.ACTION_SETTINGS)) }
        @JavascriptInterface fun sound() { start(Intent(Settings.ACTION_SOUND_SETTINGS)) }
        @JavascriptInterface fun music() { start(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)) }
        @JavascriptInterface
        fun canMap(json: String) {
            try {
                val o = JSONObject(json)
                val m = HashMap<String, Triple<String, Double, Boolean>>()
                for (key in o.keys()) {
                    val e = o.getJSONObject(key)
                    m[key] = Triple(e.getString("f"), e.optDouble("d", 1.0), e.optInt("inv", 0) == 1)
                }
                can.map = m
            } catch (e: Exception) { }
        }

        @JavascriptInterface fun canSniff(on: Boolean) { can.sniffing = on }

        // Ce launcher est-il celui qui répond au bouton Home ?
        @JavascriptInterface
        fun isHome(): Boolean {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val r = packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)
            return r?.activityInfo?.packageName == packageName
        }

        // Volume : "courant/max"
        @JavascriptInterface
        fun volGet(): String {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return am.getStreamVolume(AudioManager.STREAM_MUSIC).toString() + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        }

        @JavascriptInterface
        fun volSet(v: Int) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.setStreamVolume(AudioManager.STREAM_MUSIC, v.coerceIn(0, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0)
        }

        // Bluetooth : 0 = éteint, 1 = allumé, 2 = un appareil audio/téléphone est connecté
        @JavascriptInterface
        fun bt(): Int {
            return try {
                val a = BluetoothAdapter.getDefaultAdapter() ?: return 0
                if (!a.isEnabled) return 0
                val c = a.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED ||
                    a.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
                if (c) 2 else 1
            } catch (e: Exception) { 0 }
        }

        @JavascriptInterface fun bluetooth() { start(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }

        // Liste des launchers installés (pour remplacer ou retrouver celui d'origine)
        @JavascriptInterface
        fun homes(): String {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val cur = packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName ?: ""
            val arr = JSONArray()
            for (r in packageManager.queryIntentActivities(i, 0)) {
                val o = JSONObject()
                o.put("p", r.activityInfo.packageName)
                o.put("l", r.loadLabel(packageManager).toString())
                o.put("me", r.activityInfo.packageName == packageName)
                o.put("cur", r.activityInfo.packageName == cur)
                arr.put(o)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun openHome(pkg: String) { start(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(pkg)) }

        @JavascriptInterface
        fun appSettings(pkg: String) { start(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))) }

        @JavascriptInterface
        fun device(): String {
            val v = try { packageManager.getPackageInfo("com.syu.ms", 0).versionName } catch (e: Exception) { null }
            return JSONObject().put("m", Build.MANUFACTURER).put("d", Build.MODEL).put("a", Build.VERSION.RELEASE).put("syu", v ?: "").toString()
        }

        // Ouvre le choix du launcher principal d'Android
        @JavascriptInterface
        fun chooseHome() {
            runOnUiThread {
                try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        val rm = getSystemService(Context.ROLE_SERVICE) as android.app.role.RoleManager
                        if (rm.isRoleAvailable(android.app.role.RoleManager.ROLE_HOME)) {
                            startActivityForResult(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_HOME), 77)
                            return@runOnUiThread
                        }
                    }
                } catch (e: Exception) { }
                try { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
                catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (e2: Exception) { } }
            }
        }

        @JavascriptInterface
        fun diag(): String {
            val p = getSharedPreferences("diag", MODE_PRIVATE)
            return "Démarrages : " + p.getInt("create", 0) + " (dernier " + p.getString("create_t", "-") + ")" +
                " · Changements absorbés sans redémarrer : " + p.getInt("conf", 0) + " (dernier " + p.getString("conf_t", "-") + ")"
        }

        @JavascriptInterface fun mediaAccess() { start(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }

        @JavascriptInterface
        fun mediaCmd(cmd: String) {
            val c = controller()
            if (c != null) {
                val t = c.transportControls
                when (cmd) {
                    "prev" -> t.skipToPrevious()
                    "next" -> t.skipToNext()
                    else -> if (c.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
                }
                return
            }
            key(when (cmd) { "prev" -> 88; "next" -> 87; else -> 85 })
        }

        @JavascriptInterface
        fun key(code: Int) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }

        @JavascriptInterface
        fun volume(dir: Int) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (dir > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
        }

        @JavascriptInterface
        fun apps(): String {
            val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val list = packageManager.queryIntentActivities(q, 0)
                .filter { it.activityInfo.packageName != packageName }
                .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
            val arr = JSONArray()
            for (r in list) {
                val o = JSONObject()
                o.put("p", r.activityInfo.packageName)
                o.put("l", r.loadLabel(packageManager).toString())
                o.put("i", icon(r.loadIcon(packageManager)))
                arr.put(o)
            }
            return arr.toString()
        }

        private fun icon(d: android.graphics.drawable.Drawable): String {
            val bmp = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            d.setBounds(0, 0, 72, 72); d.draw(c)
            val o = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
            return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bump("create", "")
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 29) web.settings.forceDark = WebSettings.FORCE_DARK_OFF
        web.setBackgroundColor(0xFF0A0E2A.toInt())
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/index.html")
        setContentView(web)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        can = SyuCan(this,
            { o -> web.post { web.evaluateJavascript("window.setState($o)", null) } },
            { a -> web.post { web.evaluateJavascript("window.setCanFeed($a)", null) } },
            { s -> web.post { web.evaluateJavascript("window.setCanStatus(${JSONObject.quote(s)})", null) } },
            { o -> web.post { web.evaluateJavascript("window.setCanSnap($o)", null) } })
        can.connect()
        val f = IntentFilter("com.passatcc.CAN")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
        else registerReceiver(receiver, f)
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startLocation()
        else requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(mediaPoll)
        handler.post(mediaPoll)
    }

    override fun onPause() {
        handler.removeCallbacks(mediaPoll)
        super.onPause()
    }

    override fun onDestroy() {
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(locListener)
        can.close()
        unregisterReceiver(receiver)
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { /* launcher : on ne quitte pas */ }
}
