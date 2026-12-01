package com.aqm.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.aqm.app.ble.Found
import com.aqm.app.ble.ScanUi
import com.aqm.app.logic.AlertSettings
import com.aqm.app.logic.HistoryRow
import com.aqm.app.logic.Link
import com.aqm.app.logic.LiveState
import com.aqm.app.logic.Metric
import com.aqm.app.logic.Span
import com.aqm.app.protocol.Config
import com.aqm.app.protocol.Measurement
import com.aqm.app.protocol.Particles
import com.aqm.app.protocol.Status

/** Fake data for Android Studio's preview pane and the screenshot tests. Not used by the app. */
internal object Fake {
    const val NOW = 10_000_000L                // elapsedRealtime
    const val WALL = 1_792_065_600_000L        // 2026-10-15 12:00 UTC

    private const val ALL = Measurement.F_TRH_VALID or Measurement.F_VOC_RAW_VALID or Measurement.F_VOC_INDEX_VALID or
        Measurement.F_CO2_VALID or Measurement.F_BATT_VALID or Measurement.F_TIME_SYNCED

    val measurement = Measurement(1, ALL, 1234, WALL / 1000, 25.3, 39.0, 102, 29577, 583, 3850)

    val live = LiveState(
        link = Link.CONNECTED,
        name = "AQM-09E5",
        address = "CA:9D:59:74:09:E5",
        firmware = "0.5.1+0",
        measurement = measurement,
        measurementAt = NOW - 2_000,
        status = Status(1, 0x1F, 78, Status.F_TIME_SYNCED or Status.F_RAIL_ON, 3_600, 1, 0, 120),
        statusAt = NOW - 5_000,
        config = Config(1, 1, 300),
        particlesFitted = true,
        particles = Particles(1, Particles.F_PM_VALID, 1200, WALL / 1000, 3.1, 4.2, 6.0, 20, 60),
        particlesAt = NOW - 20_000,
        batteryLevel = 78,
        co2At = NOW - 120_000,
    )

    val warming = live.copy(
        measurement = Measurement(1, Measurement.F_TRH_VALID or Measurement.F_VOC_RAW_VALID or Measurement.F_TIME_SYNCED, 20, WALL / 1000, 25.3, 39.0, null, 29000, null, null),
        particles = Particles(1, Particles.F_WARMING_UP, 20, WALL / 1000, null, null, null, 0, 60),
        sensorsOnAt = NOW - 20_000,
        co2At = null,
    )

    /** A day like the mockup's: stuffy overnight, window opened in the morning. */
    val history: List<HistoryRow> = (0 until 24 * 60).map { i ->
        val t = WALL - (24 * 60 - i) * 60_000L
        val h = i / 60.0 // hours since 12:00 yesterday
        val co2 = when {
            h < 8 -> 620 + (h * 20).toInt()
            h < 19 -> 800 + ((h - 8) * 45).toInt()
            h < 19.4 -> 1000
            else -> 600 - ((h - 19.4) * 10).toInt()
        }
        HistoryRow(
            tMs = t,
            co2 = if (i % 5 == 0) co2 else null,
            voc = 95 + (i % 37) / 3,
            tempC = 22.0 + 2.0 * kotlin.math.sin(h / 24 * 2 * Math.PI),
            rh = 40.0 + (i % 50) / 10.0,
            pm25 = if (i % 5 == 0) 3.0 + (i % 7) else null,
        )
    }
}

@Preview(name = "Now", widthDp = 390, heightDp = 844, showBackground = true)
@Composable
private fun NowPreview() {
    AqmTheme {
        NowScreen(Fake.live, Fake.history, Fake.NOW, Fake.WALL, true, null, {}, {}, {})
    }
}

@Preview(name = "Warming up", widthDp = 390, heightDp = 844, showBackground = true)
@Composable
private fun WarmingPreview() {
    AqmTheme {
        NowScreen(Fake.warming, emptyList(), Fake.NOW, Fake.WALL, true, null, {}, {}, {})
    }
}

@Preview(name = "History", widthDp = 390, heightDp = 844, showBackground = true)
@Composable
private fun HistoryPreview() {
    AqmTheme {
        HistoryScreen(Metric.CO2, {}, Span.DAY, {}, Fake.live, Fake.history, Fake.NOW, Fake.WALL, null, {}, {}, {})
    }
}

@Preview(name = "Device", widthDp = 390, heightDp = 844, showBackground = true)
@Composable
private fun DevicePreview() {
    AqmTheme {
        DeviceScreen(Fake.live, Fake.NOW, AlertSettings(co2 = true, pm = true), "0.1.0", {}, { _, _ -> }, {}, {}, {})
    }
}

@Preview(name = "Connect", widthDp = 390, heightDp = 844, showBackground = true)
@Composable
private fun ConnectPreview() {
    AqmTheme {
        ConnectScreen(
            ScanUi(scanning = true, devices = listOf(Found("AQM-09E5", "CA:9D:59:74:09:E5", -52, 0))),
            Blocker.NONE, 3, {}, {},
        )
    }
}
