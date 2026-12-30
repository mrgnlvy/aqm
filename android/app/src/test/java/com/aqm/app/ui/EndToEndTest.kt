package com.aqm.app.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aqm.app.AqmApp
import com.aqm.app.MainActivity
import com.aqm.app.logic.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * The whole app against [FakeAqm]: scan, connect, setup, live data, settings,
 * Measure CO2 now, link loss + reconnect, Bluetooth off/on.
 * Runs on Android 14 (new GATT callbacks) and Android 12 (legacy callbacks).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [FakeAqmGattShadow::class])
class EndToEndTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<AqmApp>()
    private val controller get() = app.controller
    private val adapter: BluetoothAdapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val addr = "CA:9D:59:74:09:E5"
    private lateinit var device: BluetoothDevice

    @Before
    fun setUp() {
        FakeAqm.reset()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(adapter).setEnabled(true)
        device = adapter.getRemoteDevice(addr)
        rule.runOnUiThread { controller.refreshPermissions() }
        idle()
    }

    private fun idle(ms: Long = 0) {
        if (ms > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
    }

    private fun advert(): ScanRecord {
        val uuid = FakeAqm.SVC
        val u = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(uuid.leastSignificantBits).putLong(uuid.mostSignificantBits).array()
        val name = "AQM-09E5".toByteArray()
        val bytes = byteArrayOf(2, 1, 6, 17, 7) + u + byteArrayOf((name.size + 1).toByte(), 9) + name
        val parse = ScanRecord::class.java.getDeclaredMethod("parseFromBytes", ByteArray::class.java)
        return parse.invoke(null, bytes) as ScanRecord
    }

    private fun scanCallbacks(): Set<ScanCallback> = shadowOf(adapter.bluetoothLeScanner).scanCallbacks

    private fun advertise() {
        val cbs = scanCallbacks()
        assertTrue("app should be scanning", cbs.isNotEmpty())
        @Suppress("DEPRECATION")
        val r = ScanResult(device, advert(), -50, 0)
        rule.runOnUiThread { cbs.forEach { it.onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r) } }
        idle()
    }

    private fun linkUp() {
        shadowOf(device).simulateGattConnectionChange(BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        repeat(20) { idle(10) } // let the setup sequence (about a dozen GATT operations) run
    }

    private fun connectFromFindScreen() {
        rule.onNodeWithText("Find your AQM").assertExists()
        advertise()
        rule.onNodeWithText("AQM-09E5").assertExists()
        rule.onNodeWithText("Connect").performScrollTo().performClick()
        idle()
        advertise() // the link loop scans for the saved address
        idle(100)
        assertEquals(1, shadowOf(device).bluetoothGatts.size)
        linkUp()
        assertEquals(Link.CONNECTED, controller.live.value.link)
    }

    @Test
    fun fullSessionAgainstFakeAqm() = runSession()

    @Test
    @Config(sdk = [31])
    fun fullSessionOnAndroid12() = runSession()

    private fun runSession() {
        connectFromFindScreen()

        // Setup: clock set (Unix time), firmware read, notifications on, values decoded
        val t = FakeAqm.lastSetTime
        assertNotNull("SET_TIME written", t)
        assertTrue(Math.abs(t!! - System.currentTimeMillis() / 1000) < 5)
        assertTrue(FakeAqm.notifyOn)
        val live = controller.live.value
        assertEquals("0.5.1+0", live.firmware)
        assertEquals(583, live.measurement?.co2Ppm)
        assertEquals(1, live.config?.measIntervalS)
        assertEquals(false, live.particlesFitted)
        assertNull("no battery fitted", live.batteryPercent)
        assertTrue(live.usbPower)

        // First notification carries the firmware's stale CO2_NEW: must not reset the CO2 age
        FakeAqm.tick(); idle()
        val ageAfterFirst = controller.live.value.co2At
        assertNotNull(ageAfterFirst)
        assertTrue("CO2 age kept from Status, not reset to now", android.os.SystemClock.elapsedRealtime() - ageAfterFirst!! >= 100_000)
        rule.onNodeWithText("Air is fresh").assertExists()
        rule.onNodeWithText("583").assertExists()
        rule.onNodeWithText("Measured 2 min ago · next in 3 min").assertExists()

        // A real new CO2 reading arrives
        FakeAqm.tick(newCo2 = 1250); idle()
        rule.onNodeWithText("Open a window").assertExists()
        rule.onNodeWithText("1,250").assertExists()

        // Device screen: change CO2 interval to 1 min -> Config write, read back
        rule.onNodeWithContentDescription("Device settings").performClick(); idle()
        rule.onNodeWithText("Firmware 0.5.1").assertExists()
        rule.onAllNodesWithText("1 min")[1].performClick(); repeat(5) { idle(10) }
        assertEquals(60, FakeAqm.co2Interval)
        assertEquals(60, controller.live.value.config?.co2IntervalS)
        rule.onNodeWithText("Tracks changes faster, but uses more battery than every 5 min.").assertExists()

        // History: Measure CO2 now -> control point 0x02, busy until a new reading
        rule.onNodeWithContentDescription("Back").performClick(); idle()
        rule.onNodeWithText("History").performClick(); idle()
        rule.onNodeWithText("Measure CO₂ now").performClick(); repeat(3) { idle(10) }
        assertEquals(1, FakeAqm.co2NowRequests)
        rule.onNodeWithText("Measuring CO₂…").assertExists()
        FakeAqm.tick(newCo2 = 700); idle()
        rule.onNodeWithText("Measure CO₂ now").assertIsEnabled()

        // Link lost -> back to searching -> AQM advertises -> reconnects and resubscribes
        rule.onNodeWithContentDescription("Back").performClick(); idle()
        FakeAqm.notifyOn = false
        shadowOf(device).simulateGattConnectionChange(8, BluetoothProfile.STATE_DISCONNECTED)
        idle(600)
        assertEquals(Link.SEARCHING, controller.live.value.link)
        rule.onNodeWithText("Last reading", substring = true, ignoreCase = true).assertExists()
        advertise()
        linkUp()
        assertEquals(Link.CONNECTED, controller.live.value.link)
        assertTrue(FakeAqm.notifyOn)

        // Bluetooth turned off while connected: session torn down even without a disconnect callback
        shadowOf(adapter).setEnabled(false)
        rule.runOnUiThread {
            app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF))
        }
        idle(1_500)
        assertEquals(false, controller.bluetoothOn.value)
        assertTrue(controller.live.value.link != Link.CONNECTED)
        rule.onAllNodesWithText("Bluetooth is off")[0].assertExists()

        // ...and back on: scans again
        shadowOf(adapter).setEnabled(true)
        rule.runOnUiThread {
            app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON))
        }
        idle(2_000)
        assertTrue(scanCallbacks().isNotEmpty())

        // Disconnect from the Device screen forgets the AQM
        rule.onNodeWithContentDescription("Device settings").performClick(); idle()
        rule.onNodeWithText("Disconnect").performScrollTo().performClick(); idle(1_500)
        assertNull(controller.saved.value)
        rule.onNodeWithText("Find your AQM").assertExists()
    }

    @Test
    fun bmv080Session() = runBmv080()

    @Test
    @Config(sdk = [31])
    fun bmv080SessionOnAndroid12() = runBmv080()

    private fun runBmv080() {
        FakeAqm.bmv080 = true
        connectFromFindScreen()
        FakeAqm.tick(); idle()
        assertTrue("subscribed to Particles", FakeAqm.pmNotifyOn)
        assertEquals(true, controller.live.value.particlesFitted)
        rule.onNodeWithText("Settling").assertExists()

        FakeAqm.particleReading(42); FakeAqm.tick(); idle()
        rule.onNodeWithText("4.2").assertExists()
        rule.onNodeWithText("PM1 3.1 · PM10 6.3").assertExists()
        rule.onNodeWithText("CO₂, particles and VOCs are all in their good range.").assertExists()

        // Particle interval: Config v2 write and read back
        rule.onNodeWithContentDescription("Device settings").performClick(); idle()
        rule.onNodeWithText("15 min").performScrollTo().performClick(); repeat(5) { idle(10) }
        assertEquals(900, FakeAqm.pmInterval)
        assertEquals(900, controller.live.value.config?.pmIntervalS)
        rule.onNodeWithText("Particles go above 35 µg/m³").assertExists()

        // Alert on a high reading, but not on one taken through a blocked opening
        rule.runOnUiThread { controller.setAlerts(com.aqm.app.logic.AlertSettings(co2 = false, pm = true)) }
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        fun alerts() = shadowOf(nm).allNotifications.filter { it.extras.getString(android.app.Notification.EXTRA_TITLE) == "Lots of particles in the air" }
        FakeAqm.particleReading(900, flags = 0x04); FakeAqm.tick(); idle()
        assertEquals(0, alerts().size)
        rule.onNodeWithText("Blocked?").assertExists()
        rule.onNodeWithContentDescription("Back").performClick(); idle()
        rule.onNodeWithText("Sensor opening blocked?").assertExists()
        FakeAqm.particleReading(520); FakeAqm.tick(); idle()
        assertEquals(1, alerts().size)
        rule.onNodeWithText("Lots of particles").assertExists()

        // Measure particles now -> control point 0x03, busy until the reading arrives
        rule.onNodeWithText("Particles").performClick(); idle()
        rule.onNodeWithText("Measure particles now").performClick(); repeat(3) { idle(10) }
        assertEquals(1, FakeAqm.pmNowRequests)
        rule.onNodeWithText("Measuring particles…").assertExists()
        FakeAqm.particleReading(60); idle()
        rule.onNodeWithText("Measure particles now").assertIsEnabled()
    }

    @Test
    fun bmv080FirmwareWithoutTheSensorHidesParticles() {
        FakeAqm.bmv080 = true
        FakeAqm.pmAnswers = false
        connectFromFindScreen()
        FakeAqm.tick(); idle()
        rule.onNodeWithText("Particles").assertExists() // could still be warming up
        idle(125_000)
        FakeAqm.tick(); rule.mainClock.advanceTimeBy(1_100); idle() // the screen's one-second tick
        assertEquals(0, rule.onAllNodesWithText("Particles").fetchSemanticsNodes().size)
        rule.onNodeWithContentDescription("Device settings").performClick(); idle()
        rule.onNodeWithText("Not detected").assertExists()
    }

    @Test
    fun fahrenheit() {
        connectFromFindScreen()
        FakeAqm.tick(); idle()
        rule.onNodeWithText("25.3").assertExists()
        rule.onNodeWithContentDescription("Device settings").performClick(); idle()
        rule.onNodeWithText("Fahrenheit (°F)").performScrollTo().performClick(); idle()
        rule.onNodeWithContentDescription("Back").performClick(); idle()
        rule.onNodeWithText("77.5").assertExists()
        rule.onNodeWithText("°F").assertExists()
        // Still °C underneath, and the choice survives a restart
        assertEquals(25.3, controller.live.value.measurement!!.tempC!!, 1e-9)
        val again = com.aqm.app.AqmController(app)
        assertEquals(com.aqm.app.logic.TempUnit.FAHRENHEIT, again.tempUnit.value)
    }

    @Test
    fun rejectedConfigShowsTheFirmwareError() {
        connectFromFindScreen()
        FakeAqm.tick(); idle()
        // Firmware refuses any change (as if out of range): app must show the ATT error, not crash
        val before = FakeAqm.co2Interval
        FakeAqm.measInterval = 1
        rule.onNodeWithContentDescription("Device settings").performClick(); idle()
        val bad = controller.live.value.config!!.copy(version = 2, pmIntervalS = 0) // v2 write to a v1 AQM -> 0x0D
        var result: String? = "pending"
        rule.runOnUiThread { controller.setConfig(bad) { result = it } }
        repeat(5) { idle(10) }
        assertTrue(result, result!!.contains("0x0D"))
        assertEquals(before, FakeAqm.co2Interval)
        assertEquals(1, controller.live.value.config?.version)
    }

    @Test
    fun alertFiresAndServiceKeepsAppConnected() {
        connectFromFindScreen()
        FakeAqm.tick(); idle()
        rule.runOnUiThread { controller.setAlerts(com.aqm.app.logic.AlertSettings(co2 = true)) }
        idle()
        // foreground service requested while the app is visible
        val started = shadowOf(app).nextStartedService
        assertNotNull("service started", started)
        assertEquals(com.aqm.app.AqmService::class.java.name, started.component?.className)
        // the service goes foreground with the "connected" notification
        val svc = org.robolectric.Robolectric.buildService(com.aqm.app.AqmService::class.java, started).create().startCommand(0, 1).get()
        val fg = shadowOf(svc).lastForegroundNotification
        assertNotNull(fg)
        assertEquals("AQM-09E5 connected", fg.extras.getString(android.app.Notification.EXTRA_TITLE))
        // CO2 crosses 1,200 ppm: one alert, not repeated while it stays high
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        FakeAqm.tick(newCo2 = 1300); idle()
        FakeAqm.tick(); idle()
        val alerts = shadowOf(nm).allNotifications.filter { it.extras.getString(android.app.Notification.EXTRA_TITLE) == "Time to open a window" }
        assertEquals(1, alerts.size)
        assertEquals("CO₂ is 1,300 ppm at AQM-09E5.", alerts[0].extras.getString(android.app.Notification.EXTRA_TEXT))
        // turning alerts off stops the service
        rule.runOnUiThread { controller.setAlerts(com.aqm.app.logic.AlertSettings()) }
        idle()
        assertNotNull(shadowOf(app).nextStoppedService)
    }
}
