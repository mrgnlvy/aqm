package com.aqm.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID

class ProtocolTest {
    private fun bytes(hex: String): ByteArray =
        hex.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun uuidsMatchFirmwareHeader() {
        assertEquals(UUID.fromString("2df60001-74eb-4f6d-9f8f-0689bcfd88cb"), AqmProtocol.SERVICE)
        assertEquals(UUID.fromString("2df60002-74eb-4f6d-9f8f-0689bcfd88cb"), AqmProtocol.MEASUREMENT)
        assertEquals(UUID.fromString("2df60003-74eb-4f6d-9f8f-0689bcfd88cb"), AqmProtocol.STATUS)
        assertEquals(UUID.fromString("2df60004-74eb-4f6d-9f8f-0689bcfd88cb"), AqmProtocol.CONFIG)
        assertEquals(UUID.fromString("2df60005-74eb-4f6d-9f8f-0689bcfd88cb"), AqmProtocol.CONTROL_POINT)
        assertEquals(UUID.fromString("2df60006-74eb-4f6d-9f8f-0689bcfd88cb"), AqmProtocol.PARTICLES)
        assertEquals(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), AqmProtocol.CCCD)
        assertEquals(UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb"), AqmProtocol.BATTERY_LEVEL)
        assertEquals(UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb"), AqmProtocol.FIRMWARE_REVISION)
    }

    /** The worked example from the protocol doc. */
    @Test
    fun measurementWorkedExample() {
        val m = Measurement.decode(bytes("01 EF D2 04 40 C0 D0 6A 2E 09 94 11 66 00 89 73 47 02 0A 0F"))
        assertEquals(1, m.version)
        assertEquals(0xEF, m.flags)
        assertEquals(1234, m.seq)
        assertEquals(1792065600L, m.timestamp)
        assertEquals(23.50, m.tempC!!, 1e-9)
        assertEquals(45.00, m.humidity!!, 1e-9)
        assertEquals(102, m.vocIndex)
        assertEquals(29577, m.vocRaw)
        assertEquals(583, m.co2Ppm)
        assertEquals(3850, m.batteryMv)
        assertFalse(m.co2New)
        assertTrue(m.timeSynced)
        assertTrue(m.usbPower)
        assertFalse(m.newerThanApp)
    }

    @Test
    fun measurementInvalidFieldsAreNull() {
        // flags 0x82: VOC raw valid + USB, nothing else; negative temperature bytes present but invalid
        val m = Measurement.decode(bytes("01 82 01 00 0A 00 00 00 38 FF 10 27 00 00 10 27 00 00 00 00"))
        assertNull(m.tempC)
        assertNull(m.humidity)
        assertNull(m.vocIndex)
        assertEquals(10000, m.vocRaw)
        assertNull(m.co2Ppm)
        assertNull(m.batteryMv)
        assertFalse(m.timeSynced)
        assertEquals(10L, m.timestamp)
    }

    @Test
    fun negativeTemperature() {
        val b = bytes("01 01 00 00 00 00 00 00 38 FF 00 00 00 00 00 00 00 00 00 00") // 0xFF38 = -200
        assertEquals(-2.00, Measurement.decode(b).tempC!!, 1e-9)
    }

    @Test
    fun measurementRejectsShortOrVersionZero() {
        try { Measurement.decode(ByteArray(19) { 1 }); fail() } catch (e: ProtocolException) { }
        try { Measurement.decode(ByteArray(20)); fail() } catch (e: ProtocolException) { }
    }

    @Test
    fun measurementAcceptsLongerAndNewer() {
        val b = bytes("03 08 00 00 00 00 00 00 00 00 00 00 00 00 00 00 47 02 00 00 FF FF")
        val m = Measurement.decode(b)
        assertEquals(583, m.co2Ppm)
        assertTrue(m.newerThanApp)
    }

    @Test
    fun status() {
        // v1, sensors 0x0F, 78 %, flags USB|synced|rail, uptime 3600, reset 0x1, i2c 2, co2 age 120
        val s = Status.decode(bytes("01 0F 4E 07 10 0E 00 00 01 00 00 00 02 00 78 00"))
        assertTrue(s.sensorOk(Status.SENSOR_SHT4X))
        assertTrue(s.sensorOk(Status.SENSOR_MAX17048))
        assertFalse(s.sensorOk(Status.SENSOR_BMV080))
        assertEquals(78, s.batteryPercent)
        assertTrue(s.usbPower && s.timeSynced && s.railOn)
        assertEquals(3600L, s.uptimeS)
        assertEquals(1L, s.resetReason)
        assertEquals(2, s.i2cErrors)
        assertEquals(120, s.co2AgeS)
    }

    @Test
    fun statusUnknowns() {
        val s = Status.decode(bytes("01 00 FF 00 05 00 00 00 00 00 00 00 00 00 FF FF"))
        assertNull(s.batteryPercent)
        assertNull(s.co2AgeS)
        assertFalse(s.railOn)
    }

    @Test
    fun configV1RoundTrip() {
        val c = Config.decode(bytes("01 00 01 00 2C 01"))
        assertEquals(Config(1, 1, 300, null), c)
        assertArrayEquals(bytes("01 00 3C 00 00 00"), c.copy(measIntervalS = 60, co2IntervalS = 0).encode())
        assertArrayEquals(bytes("01 00 01 00 2C 01"), c.encode())
    }

    @Test
    fun configV2RoundTrip() {
        val c = Config.decode(bytes("02 00 01 00 2C 01 3C 00"))
        assertEquals(Config(2, 1, 300, 60), c)
        assertArrayEquals(bytes("02 00 05 00 3C 00 00 00"), c.copy(measIntervalS = 5, co2IntervalS = 60, pmIntervalS = 0).encode())
    }

    @Test
    fun configRangeChecks() {
        assertNull(Config(1, 1, 0).problem())
        assertNull(Config(1, 3600, 3600).problem())
        assertTrue(Config(1, 0, 300).problem() != null)
        assertTrue(Config(1, 3601, 300).problem() != null)
        assertTrue(Config(1, 1, 9).problem() != null)
        assertTrue(Config(2, 1, 300, 29).problem() != null)
        assertNull(Config(2, 1, 300, 0).problem())
        try { Config(1, 1, 5).encode(); fail() } catch (e: IllegalArgumentException) { }
    }

    @Test
    fun controlPoint() {
        // Doc example: SET_TIME 1792065600 = 2026-10-15 12:00 UTC
        assertArrayEquals(bytes("01 40 C0 D0 6A"), ControlPoint.setTime(1792065600L))
        assertArrayEquals(bytes("02"), ControlPoint.co2Now())
        assertArrayEquals(bytes("03"), ControlPoint.pmNow())
    }

    @Test
    fun particles() {
        // valid + new, seq 7, ts 100, PM1 3.2, PM2.5 4.5, PM10 6.1, age 2, period 60
        val p = Particles.decode(bytes("01 03 07 00 64 00 00 00 20 00 2D 00 3D 00 02 00 3C 00 00 00"))
        assertTrue(p.valid && p.isNew)
        assertFalse(p.warmingUp || p.obstructed || p.outOfRange)
        assertEquals(3.2, p.pm1!!, 1e-9)
        assertEquals(4.5, p.pm25!!, 1e-9)
        assertEquals(6.1, p.pm10!!, 1e-9)
        assertEquals(2, p.ageS)
        assertEquals(60, p.periodS)
        val w = Particles.decode(bytes("01 10 07 00 64 00 00 00 20 00 2D 00 3D 00 02 00 3C 00 00 00"))
        assertTrue(w.warmingUp)
        assertNull(w.pm25)
    }

    @Test
    fun batteryLevel() {
        assertEquals(78, decodeBatteryLevel(bytes("4E")))
        assertNull(decodeBatteryLevel(ByteArray(0)))
        assertNull(decodeBatteryLevel(bytes("FF")))
    }

    @Test
    fun attErrors() {
        assertTrue(AqmProtocol.attErrorText(0x13).contains("0x13"))
        assertTrue(AqmProtocol.attErrorText(0x80).contains("0x80"))
    }
}
