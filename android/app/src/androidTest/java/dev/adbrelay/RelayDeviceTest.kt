package dev.adbrelay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Opt-in integration fixture: requires a private setup file in the target app's
 * files/test-enrollment.json and a relay accessible from the emulator/device.
 * Test artifacts contain no enrollment material. */
@RunWith(AndroidJUnit4::class)
class RelayDeviceTest {
    @Test fun verifyClientHandshake() {
        val identity = Identity(InstrumentationRegistry.getInstrumentation().targetContext)
        val client = identity.authenticatedClient()
        try {
            client.newCall(okhttp3.Request.Builder().url(identity.url + "/v1/control").build()).execute().use {
                assertEquals("TLS client identity must authenticate before websocket upgrade", 400, it.code)
            }
        } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
    }
    @Test fun enrollAndForwardLocalAdb() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val fixture = File(context.filesDir, "test-enrollment.json")
        check(fixture.exists()) { "Supply private test-enrollment.json using adb run-as before this opt-in test" }
        val identity = Identity(context)
        identity.enroll(fixture.readText()); fixture.delete()
        assertTrue(identity.enrolled)
        identity.authenticatedClient().let { client -> client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
        inst.runOnMainSync { context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        val bound = CountDownLatch(1)
        var service: TunnelService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { service = (binder as TunnelService.LocalBinder).service; bound.countDown() }
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        assertTrue(context.bindService(Intent(context, TunnelService::class.java), connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue(bound.await(10, TimeUnit.SECONDS))
            inst.runOnMainSync { context.startForegroundService(Intent(context, TunnelService::class.java).setAction("start")) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            var ready = false
            while (System.nanoTime() < deadline) {
                inst.runOnMainSync { ready = service?.authenticated == true }
                if (ready) break
                Thread.sleep(100)
            }
            assertTrue("Phone must authenticate to the deployed relay", ready)
            val port = InstrumentationRegistry.getArguments().getString("localPort", "5555").toInt()
            inst.runOnMainSync { service!!.setManualPorts(null, port) }
            if (InstrumentationRegistry.getArguments().getString("exercisePairing") == "true") {
                inst.runOnMainSync { OneClickConnection.start(service!!, true) }
                Thread.sleep(12000)
                inst.runOnMainSync {
                    assertTrue("Settings automation must not stop the relay", service!!.running)
                    assertTrue("Tunnel must survive Settings in the foreground", service!!.authenticated)
                    OneClickConnection.cancel()
                    service!!.disablePairing()
                }
            }
            File(context.filesDir, "test-ready").writeText("ready")
            // A host-side test runs standard adb against the server's forwarded port.
            val finished = File(context.filesDir, "test-finished")
            val testDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
            while (!finished.exists() && System.nanoTime() < testDeadline) Thread.sleep(100)
            assertTrue("Host-side adb verification must finish", finished.exists())
            finished.delete()
            inst.runOnMainSync { service!!.stopTunnel() }
            assertFalse(service!!.running)
            inst.runOnMainSync { context.startForegroundService(Intent(context, TunnelService::class.java).setAction("start")) }
            val restartDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            ready = false
            while (System.nanoTime() < restartDeadline) { inst.runOnMainSync { ready = service!!.authenticated }; if (ready) break; Thread.sleep(100) }
            assertTrue("Stop/start must authenticate with a fresh HTTP client", ready)
            inst.runOnMainSync { service!!.enablePairing() }
            val notification = context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.single { it.id == 1 }.notification
            val pairAction = notification.actions.single { it.title.toString() == "Pair with code" }
            assertEquals("Android supports one free-form reply field", 1, pairAction.remoteInputs.size)
            assertEquals("code", pairAction.remoteInputs.single().resultKey)
            inst.runOnMainSync { service!!.disablePairing(); service!!.stopTunnel() }
        } finally { inst.runOnMainSync { service?.stopTunnel() }; context.unbindService(connection); File(context.filesDir, "test-ready").delete() }
    }
}
