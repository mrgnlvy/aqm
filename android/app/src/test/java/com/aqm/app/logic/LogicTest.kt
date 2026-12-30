package com.aqm.app.logic

import com.aqm.app.protocol.Config
import com.aqm.app.protocol.Measurement
import com.aqm.app.protocol.Particles
import com.aqm.app.protocol.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LogicTest {
    private val us = Locale.US

    private fun meas(
        co2: Int? = 583,
        voc: Int? = 102,
        temp: Double? = 23.5,
        rh: Double? = 45.0,
        batt: Int? = null,
        co2New: Boolean = false,
        usb: Boolean = true,
        raw: Int? = 29000, // SGP40 answering; index null + raw valid = still learning
    ): Measurement {
        var f = 0
        if (temp != null) f = f or Measurement.F_TRH_VALID
        if (voc != null) f = f or Measurement.F_VOC_INDEX_VALID
        if (raw != null) f = f or Measurement.F_VOC_RAW_VALID
        if (co2 != null) f = f or Measurement.F_CO2_VALID
        if (co2New) f = f or Measurement.F_CO2_NEW
        if (batt != null) f = f or Measurement.F_BATT_VALID
        if (usb) f = f or Measurement.F_USB_POWER
        return Measurement(1, f, 1, 0, temp, rh, voc, raw, co2, batt)
    }

    private fun status(uptime: Long, usb: Boolean = false, co2Age: Int? = null, pct: Int? = null) =
        Status(1, 0x0F, pct, (if (usb) Status.F_USB_POWER else 0) or Status.F_RAIL_ON, uptime, 1, 0, co2Age)

    // ---- ratings / verdicts -------------------------------------------------

    @Test
    fun co2Ratings() {
        assertEquals(Rating(Level.GOOD, "Fresh"), Ratings.co2(799))
        assertEquals(Rating(Level.MODERATE, "Stuffy"), Ratings.co2(800))
        assertEquals(Rating(Level.MODERATE, "Stuffy"), Ratings.co2(1199))
        assertEquals(Rating(Level.POOR, "High"), Ratings.co2(1200))
    }

    @Test
    fun otherRatings() {
        assertEquals(Level.GOOD, Ratings.pm25(9.0).level)
        assertEquals(Level.MODERATE, Ratings.pm25(9.1).level)
        assertEquals(Level.MODERATE, Ratings.pm25(35.0).level)
        assertEquals(Level.POOR, Ratings.pm25(35.1).level)
        assertEquals("Fresher", Ratings.voc(69).word)
        assertEquals("Usual", Ratings.voc(70).word)
        assertEquals("Usual", Ratings.voc(150).word)
        assertEquals("Elevated", Ratings.voc(151).word)
        assertEquals("High", Ratings.voc(251).word)
        assertEquals("Dry", Ratings.humidity(29.9).word)
        assertEquals("Comfy", Ratings.humidity(39.0).word)
        assertEquals("Humid", Ratings.humidity(60.1).word)
    }

    @Test
    fun verdictFresh() {
        val v = Verdicts.of(VerdictInput(583, 4.0, 102, warmingUp = false, particlesFitted = true), us)
        assertEquals(Level.GOOD, v.level)
        assertEquals("Air is fresh", v.title)
        assertEquals("CO₂, particles and VOCs are all in their good range.", v.body)
        assertEquals("Right now", v.eyebrow)
        val noPm = Verdicts.of(VerdictInput(583, null, 102, warmingUp = false, particlesFitted = false), us)
        assertEquals("CO₂ and VOCs are both in their good range.", noPm.body)
        val co2Only = Verdicts.of(VerdictInput(583, null, null, warmingUp = false, particlesFitted = false, live = false), us)
        assertEquals("CO₂ is in its good range.", co2Only.body)
        assertEquals("Last reading", co2Only.eyebrow)
    }

    @Test
    fun verdictStuffyAndHigh() {
        val s = Verdicts.of(VerdictInput(1040, null, 102, false, false, co2MinutesAboveStuffy = 40), us)
        assertEquals("Getting stuffy", s.title)
        assertEquals("CO₂ has been above 800 ppm for 40 minutes. Opening a door or window for a few minutes will bring it down.", s.body)
        val s2 = Verdicts.of(VerdictInput(1040, null, 102, false, false, co2MinutesAboveStuffy = 3), us)
        assertTrue(s2.body.startsWith("CO₂ is 1,040 ppm."))
        val h = Verdicts.of(VerdictInput(1640, null, 102, false, false, co2MinutesAboveHigh = 20), us)
        assertEquals(Level.POOR, h.level)
        assertEquals("Open a window", h.title)
        assertEquals("CO₂ has been above 1,200 ppm for 20 minutes. Let some fresh air in.", h.body)
        val h2 = Verdicts.of(VerdictInput(1640, null, 102, false, false, co2MinutesAboveHigh = 150), us)
        assertTrue(h2.body.contains("for 3 hours"))
    }

    @Test
    fun verdictPriorityAndWarmup() {
        // PM poor beats CO2 moderate
        assertEquals("Lots of particles", Verdicts.of(VerdictInput(900, 50.0, 100, false, true), us).title)
        // CO2 wins a tie
        assertEquals("Getting stuffy", Verdicts.of(VerdictInput(900, 20.0, 200, false, true), us).title)
        assertEquals("More VOCs than usual", Verdicts.of(VerdictInput(600, 3.0, 200, false, true), us).title)
        assertEquals("Warming up", Verdicts.of(VerdictInput(null, null, null, true, false), us).title)
        assertEquals("Waiting for readings", Verdicts.of(VerdictInput(null, null, null, false, false), us).title)
    }

    // ---- live state + warm-up ----------------------------------------------

    @Test
    fun warmupOnBatteryFromUptime() {
        var s = Live.connected(Live.connecting(LiveState(), "AQM-09E5", "CA:9D:59:74:09:E5"), false, 100_000)
        s = Live.onStatus(s, status(uptime = 20), now = 100_000)
        s = Live.onMeasurement(s, meas(co2 = null, voc = null), now = 100_000)
        val w = Warmups.of(s, now = 100_000)
        assertTrue(w.active)
        assertEquals(20, w.onForS)
        assertEquals(0, w.co2!!.secondsLeft)          // 13 s typical: any moment now
        assertEquals(100, w.voc!!.secondsLeft)        // "About 1:40 left"
        assertEquals(20f / 120f, w.voc!!.fraction!!, 1e-4f)
        assertNull(w.pm)
    }

    @Test
    fun warmupOnUsbUsesClues() {
        var s = Live.connected(LiveState(), false, 0)
        s = Live.onStatus(s, status(uptime = 5000, usb = true), now = 0)
        s = Live.onMeasurement(s, meas(co2 = null, voc = null), now = 1000)
        var w = Warmups.of(s, 1000)
        assertNull(w.onForS)
        assertNull(w.voc!!.fraction) // unknown: indeterminate
        // First CO2 arrives: on-time is now known (~13 s earlier)
        s = Live.onMeasurement(s, meas(co2 = 600, co2New = true, voc = null), now = 10_000)
        w = Warmups.of(s, 10_000)
        assertEquals(13, w.onForS)
        assertNull(w.co2)
        assertEquals(107, w.voc!!.secondsLeft)
        // VOC alive at ~45 s, still settling until 120 s
        s = Live.onMeasurement(s, meas(co2 = 600, voc = 30), now = 42_000)
        assertNotNull(Warmups.of(s, 42_000).voc)
        assertFalse(Warmups.of(s, 120_000).active)
    }

    @Test
    fun noWarmupWhenConnectingLater() {
        var s = Live.connected(LiveState(), false, 50_000)
        s = Live.onStatus(s, status(uptime = 4000, co2Age = 100), now = 50_000)
        s = Live.onMeasurement(s, meas(), now = 50_000)
        assertFalse(Warmups.of(s, 50_000).active)
        assertEquals(50_000L - 100_000L, s.co2At)
    }

    @Test
    fun co2OffIsNotWarmup() {
        var s = Live.connected(LiveState(config = Config(1, 1, 0)), false, 0)
        s = Live.onMeasurement(s, meas(co2 = null), now = 0)
        assertNull(Warmups.of(s, 0).co2)
    }

    @Test
    fun particlesWarmup() {
        var s = Live.connected(LiveState(), true, 10_000)
        s = Live.onStatus(s, status(uptime = 10), now = 10_000)
        s = Live.onMeasurement(s, meas(), now = 10_000)
        assertEquals(20, Warmups.of(s, 10_000).pm!!.secondsLeft)
        s = Live.onParticles(s, Particles(1, Particles.F_PM_VALID or Particles.F_PM_NEW, 1, 0, 3.0, 4.0, 6.0, 0, 60), 40_000)
        assertNull(Warmups.of(s, 40_000).pm)
    }

    @Test
    fun co2RequestClearsOnNewReading() {
        var s = Live.connected(LiveState(), false, 0).copy(co2RequestedAt = 5)
        s = Live.onMeasurement(s, meas(), 10)
        assertEquals(5L, s.co2RequestedAt)
        s = Live.onMeasurement(s, meas(co2New = true), 20)
        assertNull(s.co2RequestedAt)
        assertEquals(20L, s.co2At)
    }

    @Test
    fun failedSensorIsNotWarmup() {
        // SGP40 not answering (raw invalid) and no CO2 a minute after connecting: a fault, not warm-up
        var s = Live.connected(LiveState(), false, 0)
        s = Live.onStatus(s, status(uptime = 4000, usb = true), now = 0)
        val dead = Measurement(1, Measurement.F_TRH_VALID, 1, 0, 23.0, 40.0, null, null, null, null)
        s = Live.onMeasurement(s, dead, now = 1_000)
        assertNull(Warmups.of(s, 1_000).voc)       // no raw signal: not "learning"
        assertNotNull(Warmups.of(s, 1_000).co2)    // CO2 may still be coming...
        assertNull(Warmups.of(s, 61_000).co2)      // ...but not after a minute
        assertFalse(Warmups.of(s, 61_000).active)
    }

    @Test
    fun vocGlitchDoesNotFakeARestart() {
        var s = Live.connected(LiveState(), false, 0)
        s = Live.onStatus(s, status(uptime = 4000, usb = true), now = 0)
        s = Live.onMeasurement(s, meas(), now = 1_000)
        // one failed SGP40 read clears raw and index together
        s = Live.onMeasurement(s, Measurement(1, Measurement.F_TRH_VALID or Measurement.F_CO2_VALID, 2, 0, 23.0, 40.0, null, null, 583, null), now = 2_000)
        s = Live.onMeasurement(s, meas(), now = 3_000)
        assertNull(s.sensorsOnAt)
        assertFalse(Warmups.of(s, 3_000).active)
    }

    @Test
    fun measureNowRequestTimesOut() {
        val s = LiveState(co2RequestedAt = 1_000)
        assertTrue(s.co2Pending(30_999))
        assertFalse(s.co2Pending(31_000))
        assertFalse(LiveState().pmPending(0))
    }

    @Test
    fun batteryPercentNeedsBattery() {
        var s = LiveState(batteryLevel = 0)
        s = Live.onMeasurement(s, meas(batt = null), 0)
        assertNull(s.batteryPercent) // no battery fitted: BAS says 0, ignore it
        s = Live.onStatus(Live.onMeasurement(s, meas(batt = 3900), 0), status(100, pct = 78), 0)
        assertEquals(78, s.batteryPercent)
    }

    // ---- particles ----------------------------------------------------------

    private fun pm(flags: Int, period: Int = 300) = Particles(1, flags, 1, 0, 3.0, 4.0, 6.0, 0, period)

    @Test
    fun currentPm25IgnoresBlockedAndOldReadings() {
        val s = LiveState(particlesFitted = true, particles = pm(Particles.F_PM_VALID), particlesAt = 0)
        assertEquals(4.0, s.currentPm25(60_000)!!, 0.0)
        assertNull(s.currentPm25(16 * 60_000L)) // measurement stopped
        assertEquals(4.0, s.copy(config = Config(2, 1, 300, 3600)).currentPm25(60 * 60_000L)!!, 0.0) // hourly: still current
        assertNull(s.copy(particles = pm(Particles.F_PM_VALID or Particles.F_OBSTRUCTED)).currentPm25(0))
        assertNull(s.copy(particles = pm(Particles.F_PM_VALID or Particles.F_WARMING_UP)).currentPm25(0))
        assertNull(s.copy(particlesFitted = false).currentPm25(0))
    }

    @Test
    fun missingBmv080IsNotShown() {
        val s = LiveState(particlesFitted = true, connectedAt = 0, status = status(4000), particles = pm(0))
        assertTrue(s.showParticles(119_000))
        assertFalse(s.showParticles(120_000))
        assertTrue(s.copy(config = Config(2, 1, 300, 0)).showParticles(120_000)) // off, not missing
        assertTrue(s.copy(particles = pm(Particles.F_PM_VALID)).showParticles(120_000))
        assertFalse(LiveState(particlesFitted = false).showParticles(0))
    }

    // ---- temperature --------------------------------------------------------

    @Test
    fun tempUnits() {
        assertEquals(32.0, TempUnit.FAHRENHEIT.fromC(0.0), 1e-9)
        assertEquals(-40.0, TempUnit.FAHRENHEIT.fromC(-40.0), 1e-9)
        assertEquals(77.54, TempUnit.FAHRENHEIT.fromC(25.3), 1e-9)
        assertEquals(25.3, TempUnit.CELSIUS.fromC(25.3), 0.0)
        assertEquals("°F", Metric.TEMP.unitIn(TempUnit.FAHRENHEIT))
        assertEquals("ppm", Metric.CO2.unitIn(TempUnit.FAHRENHEIT))
    }

    @Test
    fun temperatureSettlesAfterStartup() {
        var s = Live.connected(LiveState(), false, 0)
        s = Live.onStatus(s, status(uptime = 60), now = 0)
        s = Live.onMeasurement(s, meas(), now = 0)
        assertTrue(Warmups.of(s, 0).tempSettling)
        assertFalse(Warmups.of(s, 120_000).active) // the other sensors are done...
        assertTrue(Warmups.of(s, 120_000).tempSettling) // ...the temperature isn't
        assertFalse(Warmups.of(s, 20 * 60_000L).tempSettling)
        // On for an unknown time (connected later): no hint
        s = Live.onStatus(Live.connected(LiveState(), false, 0), status(uptime = 4000), now = 0)
        assertFalse(Warmups.of(Live.onMeasurement(s, meas(), 0), 0).tempSettling)
    }

    // ---- formatting ---------------------------------------------------------

    @Test
    fun formats() {
        assertEquals("just now", Format.ago(2))
        assertEquals("12 s ago", Format.ago(12))
        assertEquals("2 min ago", Format.ago(150))
        assertEquals("1:40", Format.left(100))
        assertEquals("9 s", Format.left(9))
        assertEquals("in 3 min", Format.inTime(170))
        assertEquals("any moment", Format.inTime(0))
        assertEquals("every 5 min", Format.every(300))
        assertEquals("every second", Format.every(1))
        assertEquals("every minute", Format.every(60))
        assertEquals("off", Format.every(0))
        assertEquals("about 20 minutes", Format.duration(20 * 60_000L))
        assertEquals("about an hour", Format.duration(70 * 60_000L))
        assertEquals("about 11 hours", Format.duration(11 * 3_600_000L))
        assertEquals("+0.4", Format.signed(0.4, us))
        assertEquals("1,300", Format.int(1300, us))
        assertEquals("4.5", Verdicts.formatPm(4.5, us))
        assertEquals("52", Verdicts.formatPm(52.3, us))
    }

    // ---- alerts / scan limiter ---------------------------------------------

    @Test
    fun co2AlertHysteresis() {
        val a = AlertLogic()
        val on = AlertSettings()
        assertEquals(emptyList<AlertKind>(), a.onReadings(on, 1150, null, null, true))
        assertEquals(listOf(AlertKind.CO2_HIGH), a.onReadings(on, 1200, null, null, true))
        assertEquals(emptyList<AlertKind>(), a.onReadings(on, 1300, null, null, true))
        assertEquals(emptyList<AlertKind>(), a.onReadings(on, 1150, null, null, true)) // still above re-arm
        assertEquals(emptyList<AlertKind>(), a.onReadings(on, 1099, null, null, true))
        assertEquals(listOf(AlertKind.CO2_HIGH), a.onReadings(on, 1250, null, null, true))
    }

    @Test
    fun pmAndBatteryAlerts() {
        val a = AlertLogic()
        val s = AlertSettings(co2 = false, pm = true, battery = true)
        assertEquals(emptyList<AlertKind>(), a.onReadings(s, 2000, 35.0, 50, false))
        assertEquals(listOf(AlertKind.PM_HIGH), a.onReadings(s, null, 35.1, 50, false))
        assertEquals(listOf(AlertKind.BATTERY_LOW), a.onReadings(s, null, 36.0, 15, false))
        assertEquals(emptyList<AlertKind>(), a.onReadings(s, null, 36.0, 19, false))
        assertEquals(emptyList<AlertKind>(), a.onReadings(s, null, 36.0, 20, false)) // re-armed
        assertEquals(listOf(AlertKind.BATTERY_LOW), a.onReadings(s, null, 36.0, 14, false))
        assertEquals(emptyList<AlertKind>(), a.onReadings(s, null, 36.0, 5, true)) // on USB: no battery alerts
    }

    @Test
    fun scanLimiter() {
        val l = ScanLimiter()
        repeat(4) { i -> assertEquals(0L, l.waitMs(i * 1000L)); l.record(i * 1000L) }
        assertEquals(26_000L, l.waitMs(4000))
        assertEquals(0L, l.waitMs(30_000))
    }
}
