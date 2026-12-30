package com.aqm.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aqm.app.ble.Found
import com.aqm.app.ble.ScanUi
import com.aqm.app.logic.AlertSettings
import com.aqm.app.logic.HistoryRow
import com.aqm.app.logic.Metric
import com.aqm.app.logic.Span
import com.aqm.app.logic.TempUnit
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Renders each screen with fake data to PNGs (Robolectric native graphics) for a visual check. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class ScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String, content: @Composable () -> Unit) {
        rule.setContent { AqmTheme { content() } }
        rule.mainClock.advanceTimeBy(2_000)
        rule.waitForIdle()
        val root = rule.activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        val f = File("build/screenshots/$name.png") // app/build/screenshots when run from Gradle
        f.parentFile!!.mkdirs()
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val stuffyHistory: List<HistoryRow> = (0 until 120).map { i ->
        val t = Fake.WALL - (120 - i) * 60_000L
        HistoryRow(t, co2 = if (i % 5 == 0) (650 + i * 4) else null, voc = 110, tempC = 23.0, rh = 45.0)
    }

    @Test fun connectList() = shot("01_connect") {
        ConnectScreen(ScanUi(true, listOf(Found("AQM-09E5", "CA:9D:59:74:09:E5", -52, 0))), Blocker.NONE, 3, {}, {})
    }

    @Test fun connectPermission() = shot("02_connect_permission") {
        ConnectScreen(ScanUi(), Blocker.PERMISSION, 0, {}, {})
    }

    @Test fun nowFresh() = shot("03_now_fresh") {
        NowScreen(Fake.live, Fake.history, Fake.NOW, Fake.WALL, true, null, {}, {}, {})
    }

    @Test fun nowNoParticles() = shot("04_now_firmware_0_5_1") {
        NowScreen(Fake.live.copy(particlesFitted = false, particles = null), Fake.history, Fake.NOW, Fake.WALL, true, null, {}, {}, {})
    }

    @Test fun nowStuffy() = shot("05_now_stuffy") {
        val m = Fake.measurement.copy(co2Ppm = 1126)
        NowScreen(Fake.live.copy(measurement = m, particlesFitted = false, particles = null), stuffyHistory, Fake.NOW, Fake.WALL, true, null, {}, {}, {})
    }

    @Test fun nowWarming() = shot("06_now_warming") {
        NowScreen(Fake.warming, emptyList(), Fake.NOW, Fake.WALL, true, null, {}, {}, {})
    }

    @Test fun nowSearchingBtOff() = shot("07_now_bluetooth_off") {
        NowScreen(
            Fake.live.copy(link = com.aqm.app.logic.Link.SEARCHING, measurementAt = Fake.NOW - 300_000),
            Fake.history, Fake.NOW, Fake.WALL, false,
            "Bluetooth is off" to "Turn it on to reconnect to AQM-09E5.", {}, {}, {},
        )
    }

    @Test fun historyCo2Day() = shot("08_history_co2_day") {
        HistoryScreen(Metric.CO2, {}, Span.DAY, {}, Fake.live, Fake.history, Fake.NOW, Fake.WALL, null, {}, {}, {})
    }

    @Test fun historyTempWeek() = shot("09_history_temp_week") {
        HistoryScreen(Metric.TEMP, {}, Span.WEEK, {}, Fake.live, Fake.history, Fake.NOW, Fake.WALL, null, {}, {}, {})
    }

    @Test fun historyEmpty() = shot("10_history_empty") {
        HistoryScreen(Metric.VOC, {}, Span.DAY, {}, Fake.live.copy(particlesFitted = false), emptyList(), Fake.NOW, Fake.WALL, null, {}, {}, {})
    }

    @Test fun nowFahrenheit() = shot("12_now_fahrenheit") {
        NowScreen(Fake.live, Fake.history, Fake.NOW, Fake.WALL, true, null, {}, {}, {}, TempUnit.FAHRENHEIT)
    }

    @Test fun historyTempFahrenheit() = shot("13_history_temp_day_fahrenheit") {
        HistoryScreen(Metric.TEMP, {}, Span.DAY, {}, Fake.live, Fake.history, Fake.NOW, Fake.WALL, null, {}, {}, {}, TempUnit.FAHRENHEIT)
    }

    @Test fun historyParticles() = shot("14_history_particles_day") {
        HistoryScreen(Metric.PM25, {}, Span.DAY, {}, Fake.live, Fake.history, Fake.NOW, Fake.WALL, null, {}, {}, {})
    }

    @Test
    @Config(qualifiers = "w390dp-h1400dp-xhdpi")
    fun deviceBmv080() = shot("15_device_bmv080") {
        DeviceScreen(
            Fake.live.copy(config = com.aqm.app.protocol.Config(2, 1, 300, 300)), Fake.NOW, AlertSettings(co2 = true), "0.2.0",
            {}, { _, _ -> }, {}, {}, {}, TempUnit.FAHRENHEIT, {},
        )
    }

    @Test fun nowBlocked() = shot("16_now_particles_blocked") {
        val p = Fake.live.particles!!
        NowScreen(Fake.live.copy(particles = p.copy(flags = p.flags or com.aqm.app.protocol.Particles.F_OBSTRUCTED)), Fake.history, Fake.NOW, Fake.WALL, true, null, {}, {}, {})
    }

    @Test fun device() = shot("11_device") {
        DeviceScreen(Fake.live.copy(particlesFitted = false, particles = null), Fake.NOW, AlertSettings(co2 = true), "0.2.0", {}, { _, _ -> }, {}, {}, {})
    }
}
