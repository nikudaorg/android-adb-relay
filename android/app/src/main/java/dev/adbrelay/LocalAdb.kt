package dev.adbrelay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections

class LocalAdb(context: Context, private val changed: () -> Unit) {
    data class Endpoint(val name: String, val host: InetAddress, val port: Int)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val queue = ArrayDeque<Pair<String, NsdServiceInfo>>()
    private val endpoints = mutableMapOf<String, Endpoint>()
    private val manual = mutableMapOf<String, Int>()
    private var resolving = false
    private var stopped = false
    @Volatile var error: String? = null; private set
    @Synchronized fun ready(kind: String) = manual.containsKey(kind) || endpoints.containsKey(kind)
    @Synchronized fun description(kind: String): String = manual[kind]?.let { "Manual local port $it" } ?: endpoints[kind]?.let { "Found on this phone · port ${it.port}" } ?: "Waiting for Android Settings"
    @Synchronized fun manual(pair: Int?, connect: Int?) {
        manual.clear()
        if (pair != null) { require(pair in 1024..65535); manual["pair"] = pair }
        if (connect != null) { require(connect in 1024..65535); manual["connect"] = connect }
        changed()
    }
    private fun localAddresses(): List<InetAddress> = try {
        Collections.list(NetworkInterface.getNetworkInterfaces()).filter { it.isUp }
            .flatMap { Collections.list(it.inetAddresses) }
    } catch (_: Exception) { emptyList() }
    @Synchronized fun manualPair(port: Int) { require(port in 1024..65535); manual["pair"] = port; changed() }
    @Synchronized fun manualConnect(port: Int) { require(port in 1024..65535); manual["connect"] = port; changed() }
    fun start() {
        stopped = false
        resolving = false
        queue.clear()
        for ((kind, type) in listOf("pair" to "_adb-tls-pairing._tcp.", "connect" to "_adb-tls-connect._tcp.")) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, code: Int) { error = "Discovery failed ($code). Use the manual ports below."; changed() }
                override fun onStopDiscoveryFailed(t: String, code: Int) {}
                override fun onServiceFound(info: NsdServiceInfo) { handler.post { if (!stopped) { queue.addLast(kind to info); resolveNext() } } }
                override fun onServiceLost(info: NsdServiceInfo) { handler.post { synchronized(this@LocalAdb) { if (endpoints[kind]?.name == info.serviceName) endpoints.remove(kind) }; changed() } }
            }
            listeners.add(listener)
            try { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            catch (_: Exception) { error = "Discovery unavailable. Enter the local ports from Android Settings."; changed() }
        }
    }
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving || queue.isEmpty() || stopped) return
        val (kind, info) = queue.removeFirst(); resolving = true
        try {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) { handler.post { resolving = false; resolveNext() } }
                override fun onServiceResolved(i: NsdServiceInfo) { handler.post {
                    resolving = false
                    // Never forward a discovered service on another device.
                    if (!stopped && i.host != null && i.port in 1024..65535 && localAddresses().any { it == i.host }) {
                        synchronized(this@LocalAdb) { endpoints[kind] = Endpoint(i.serviceName, i.host!!, i.port) }
                        error = null; changed()
                    }
                    resolveNext()
                } }
            })
        } catch (_: Exception) { resolving = false; resolveNext() }
    }
    fun connect(kind: String): Socket {
        require(kind == "pair" || kind == "connect") { "Unknown endpoint" }
        val endpoint = synchronized(this) { manual[kind]?.let { Endpoint("manual", InetAddress.getByName("127.0.0.1"), it) } ?: endpoints[kind] }
            ?: error("Open Wireless debugging in Android Settings first")
        // Try loopback first; fallback is restricted to addresses owned by THIS phone.
        val addresses = (listOf(InetAddress.getByName("127.0.0.1"), endpoint.host) + if (endpoint.name == "manual") localAddresses() else emptyList()).distinct()
        for (address in addresses) {
            if (!address.isLoopbackAddress && localAddresses().none { it == address }) continue
            val socket = Socket()
            try { socket.tcpNoDelay = true; socket.connect(InetSocketAddress(address, endpoint.port), 1500); return socket }
            catch (_: Exception) { socket.close() }
        }
        error("Cannot reach local ADB. Check Wireless debugging and refresh its current port.")
    }
    fun stop() {
        stopped = true
        listeners.forEach { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
        listeners.clear(); handler.removeCallbacksAndMessages(null)
        synchronized(this) { endpoints.clear(); manual.clear() }
    }
}
