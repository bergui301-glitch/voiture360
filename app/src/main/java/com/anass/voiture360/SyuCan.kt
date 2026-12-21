package com.anass.voiture360

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * Lecture du CAN bus sur les autoradios FYT / SYU (dont les Dudu) : on se connecte au service
 * "com.syu.ms" (IRemoteToolkit) et on s'abonne aux codes des modules MAIN (0) et CANBUS (7).
 * Lecture seule : on ne commande rien.
 */
class SyuCan(
    private val ctx: Context,
    private val onState: (JSONObject) -> Unit,
    private val onFeed: (JSONArray) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onSnap: (JSONObject) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var toolkit: IBinder? = null
    private var bound = false
    private val last = HashMap<String, String>()
    private val hist = HashMap<String, ArrayDeque<Long>>()
    private val feed = ArrayList<JSONObject>()
    private val pending = HashMap<String, Double>()
    private val lastNum = HashMap<String, Double>()
    private var flushScheduled = false
    @Volatile var sniffing = false
    // "7:46" -> (fonction, diviseur, inversé)
    @Volatile var map: Map<String, Triple<String, Double, Boolean>> = emptyMap()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            toolkit = b
            onStatus("Connecté au service CAN, abonnement aux signaux…")
            registerAll()
        }
        override fun onServiceDisconnected(n: ComponentName?) {
            toolkit = null
            onStatus("Service CAN déconnecté")
        }
    }

    fun connect() {
        // Dudu, Joying et autres autoradios FYT/SYU : même service, on essaie plusieurs façons de s'y connecter
        try {
            bound = ctx.bindService(Intent("com.syu.ms.toolkit").setPackage("com.syu.ms"), conn, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) { bound = false }
        if (!bound) {
            try {
                bound = ctx.bindService(Intent().setComponent(ComponentName("com.syu.ms", "app.ToolkitService")), conn, Context.BIND_AUTO_CREATE)
            } catch (e: Exception) { bound = false }
        }
        if (!bound) onStatus("Pas d'autoradio FYT/SYU détecté (service com.syu.ms introuvable)")
        main.postDelayed(feedTick, 700)
        main.postDelayed(snapTick, 1000)
    }

    fun close() {
        main.removeCallbacks(feedTick)
        main.removeCallbacks(snapTick)
        try { if (bound) ctx.unbindService(conn) } catch (e: Exception) { }
        bound = false
    }

    // ---- Binder fait main (pas d'AIDL) : tables de transactions de la doc SYU ----
    private fun module(id: Int): IBinder? {
        val tk = toolkit ?: return null
        val d = Parcel.obtain(); val r = Parcel.obtain()
        return try {
            d.writeInterfaceToken("com.syu.ipc.IRemoteToolkit")
            d.writeInt(id)
            tk.transact(1, d, r, 0)
            r.readException()
            r.readStrongBinder()
        } catch (e: Exception) { null } finally { d.recycle(); r.recycle() }
    }

    private fun register(m: IBinder, cb: IBinder, code: Int) {
        val d = Parcel.obtain(); val r = Parcel.obtain()
        try {
            d.writeInterfaceToken("com.syu.ipc.IRemoteModule")
            d.writeStrongBinder(cb)
            d.writeInt(code)
            d.writeInt(1)
            m.transact(3, d, r, 0)
            r.readException()
        } finally { d.recycle(); r.recycle() }
    }

    private inner class Cb(val mod: Int) : Binder() {
        init { attachInterface(null, "com.syu.ipc.IModuleCallback") }
        @Suppress("DEPRECATION")
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == 1) {
                data.enforceInterface("com.syu.ipc.IModuleCallback")
                val c = data.readInt()
                val i = data.createIntArray()
                val f = data.createFloatArray()
                val s = data.createStringArray()
                reply?.writeNoException()
                handle(mod, c, i, f, s)
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun registerAll() {
        Thread {
            var ok = 0
            try {
                for ((mod, max) in listOf(0 to 199, 7 to 1100)) {
                    val m = module(mod) ?: continue
                    val cb = Cb(mod)
                    for (c in 0..max) {
                        if (mod == 7 && c == 1019) continue   // trames brutes : trop bavardes
                        try { register(m, cb, c); ok++ } catch (e: Exception) { }
                        if (c % 40 == 0) Thread.sleep(4)
                    }
                }
                onStatus(if (ok > 0) "Boîtier CAN connecté : $ok signaux écoutés" else "Service trouvé mais aucun signal accessible")
            } catch (e: Exception) {
                onStatus("Erreur CAN : ${e.message}")
            }
        }.start()
    }

    private fun handle(mod: Int, code: Int, i: IntArray?, f: FloatArray?, s: Array<String>?) {
        val key = "$mod:$code"
        val repr = buildString {
            if (i != null && i.isNotEmpty()) append(i.joinToString(","))
            if (f != null && f.isNotEmpty()) append(" f:").append(f.joinToString(","))
            if (s != null && s.isNotEmpty()) append(" s:").append(s.joinToString(","))
        }
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val prev = last[key]
            if (prev == repr) return
            last[key] = repr
            val nv = i?.firstOrNull()?.toDouble() ?: f?.firstOrNull()?.toDouble()
            if (nv != null && !nv.isNaN() && !nv.isInfinite()) lastNum[key] = nv
            val h = hist.getOrPut(key) { ArrayDeque() }
            h.addLast(now)
            while (h.isNotEmpty() && now - h.first > 10000) h.removeFirst()
            if (sniffing && prev != null) {
                val o = JSONObject()
                o.put("k", key); o.put("v", repr); o.put("p", prev); o.put("n", h.size); o.put("t", now)
                feed.add(o)
                if (feed.size > 200) feed.removeAt(0)
            }
            val m = map[key]
            if (m != null) {
                val raw = i?.firstOrNull()?.toDouble() ?: f?.firstOrNull()?.toDouble()
                if (raw != null) {
                    var v = raw / (if (m.second == 0.0) 1.0 else m.second)
                    if (m.third) v = if (raw > 0) 0.0 else 1.0
                    pending[m.first] = v
                    if (!flushScheduled) { flushScheduled = true; main.postDelayed(flush, 150) }
                }
            }
        }
    }

    private val flush = Runnable {
        val o = JSONObject()
        synchronized(lock) { for ((k, v) in pending) o.put(k, v); pending.clear(); flushScheduled = false }
        if (o.length() > 0) onState(o)
    }

    // Photo des dernières valeurs numériques, une fois par seconde (pour la détection automatique côté page)
    private val snapTick = object : Runnable {
        override fun run() {
            val o = JSONObject()
            synchronized(lock) { for ((k, v) in lastNum) o.put(k, v) }
            if (o.length() > 0) onSnap(o)
            main.postDelayed(this, 1000)
        }
    }

    private val feedTick = object : Runnable {
        override fun run() {
            if (sniffing) {
                val a = JSONArray()
                synchronized(lock) { for (e in feed) a.put(e); feed.clear() }
                if (a.length() > 0) onFeed(a)
            }
            main.postDelayed(this, 700)
        }
    }
}
