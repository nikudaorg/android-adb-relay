package dev.adbrelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.RemoteInput
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TunnelService : Service() {
    inner class LocalBinder : Binder() { val service get() = this@TunnelService }
    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private val workers = Executors.newCachedThreadPool()
    private lateinit var identity: Identity
    private lateinit var local: LocalAdb
    @Volatile private var http: OkHttpClient? = null
    private var control: WebSocket? = null
    @Volatile private var generation = 0
    private var connecting = false
    private var retrySeconds = 1L
    @Volatile private var wanted = false
    private var pairingUntil = 0L
    private val streams = ConcurrentHashMap<String, Stream>()
    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }
    private var networkRegistered = false
    private val recovery by lazy { AccessibilityRecovery(this) }
    private val repairTick = object : Runnable {
        override fun run() { if (wanted) { recovery.restore(); handler.postDelayed(this, 15000) } }
    }
    val hasConnectionEndpoint get() = local.ready("connect")
    var listener: (() -> Unit)? = null
    var status = "Stopped"; private set
    var pairResult = ""; private set
    var authenticated = false; private set
    var adbReady = false; private set
    val pairingEnabled get() = android.os.SystemClock.elapsedRealtime() < pairingUntil
    val running get() = wanted
    val connectDescription get() = local.description("connect")
    val pairDescription get() = local.description("pair")
    val discoveryError get() = local.error
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { handler.post { if (wanted && control == null && !connecting) scheduleReconnect(0) } }
        override fun onLost(network: Network) { handler.post { if (wanted) update("Network changed; reconnecting when available") } }
    }
    override fun onCreate() {
        super.onCreate(); identity = Identity(this)
        local = LocalAdb(this) { handler.post { publishReady(); listener?.invoke() } }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("tunnel", "Remote ADB connection", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onBind(intent: Intent): IBinder = binder
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "one-click" -> {
                if (!wanted) onStartCommand(Intent().setAction("start"), flags, startId)
                if (wanted) OneClickConnection.start(this, intent.getBooleanExtra("force_pair", false))
            }
            "stop" -> stopTunnel()
            "start" -> if (!wanted) {
                if (!identity.enrolled) { stopSelf(); return START_NOT_STICKY }
                wanted = true
                getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("resume", true).apply()
                try { startForeground(1, notification("Connecting to your server")) }
                catch (_: Exception) { wanted = false; update("Android blocked the background service. Open the app and try again."); stopSelf(); return START_NOT_STICKY }
                try { http = identity.authenticatedClient() }
                catch (_: Exception) { stopTunnel(); update("Identity unavailable. Import a fresh setup file."); return START_NOT_STICKY }
                local.start()
                handler.removeCallbacks(repairTick); handler.post(repairTick)
                try { cm.registerDefaultNetworkCallback(networkCallback); networkRegistered = true } catch (_: Exception) {}
                connectControl()
            }
            "pair-code" -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val entry = results?.getCharSequence("code")?.toString()?.trim().orEmpty()
                try {
                    val parts = entry.split(':'); require(parts.size <= 2) { "Enter code or code:pairing-port" }
                    if (parts.size == 2) local.manualPair(parts[1].trim().toInt())
                    pair(parts[0].trim())
                }
                catch (e: Exception) { pairResult = e.message ?: "Check the pairing code and local port"; listener?.invoke() }
            }
            "pair-enable" -> {
                if (wanted) { pairingUntil = android.os.SystemClock.elapsedRealtime() + 180_000; pairResult = "Pairing enabled for 3 minutes. Enter the code using the notification."; update("Pairing enabled · enter code from notification"); publishReady(); listener?.invoke(); handler.postDelayed({ if (!pairingEnabled) { pairingUntil = 0; publishReady(); closePairStreams(); if (authenticated) update("Connected to server"); listener?.invoke() } }, 180_100) }
            }
        }
        return START_NOT_STICKY
    }
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 2, Intent(this, TunnelService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this, "tunnel").setSmallIcon(R.drawable.ic_relay).setContentTitle("ADB Relay")
            .setContentText(text).setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
        if (pairingEnabled) {
            val action = PendingIntent.getService(this, 3, Intent(this, TunnelService::class.java).setAction("pair-code"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            builder.addAction(Notification.Action.Builder(null, "Pair with code", action)
                .addRemoteInput(RemoteInput.Builder("code").setLabel("Pairing code (or code:pairing-port)").build()).build())
        }
        return builder.build()
    }
    private fun update(text: String) {
        status = text
        if (wanted) getSystemService(NotificationManager::class.java).notify(1, notification(text))
        listener?.invoke()
    }
    private fun connectControl() {
        if (!wanted || connecting) return
        connecting = true
        val current = ++generation
        update("Connecting to server…")
        workers.execute {
            try {
                val client = http ?: throw IllegalStateException("Tunnel stopped")
                val socket = client.newWebSocket(Request.Builder().url(identity.url.replaceFirst("https://", "wss://") + "/v1/control").build(), object : WebSocketListener() {
                    override fun onOpen(ws: WebSocket, response: Response) { handler.post { if (current != generation || !wanted) { ws.cancel(); return@post }; control = ws; connecting = false } }
                    override fun onMessage(ws: WebSocket, text: String) { handler.post {
                        if (current != generation || !wanted) return@post
                        try {
                            val m = JSONObject(text)
                            when (m.getString("type")) {
                                "welcome" -> { require(m.getString("id") == identity.id); authenticated = true; retrySeconds = 1; update("Connected to server"); publishReady() }
                                "open" -> openStream(m.getString("id"), m.getString("kind"), current)
                                "connect-result" -> { adbReady = m.optString("error").isBlank(); OneClickConnection.connectionResult(m.optString("error").ifBlank { null }); listener?.invoke() }
                                "pair-result" -> { pairResult = m.optString("error").ifBlank { "ADB paired. The server can now run adb connect." }; if (m.optString("error").isBlank()) { pairingUntil = 0; publishReady(); update("Connected to server") }; OneClickConnection.pairingResult(m.optString("error").ifBlank { null }); listener?.invoke() }
                                else -> ws.close(1002, "Unsupported control")
                            }
                        } catch (_: Exception) { ws.close(1002, "Invalid control") }
                    } }
                    override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { handler.post {
                        if (current != generation || !wanted) return@post
                        android.util.Log.i("AdbRelayAssistant", "tunnel-failure: ${t.javaClass.simpleName}")
                        control = null; connecting = false; authenticated = false; adbReady = false; streams.values.toList().forEach { it.close() }
                        val reason = when (response?.code) { 403 -> "Device rejected. Ask the server agent to check revocation or re-enroll."; 409 -> "Another session is active. Stop it before reconnecting."; 503 -> "Server ADB ports are in use. Ask the server agent to check them."; else -> "Connection lost. Check server access; retrying in ${retrySeconds}s." }
                        update(reason)
                        if (response?.code == 403) { stopTunnel(); update(reason) } else { scheduleReconnect(retrySeconds * 1000); retrySeconds = (retrySeconds * 2).coerceAtMost(30) }
                    } }
                    override fun onClosing(ws: WebSocket, code: Int, reason: String) { ws.close(code, reason) }
                    override fun onClosed(ws: WebSocket, code: Int, reason: String) { handler.post { if (current == generation && wanted) { control = null; connecting = false; authenticated = false; adbReady = false; streams.values.toList().forEach { it.close() }; update("Disconnected; reconnecting…"); scheduleReconnect(1500) } } }
                })
                handler.post { if (current == generation && wanted) control = socket else socket.cancel() }
            } catch (_: Exception) { handler.post { if (current == generation && wanted) { connecting = false; update("Identity unavailable. Re-import a new setup file."); stopTunnel() } } }
        }
    }
    private var retry: Runnable? = null
    private fun scheduleReconnect(delay: Long) { retry?.let(handler::removeCallbacks); retry = Runnable { retry = null; connectControl() }.also { handler.postDelayed(it, delay) } }
    private fun publishReady() {
        if (!authenticated) return
        control?.send(JSONObject().put("type", "ready").put("pairReady", pairingEnabled && local.ready("pair")).put("connectReady", local.ready("connect")).toString())
    }
    fun enablePairing() { onStartCommand(Intent().setAction("pair-enable"), 0, 0) }
    fun disablePairing() { pairingUntil = 0; closePairStreams(); publishReady(); if (authenticated) update("Connected to server"); listener?.invoke() }
    private fun closePairStreams() { streams.values.filter { it.kind == "pair" }.forEach { it.close() } }
    fun assistantStatus(text: String) { pairResult = text; listener?.invoke(); if (wanted) getSystemService(NotificationManager::class.java).notify(1, notification(text)) }
    fun setPairingPort(port: Int) { local.manualPair(port); publishReady() }
    fun setConnectionPort(port: Int) { local.manualConnect(port); publishReady() }
    fun requestAdbConnection() { if (authenticated) control?.send(JSONObject().put("type", "connect").toString()) }
    fun setManualPorts(pair: Int?, connect: Int?) { local.manual(pair, connect); publishReady(); listener?.invoke() }
    fun pair(code: String) {
        require(code.matches(Regex("[0-9]{6}"))) { "Enter the six-digit pairing code" }
        check(authenticated && pairingEnabled && local.ready("pair")) { "Enable pairing and open the Android pairing dialog first" }
        pairResult = "Pairing with server…"; control?.send(JSONObject().put("type", "pair").put("code", code).toString()); listener?.invoke()
    }
    private fun openStream(id: String, kind: String, current: Int) {
        if (!authenticated || id.length != 32 || !id.matches(Regex("[a-f0-9]+")) || (kind != "pair" && kind != "connect") || (kind == "pair" && !pairingEnabled) || streams.size >= 16 || streams.containsKey(id)) {
            control?.send(JSONObject().put("type", "error").put("id", id).toString()); return
        }
        val stream = Stream(id, kind, current); streams[id] = stream; workers.execute { stream.start() }
    }
    private inner class Stream(val id: String, val kind: String, private val current: Int) {
        private var socket: Socket? = null
        private var ws: WebSocket? = null
        private val closed = AtomicBoolean(false)
        private val inputEof = AtomicBoolean(false)
        private val outputEof = AtomicBoolean(false)
        fun start() {
            try {
                if (closed.get()) return
                val tcp = local.connect(kind); socket = tcp
                if (closed.get() || current != generation || !wanted) { tcp.close(); close(); return }
                ws = http!!.newWebSocket(Request.Builder().url(identity.url.replaceFirst("https://", "wss://") + "/v1/stream?id=$id").build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { ws = webSocket; if (closed.get()) { webSocket.cancel(); return }; workers.execute { pump() } }
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        // Synchronous writes apply backpressure to OkHttp's reader; no unbounded queue.
                        val timeout = Runnable { close() }
                        handler.postDelayed(timeout, 15000)
                        try { if (outputEof.get() || bytes.size > 65536) throw IllegalStateException(); socket!!.getOutputStream().write(bytes.toByteArray()) } catch (_: Exception) { close() }
                        finally { handler.removeCallbacks(timeout) }
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text != "eof" || !outputEof.compareAndSet(false, true)) { close(); return }
                        try { socket?.shutdownOutput(); finishIfDone() } catch (_: Exception) { close() }
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { close() }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason); close() }
                })
            } catch (_: Exception) { handler.post { control?.send(JSONObject().put("type", "error").put("id", id).toString()); pairResult = "Local ADB unavailable. Check Wireless debugging and its current ports."; listener?.invoke() }; close() }
        }
        private fun pump() {
            try {
                val input = socket!!.getInputStream(); val b = ByteArray(32768)
                while (!closed.get()) {
                    val n = input.read(b)
                    if (n < 0) { if (ws?.send("eof") != true) close() else { inputEof.set(true); finishIfDone() }; return }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                    while ((ws?.queueSize() ?: 0) > 65536 && !closed.get()) { if (System.nanoTime() > deadline) error("Tunnel backpressure timeout"); Thread.sleep(5) }
                    if (closed.get()) return
                    if (ws?.send(b.toByteString(0, n)) != true) { close(); return }
                }
            } catch (_: Exception) { close() }
        }
        private fun finishIfDone() { if (inputEof.get() && outputEof.get()) { ws?.close(1000, "Finished"); close(false) } }
        fun close(cancel: Boolean = true) { if (closed.compareAndSet(false, true)) { try { socket?.close() } catch (_: Exception) {}; if (cancel) ws?.cancel(); streams.remove(id, this) } }
    }
    fun stopTunnel(userRequested: Boolean = true) {
        OneClickConnection.cancel(); handler.removeCallbacks(repairTick)
        if (userRequested) getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("resume", false).apply()
        wanted = false; connecting = false; generation++; authenticated = false; adbReady = false; pairingUntil = 0
        retry?.let(handler::removeCallbacks); retry = null
        control?.cancel(); control = null
        http?.dispatcher?.cancelAll(); http?.connectionPool?.evictAll(); http?.dispatcher?.executorService?.shutdown(); http = null
        streams.values.toList().forEach { it.close() }; local.stop()
        if (networkRegistered) { try { cm.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}; networkRegistered = false }
        stopForeground(STOP_FOREGROUND_REMOVE); update("Stopped"); stopSelf()
    }
    override fun onDestroy() { stopTunnel(false); http?.dispatcher?.cancelAll(); http?.connectionPool?.evictAll(); http?.dispatcher?.executorService?.shutdown(); workers.shutdownNow(); super.onDestroy() }
}
