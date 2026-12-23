package com.marcelo.huba50

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

// Acha as TVs Android na rede de casa e guarda qual foi escolhida (pelo nome, porque o IP muda)
@Suppress("DEPRECATION")
class BuscaTv(ctx: Context) {
    val tv = TvRede(ctx.filesDir)
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val prefs = ctx.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val h = Handler(Looper.getMainLooper())
    private val achadas = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val fila = ArrayDeque<NsdServiceInfo>()
    private var resolvendo = false
    private var ouvinte: NsdManager.DiscoveryListener? = null

    init { prefs.getString("ip", null)?.let { tv.usar(it) } }

    // Tudo aqui roda na linha principal
    fun procurar() {
        parar()
        val o = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(s: NsdServiceInfo) { h.post { fila.addLast(s); proxima() } }
            override fun onServiceLost(s: NsdServiceInfo) { achadas.remove(s.serviceName) }
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { h.post { if (ouvinte === this) ouvinte = null } }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        ouvinte = o
        try { nsd.discoverServices("_androidtvremote2._tcp", NsdManager.PROTOCOL_DNS_SD, o) } catch (e: Exception) { ouvinte = null }
    }

    fun parar() {
        ouvinte?.let { try { nsd.stopServiceDiscovery(it) } catch (e: Exception) { } }
        ouvinte = null
    }

    // O Android só resolve um endereço por vez
    private fun proxima() {
        if (resolvendo) return
        val s = fila.removeFirstOrNull() ?: return
        resolvendo = true
        try {
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) { h.post { resolvendo = false; proxima() } }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    h.post {
                        i.host?.hostAddress?.let { ip ->
                            achadas[i.serviceName] = ip
                            if (i.serviceName == prefs.getString("nome", null)) usar(ip)
                        }
                        resolvendo = false
                        proxima()
                    }
                }
            })
        } catch (e: Exception) { resolvendo = false }
    }

    private fun usar(ip: String) {
        prefs.edit().putString("ip", ip).apply()
        tv.usar(ip)
    }

    fun escolher(nome: String) {
        val ip = achadas[nome] ?: return
        prefs.edit().putString("nome", nome).apply()
        usar(ip)
        tv.conectar()
    }

    fun estado(): String = JSONObject()
        .put("estado", tv.estado()).put("msg", tv.mensagem())
        .put("escolhida", prefs.getString("nome", "") ?: "")
        .put("tvs", JSONArray(achadas.keys.sorted())).toString()
}
