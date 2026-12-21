package dev.adbrelay

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var identity: Identity
    private lateinit var root: LinearLayout
    private lateinit var state: TextView
    private lateinit var connectionProgress: TextView
    private lateinit var endpoints: TextView
    private lateinit var pairing: TextView
    private lateinit var commands: TextView
    private lateinit var start: MaterialButton
    private lateinit var pairAction: MaterialButton
    private lateinit var connectAction: MaterialButton
    private lateinit var recoveryState: TextView
    private lateinit var recoverySwitch: MaterialSwitch
    private val recovery by lazy { AccessibilityRecovery(this) }
    private lateinit var import: MaterialButton
    private lateinit var code: TextInputEditText
    private lateinit var pairPort: TextInputEditText
    private lateinit var connectPort: TextInputEditText
    private var service: TunnelService? = null
    private var bound = false
    private val worker = Executors.newSingleThreadExecutor()
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!allowed) Snackbar.make(root, "Notifications help enter pairing codes while Settings stays open. You can also use split screen.", Snackbar.LENGTH_LONG).show()
    }
    private val importFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            import.isEnabled = false; import.text = "Enrolling…"
            worker.execute {
                try {
                    val bytes = contentResolver.openInputStream(uri)!!.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        while (output.size() <= 32768) { val n = input.read(buffer, 0, minOf(buffer.size, 32769 - output.size())); if (n < 0) break; output.write(buffer, 0, n) }
                        output.toByteArray()
                    }
                    check(bytes.size <= 32768) { "Setup file is too large" }
                    identity.enroll(bytes.toString(Charsets.UTF_8))
                    runOnUiThread { import.isEnabled = true; refresh(); Snackbar.make(root, "Phone enrolled. Start the tunnel next.", Snackbar.LENGTH_LONG).show() }
                } catch (e: Exception) { runOnUiThread { import.isEnabled = true; refresh(); error(e.message ?: "Enrollment failed. Ask for a fresh setup file.") } }
            }
        }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) { service = (binder as TunnelService.LocalBinder).service; service?.listener = { runOnUiThread { refresh() } }; refresh() }
        override fun onServiceDisconnected(name: ComponentName) { service = null; refresh() }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); identity = Identity(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(32)) }
        scroll.addView(root); setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()); v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        text("ADB Relay", com.google.android.material.R.style.TextAppearance_Material3_HeadlineLarge)
        text("Your phone, connected to your server.", com.google.android.material.R.style.TextAppearance_Material3_BodyLarge, 8)
        state = text("Stopped", com.google.android.material.R.style.TextAppearance_Material3_TitleLarge, 28)
        connectAction = button("Connect phone") {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            recovery.enabled = true
            recovery.restore()
            startForegroundService(Intent(this, TunnelService::class.java).setAction("one-click"))
            recoverySwitch.isChecked = true
        }
        start = button("Start tunnel", outlined = true) {
            if (service?.running == true) service?.stopTunnel()
            else if (identity.enrolled) {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                startForegroundService(Intent(this, TunnelService::class.java).setAction("start"))
            }
        }
        connectionProgress = text("", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, 8)
        commands = text("", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, 8).apply { setTextIsSelectable(true) }
        recoveryState = text("", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, 12)
        recoverySwitch = MaterialSwitch(this).apply {
            text = "Restore accessibility if MIUI disables it"
            isChecked = recovery.enabled
            minHeight = dp(48)
            setOnCheckedChangeListener { _, value -> recovery.enabled = value; if (value) recovery.restore(); refresh() }
        }
        root.addView(recoverySwitch, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        text("Connect phone reuses the existing pairing, or pairs through Android Settings automatically. Keep the phone unlocked. Turn recovery off before disabling this assistant in system settings.", top = 8)
        heading("Server setup")
        text("Import the private setup JSON created by your server agent. It contains a one-use enrollment token; delete the file after enrolling.")
        import = button("Import server setup") {
            if (service?.running == true) { error("Stop the tunnel before importing another identity."); return@button }
            importFile.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
        heading("Wireless debugging")
        text("1. Enable Developer options, then Wireless debugging. Keep this phone on Wi-Fi. No computer or second local device is needed.")
        button("Open Developer options", outlined = true) {
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
        endpoints = text("", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, 8)
        text("2. Enable pairing below. In Wireless debugging, tap Pair device with pairing code. Keep that dialog open and enter the code through the ADB Relay notification. If discovery fails, enter code:pairing-port in that notification. Pairing access closes after 3 minutes.", top = 16)
        pairAction = button("Enable pairing for 3 minutes", outlined = true) {
            if (service?.pairingEnabled == true) service?.disablePairing() else service?.enablePairing()
            refresh()
        }
        button("Pair again automatically", outlined = true) {
            recovery.enabled = true; recovery.restore(); recoverySwitch.isChecked = true
            startForegroundService(Intent(this, TunnelService::class.java).setAction("one-click").putExtra("force_pair", true))
        }
        pairing = text("", com.google.android.material.R.style.TextAppearance_Material3_BodyMedium, 8)
        text("If you use split screen, you can enter the pairing code here instead. The code goes only to your authenticated server.", top = 16)
        code = input("Six-digit pairing code", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD).apply { isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS }
        button("Pair server with ADB", outlined = true) {
            try { service?.pair(code.text?.toString()?.trim() ?: "") ?: error("Start the tunnel first"); code.text?.clear() }
            catch (e: Exception) { error(e.message ?: "Check pairing setup") }
        }
        heading("Manual ports")
        text("Use these if discovery does not find this phone. The main Wireless debugging page shows the connection port; its pairing dialog shows a different pairing port. Only this phone can be reached.")
        connectPort = input("Connection port", InputType.TYPE_CLASS_NUMBER)
        pairPort = input("Pairing port (temporary)", InputType.TYPE_CLASS_NUMBER)
        button("Use local ports", outlined = true) {
            try {
                fun parse(field: TextInputEditText): Int? { val value = field.text?.toString()?.trim().orEmpty(); if (value.isEmpty()) return null; return value.toInt().also { require(it in 1024..65535) { "Ports must be between 1024 and 65535" } } }
                val active = service ?: throw IllegalStateException("Start the tunnel first"); check(active.running) { "Start the tunnel first" }
                active.setManualPorts(parse(pairPort), parse(connectPort)); Snackbar.make(root, "Local ports updated. Clear both to use discovery.", Snackbar.LENGTH_SHORT).show()
            } catch (e: Exception) { error(e.message ?: "Check both ports") }
        }
        heading("Redmi background settings")
        text("For longer sessions, set ADB Relay battery use to No restrictions in Xiaomi/HyperOS settings. If pairing or ADB permissions are limited, check USB debugging and USB debugging (Security settings). After a reboot, reopen this app and check Wireless debugging.")
        button("Open app settings", outlined = true) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName"))) }
        text("Stop ends the tunnel and its active connections. To remove server trust too, forget the server in Android’s Wireless debugging paired-device list.", top = 24)
        refresh()
        // Preserve an enrolled session during the first upgrade from 0.1.0,
        // which did not yet persist its resume flag. Explicit Stop stores false.
        if (identity.enrolled && getSharedPreferences("session", MODE_PRIVATE).getBoolean("resume", true))
            startForegroundService(Intent(this, TunnelService::class.java).setAction("start"))
    }
    override fun onResume() { super.onResume(); if (recovery.enabled) recovery.restore(); refresh() }
    override fun onStart() { super.onStart(); bound = bindService(Intent(this, TunnelService::class.java), connection, Context.BIND_AUTO_CREATE) }
    override fun onStop() { service?.listener = null; if (bound) { unbindService(connection); bound = false }; service = null; super.onStop() }
    override fun onDestroy() { worker.shutdown(); super.onDestroy() }
    private fun refresh() {
        val active = service
        state.text = if (active?.adbReady == true) "Phone connected" else active?.status ?: "Stopped"
        connectionProgress.text = active?.pairResult.orEmpty()
        state.setTextColor(MaterialColors.getColor(state, if (active?.authenticated == true) com.google.android.material.R.attr.colorPrimary else com.google.android.material.R.attr.colorOnSurface))
        connectAction.isEnabled = identity.enrolled && !OneClickConnection.active
        connectAction.text = if (OneClickConnection.active) "Connecting phone…" else "Connect phone"
        recoveryState.text = when {
            !recovery.granted -> "One-time ADB permission setup is needed for automatic accessibility recovery."
            PairingAccessibilityService.current != null -> "Pairing assistant ready · one-time ADB permission granted"
            recovery.enabled -> "Restoring pairing assistant…"
            else -> "Accessibility recovery is off. Connect phone enables it for automatic setup."
        }
        start.isEnabled = identity.enrolled; start.text = if (active?.running == true) "Stop tunnel" else "Start tunnel"
        import.text = if (identity.enrolled) "Replace server setup" else "Import server setup"
        import.isEnabled = active?.running != true
        commands.text = if (identity.enrolled) "Server: ${identity.url}\nOn the server:\nadb connect 127.0.0.1:${identity.connectPort}\nadb -s 127.0.0.1:${identity.connectPort} shell" else "Import server setup to get started."
        endpoints.text = if (active?.running == true) "Connection: ${active.connectDescription}\nPairing: ${active.pairDescription}" + (active.discoveryError?.let { "\n$it" } ?: "") else "Start the tunnel to discover this phone’s debugging ports."
        pairAction.isEnabled = active?.authenticated == true
        pairAction.text = if (active?.pairingEnabled == true) "Disable pairing" else "Enable pairing for 3 minutes"
        pairing.text = active?.pairResult.orEmpty()
    }
    private fun heading(value: String) = text(value, com.google.android.material.R.style.TextAppearance_Material3_TitleLarge, 32)
    private fun text(value: String, style: Int = com.google.android.material.R.style.TextAppearance_Material3_BodyLarge, top: Int = 8): TextView = TextView(this).apply {
        text = value; setTextAppearance(style); setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)); root.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }
    private fun button(value: String, outlined: Boolean = false, action: () -> Unit): MaterialButton {
        val button = MaterialButton(this, null, if (outlined) com.google.android.material.R.attr.materialButtonOutlinedStyle else com.google.android.material.R.attr.materialButtonStyle)
        button.text = value; button.minHeight = dp(48); button.setOnClickListener { action() }
        root.addView(button, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }); return button
    }
    private fun input(label: String, type: Int): TextInputEditText {
        val layout = TextInputLayout(this).apply { hint = label; boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE }
        val edit = TextInputEditText(layout.context).apply { inputType = type; setSingleLine(); minHeight = dp(56) }
        layout.addView(edit); root.addView(layout, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }); return edit
    }
    private fun error(message: String) { MaterialAlertDialogBuilder(this).setTitle("Check setup").setMessage(message).setPositiveButton("OK", null).show() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
