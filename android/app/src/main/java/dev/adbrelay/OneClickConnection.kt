package dev.adbrelay

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo

/** A bounded Settings-only state machine. Codes never leave this process except
 * through TunnelService's authenticated control socket and are never persisted. */
object OneClickConnection {
    private val handler = Handler(Looper.getMainLooper())
    private var relay: TunnelService? = null
    private var context: Context? = null
    private var deadline = 0L
    private var started = 0L
    private var lastAction = 0L
    private var settingsOpened = false
    private var checking = false
    private var submitted = false
    private var mustPair = false
    private var pairedThisAttempt = false
    private var attempts = 0
    var active = false; private set
    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val c = context ?: return
            if (SystemClock.elapsedRealtime() > deadline) { finish("Could not finish automatically. Keep the phone unlocked and use the manual pairing controls below."); return }
            if (c.getSystemService(KeyguardManager::class.java).isKeyguardLocked) { finish("Unlock the phone, then tap Connect phone again."); return }
            AccessibilityRecovery(c).restore()
            val s = relay ?: return
            if (s.authenticated) {
                if (!settingsOpened && !checking && !mustPair && s.hasConnectionEndpoint) checkConnection()
                else if (!settingsOpened && !checking && SystemClock.elapsedRealtime() - started > 3000) openSettings()
                inspect()
            }
            if (active) handler.postDelayed(this, 400)
        }
    }
    fun start(service: TunnelService, forcePair: Boolean = false) {
        cancel()
        android.util.Log.i("AdbRelayAssistant", if (forcePair) "start-force-pair" else "start-connect")
        relay = service; context = service.applicationContext
        val recovery = AccessibilityRecovery(service)
        recovery.enabled = true
        if (!recovery.granted) { service.assistantStatus("One-time setup needed: grant WRITE_SECURE_SETTINGS through ADB, or enable the pairing assistant in Accessibility settings."); return }
        recovery.restore()
        recovery.enableWireless()
        active = true; started = SystemClock.elapsedRealtime(); deadline = started + 90_000
        lastAction = 0
        settingsOpened = false
        checking = false
        submitted = false
        mustPair = forcePair
        pairedThisAttempt = false
        attempts = 0
        if (forcePair) service.enablePairing()
        service.assistantStatus("Connecting phone…")
        handler.post(tick)
    }
    private fun checkConnection() {
        if (checking || submitted) return
        checking = true
        relay?.requestAdbConnection()
    }
    fun connectionResult(error: String?) {
        if (!active) return
        checking = false
        if (error.isNullOrBlank()) { finish("Phone connected. ADB is ready."); return }
        if (pairedThisAttempt) { finish("Paired, but the connection port is not ready. Check Wireless debugging and tap Connect phone again."); return }
        mustPair = true
        relay?.enablePairing()
        relay?.assistantStatus("Preparing Android pairing…")
        if (!settingsOpened) openSettings()
    }
    fun pairingResult(error: String?) {
        if (!active || !submitted) return
        if (!error.isNullOrBlank()) { finish("Pairing did not finish. Tap Connect phone to retry, or use manual pairing."); return }
        // Pairing closes the system dialog. Keep watching Settings for the main
        // connection port, which is different from the temporary pairing port.
        submitted = false; mustPair = false; pairedThisAttempt = true
        relay?.assistantStatus("Paired. Connecting ADB…")
        if (relay?.hasConnectionEndpoint == true) checkConnection()
    }
    private fun openSettings() {
        val c = context ?: return
        if (PairingAccessibilityService.current == null) {
            if (SystemClock.elapsedRealtime() - started > 12_000) finish("Pairing assistant is not running. Open Accessibility settings or check Xiaomi background restrictions.")
            return
        }
        settingsOpened = true
        android.util.Log.i("AdbRelayAssistant", "open-settings")
        try { c.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { finish("Open Developer options, then Wireless debugging. The assistant will need a new Connect phone attempt.") }
    }
    @Suppress("DEPRECATION")
    fun inspect() {
        if (!active || SystemClock.elapsedRealtime() > deadline) return
        val root = PairingAccessibilityService.current?.settingsRoot() ?: return
        val nodes = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (nodes.size >= 500 || depth > 25) return
            nodes.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        try {
            val values = nodes.map { it.text?.toString().orEmpty() }
            val allText = values.joinToString("\n").lowercase()
            val endpoint = values.firstNotNullOfOrNull { AdbEndpointParser.port(it) }
            // The main page also contains a "Pair device with pairing code"
            // preference and an IP address. Those are not the pairing dialog.
            val pairingScreen = values.any { it.trim().equals("Wi-Fi pairing code", true) } ||
                nodes.any { it.viewIdResourceName?.endsWith("/pairing_code") == true }
            if (pairingScreen && mustPair && !submitted) {
                val code = values.map { it.replace(" ", "").trim() }.firstOrNull { it.matches(Regex("[0-9]{6}")) }
                if (code != null && endpoint != null && relay?.authenticated == true) {
                    relay?.setPairingPort(endpoint)
                    submitted = true
                    android.util.Log.i("AdbRelayAssistant", "pairing-code-submitted")
                    relay?.pair(code)
                    relay?.assistantStatus("Pairing with your server…")
                    return
                }
            }
            if (!pairingScreen && endpoint != null && allText.contains("wireless debugging")) {
                relay?.setConnectionPort(endpoint)
                if (!mustPair && !checking && !submitted) { checkConnection(); return }
            }
            if (checking || submitted || SystemClock.elapsedRealtime() - lastAction < 900) return
            // Never accept generic dialogs: only the explicit wireless-debugging
            // network prompt, and only during this user-started setup attempt.
            if ((allText.contains("allow wireless debugging") || allText.contains("allow debugging on this network"))) {
                nodes.firstOrNull { it.viewIdResourceName == "android:id/button1" && it.isEnabled }?.let { click(it); return }
            }
            if (mustPair) {
                nodes.firstOrNull { it.isVisibleToUser && it.text?.toString()?.contains("Pair device with pairing code", true) == true }?.let { click(it); return }
            }
            nodes.firstOrNull { it.isVisibleToUser && it.text?.toString()?.equals("Wireless debugging", true) == true && it.viewIdResourceName != "android:id/action_bar_title" }?.let {
                if (endpoint == null && !allText.contains("paired devices") && !allText.contains("pair device")) { click(it); return }
            }
            if (allText.contains("pair device") || allText.contains("paired devices")) {
                // Wireless debugging page is present but Android may still be
                // enabling its listener. Do not toggle it off while waiting.
                return
            }
            if (++attempts <= 20) nodes.firstOrNull { it.isScrollable }?.let { if (it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) lastAction = SystemClock.elapsedRealtime() }
        } catch (e: Exception) {
            // An OEM Settings tree can disappear between a query and an action.
            // Stop this attempt rather than crashing the relay and losing ADB.
            android.util.Log.w("AdbRelayAssistant", "Settings interaction failed: ${e.javaClass.simpleName}")
            finish("Android Settings changed during setup. Tap Connect phone to retry, or use manual pairing.")
        } finally { nodes.asReversed().forEach { try { it.recycle() } catch (_: IllegalStateException) {} } }
    }
    private fun click(node: AccessibilityNodeInfo) {
        var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
        try {
            repeat(6) {
                val n = current ?: return
                if (n.isClickable && n.isEnabled) { if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) lastAction = SystemClock.elapsedRealtime(); return }
                val next = n.parent; n.recycle(); current = next
            }
        } finally { current?.recycle() }
    }
    private fun finish(message: String) {
        val s = relay; val c = context
        cancel()
        s?.disablePairing()
        s?.assistantStatus(message)
        if (settingsOpened && c != null) {
            try { c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) } catch (_: Exception) {}
        }
    }
    fun cancel() { active = false; handler.removeCallbacks(tick); relay = null; context = null }
}
