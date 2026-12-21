package dev.adbrelay

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Reads only Android Settings, and acts only during a user-started, timed attempt. */
class PairingAccessibilityService : AccessibilityService() {
    companion object { var current: PairingAccessibilityService? = null; private set }
    override fun onServiceConnected() { current = this; ResumeReceiver.resumeIfWanted(this); OneClickConnection.inspect() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() == "com.android.settings") OneClickConnection.inspect()
    }
    override fun onInterrupt() {}
    override fun onDestroy() { if (current === this) current = null; super.onDestroy() }
    fun settingsRoot(): AccessibilityNodeInfo? = rootInActiveWindow?.takeIf { it.packageName?.toString() == "com.android.settings" }
}
