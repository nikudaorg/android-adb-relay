package dev.adbrelay

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

/** Repairs only this app's accessibility entry; never replaces another service's entry. */
class AccessibilityRecovery(private val context: Context) {
    private val prefs = context.getSharedPreferences("recovery", Context.MODE_PRIVATE)
    val component = ComponentName(context, PairingAccessibilityService::class.java)
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) { prefs.edit().putBoolean("enabled", value).apply() }
    val granted get() = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    val listed get() = entries().any { ComponentName.unflattenFromString(it) == component }
    private fun entries() = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        .orEmpty().split(':').filter { it.isNotBlank() }
    fun restore(): Boolean {
        if (!enabled || !granted) return false
        return try {
            val before = entries()
            if (before.none { ComponentName.unflattenFromString(it) == component }) {
                if (!Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        (before + component.flattenToString()).joinToString(":"))) return false
            }
            if (Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1)
                Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            true
        } catch (_: SecurityException) { false }
    }
    fun enableWireless(): Boolean = if (!granted) false else try {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1 ||
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
    } catch (_: SecurityException) { false }
}
