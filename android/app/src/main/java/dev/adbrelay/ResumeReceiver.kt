package dev.adbrelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ResumeReceiver : BroadcastReceiver() {
    companion object {
        fun resumeIfWanted(context: Context) {
            if (!context.getSharedPreferences("session", Context.MODE_PRIVATE).getBoolean("resume", false) || !Identity(context).enrolled) return
            try { context.startForegroundService(Intent(context, TunnelService::class.java).setAction("start")) }
            catch (_: Exception) { /* Xiaomi may require opening the app. */ }
        }
    }
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        resumeIfWanted(context)
    }
}
