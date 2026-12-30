package com.aqm.app.protocol

import java.util.Locale
import java.util.UUID

/*
 * AQM BLE protocol v1, mirrored from firmware app/src/aqm_ble_protocol.h.
 * All multi-byte fields are little-endian; every value fits in 20 bytes.
 *
 * Versioning rule used by this app: layouts only ever grow (fields keep their
 * offsets, new ones are appended), so a value is decoded whenever it is long
 * enough, whatever its version byte. A version above KNOWN_VERSION only sets
 * [newerThanApp] so the UI can suggest updating the app.
 */
object AqmProtocol {
    const val KNOWN_VERSION = 2 // 1 = firmware 0.5.x; 2 = Config v2 (BMV080, planned)

    private fun aqm(n: Int): UUID =
        UUID.fromString(String.format(Locale.ROOT, "2df6%04x-74eb-4f6d-9f8f-0689bcfd88cb", n))

    private fun sig(n: Int): UUID =
        UUID.fromString(String.format(Locale.ROOT, "0000%04x-0000-1000-8000-00805f9b34fb", n))

    val SERVICE: UUID = aqm(0x0001)
    val MEASUREMENT: UUID = aqm(0x0002)
    val STATUS: UUID = aqm(0x0003)
    val CONFIG: UUID = aqm(0x0004)
    val CONTROL_POINT: UUID = aqm(0x0005)
    val PARTICLES: UUID = aqm(0x0006) // BMV080, optional

    val CCCD: UUID = sig(0x2902)
    val BATTERY_SERVICE: UUID = sig(0x180F)
    val BATTERY_LEVEL: UUID = sig(0x2A19)
    val DEVICE_INFO_SERVICE: UUID = sig(0x180A)
    val FIRMWARE_REVISION: UUID = sig(0x2A26)

    /** ATT error codes the firmware uses, as Android reports them in `status`. */
    const val ATT_ERR_INVALID_LENGTH = 0x0D
    const val ATT_ERR_VALUE_NOT_ALLOWED = 0x13
    const val ATT_ERR_UNKNOWN_OPCODE = 0x80

    fun attErrorText(status: Int): String = when (status) {
        ATT_ERR_INVALID_LENGTH -> "the AQM rejected the length (0x0D)"
        ATT_ERR_VALUE_NOT_ALLOWED -> "the AQM rejected the value (0x13)"
        ATT_ERR_UNKNOWN_OPCODE -> "this firmware doesn't know that command (0x80)"
        else -> "Bluetooth error $status"
    }
}

class ProtocolException(message: String) : Exception(message)

internal fun ByteArray.u8(off: Int): Int = this[off].toInt() and 0xFF
internal fun ByteArray.u16(off: Int): Int = u8(off) or (u8(off + 1) shl 8)
internal fun ByteArray.i16(off: Int): Int = u16(off).toShort().toInt()
internal fun ByteArray.u32(off: Int): Long = u16(off).toLong() or (u16(off + 2).toLong() shl 16)

private fun ByteArray.putU16(off: Int, v: Int) {
    this[off] = (v and 0xFF).toByte()
    this[off + 1] = ((v shr 8) and 0xFF).toByte()
}

private fun ByteArray.putU32(off: Int, v: Long) {
    putU16(off, (v and 0xFFFF).toInt())
    putU16(off + 2, ((v shr 16) and 0xFFFF).toInt())
}

private fun requireLength(name: String, b: ByteArray, min: Int) {
    if (b.size < min) throw ProtocolException("$name: ${b.size} bytes, expected at least $min")
    if (b[0].toInt() == 0) throw ProtocolException("$name: version 0")
}

/** Measurement 2df60002, 20 bytes, read + notify. Invalid fields are null. */
data class Measurement(
    val version: Int,
    val flags: Int,
    val seq: Int,
    /** Unix seconds if [timeSynced], otherwise seconds since the AQM booted. */
    val timestamp: Long,
    val tempC: Double?,
    val humidity: Double?,
    /** 1..500, 100 = this room's normal; null while the algorithm learns (first 45 s). */
    val vocIndex: Int?,
    val vocRaw: Int?,
    val co2Ppm: Int?,
    val batteryMv: Int?,
) {
    val co2New: Boolean get() = flags and F_CO2_NEW != 0
    val timeSynced: Boolean get() = flags and F_TIME_SYNCED != 0
    val usbPower: Boolean get() = flags and F_USB_POWER != 0
    val newerThanApp: Boolean get() = version > AqmProtocol.KNOWN_VERSION

    companion object {
        const val LENGTH = 20
        const val F_TRH_VALID = 1 shl 0
        const val F_VOC_RAW_VALID = 1 shl 1
        const val F_VOC_INDEX_VALID = 1 shl 2
        const val F_CO2_VALID = 1 shl 3
        const val F_CO2_NEW = 1 shl 4
        const val F_BATT_VALID = 1 shl 5
        const val F_TIME_SYNCED = 1 shl 6
        const val F_USB_POWER = 1 shl 7

        fun decode(b: ByteArray): Measurement {
            requireLength("Measurement", b, LENGTH)
            val f = b.u8(1)
            fun has(bit: Int) = f and bit != 0
            val trh = has(F_TRH_VALID)
            return Measurement(
                version = b.u8(0),
                flags = f,
                seq = b.u16(2),
                timestamp = b.u32(4),
                tempC = if (trh) b.i16(8) / 100.0 else null,
                humidity = if (trh) b.u16(10) / 100.0 else null,
                vocIndex = if (has(F_VOC_INDEX_VALID)) b.u16(12) else null,
                vocRaw = if (has(F_VOC_RAW_VALID)) b.u16(14) else null,
                co2Ppm = if (has(F_CO2_VALID)) b.u16(16) else null,
                batteryMv = if (has(F_BATT_VALID)) b.u16(18) else null,
            )
        }
    }
}

/** Status 2df60003, 16 bytes, read. */
data class Status(
    val version: Int,
    val sensorsOk: Int,
    /** State of charge, %; null when unknown (no battery, or not read yet). */
    val batteryPercent: Int?,
    val flags: Int,
    val uptimeS: Long,
    val resetReason: Long,
    val i2cErrors: Int,
    /** Seconds since the CO2 reading was taken; null when there is none yet. */
    val co2AgeS: Int?,
) {
    fun sensorOk(sensor: Int): Boolean = sensorsOk and sensor != 0
    val usbPower: Boolean get() = flags and F_USB_POWER != 0
    val timeSynced: Boolean get() = flags and F_TIME_SYNCED != 0
    val railOn: Boolean get() = flags and F_RAIL_ON != 0
    val newerThanApp: Boolean get() = version > AqmProtocol.KNOWN_VERSION

    companion object {
        const val LENGTH = 16
        const val SENSOR_SHT4X = 1 shl 0
        const val SENSOR_SGP40 = 1 shl 1
        const val SENSOR_SCD41 = 1 shl 2
        const val SENSOR_MAX17048 = 1 shl 3
        const val SENSOR_BMV080 = 1 shl 4
        const val F_USB_POWER = 1 shl 0
        const val F_TIME_SYNCED = 1 shl 1
        const val F_RAIL_ON = 1 shl 2

        fun decode(b: ByteArray): Status {
            requireLength("Status", b, LENGTH)
            val pct = b.u8(2)
            val age = b.u16(14)
            return Status(
                version = b.u8(0),
                sensorsOk = b.u8(1),
                batteryPercent = if (pct == 0xFF) null else pct,
                flags = b.u8(3),
                uptimeS = b.u32(4),
                resetReason = b.u32(8),
                i2cErrors = b.u16(12),
                co2AgeS = if (age == 0xFFFF) null else age,
            )
        }
    }
}

/**
 * Config 2df60004, read + write. v1 = 6 bytes; v2 (BMV080 firmware) = 8 bytes
 * adding [pmIntervalS]. Write back the same version that was read.
 */
data class Config(
    val version: Int,
    val measIntervalS: Int,
    /** 0 = CO2 off, else 10..3600. */
    val co2IntervalS: Int,
    /** v2 only. 0 = off, else 30..3600. */
    val pmIntervalS: Int? = null,
) {
    /** Null if valid, else why not. Mirrors the firmware's checks. */
    fun problem(): String? = when {
        measIntervalS !in MEAS_MIN..MEAS_MAX -> "Live updates must be $MEAS_MIN–$MEAS_MAX s"
        co2IntervalS != 0 && co2IntervalS !in CO2_MIN..CO2_MAX -> "CO₂ interval must be off or $CO2_MIN–$CO2_MAX s"
        version >= 2 && pmIntervalS == null -> "Particle interval missing"
        pmIntervalS != null && pmIntervalS != 0 && pmIntervalS !in PM_MIN..PM_MAX ->
            "Particle interval must be off or $PM_MIN–$PM_MAX s"
        else -> null
    }

    fun encode(): ByteArray {
        problem()?.let { throw IllegalArgumentException(it) }
        val v2 = version >= 2
        val out = ByteArray(if (v2) LENGTH_V2 else LENGTH_V1)
        out[0] = (if (v2) 2 else 1).toByte()
        out[1] = 0
        out.putU16(2, measIntervalS)
        out.putU16(4, co2IntervalS)
        if (v2) out.putU16(6, pmIntervalS ?: 0)
        return out
    }

    companion object {
        const val LENGTH_V1 = 6
        const val LENGTH_V2 = 8
        const val MEAS_MIN = 1
        const val MEAS_MAX = 3600
        const val MEAS_DEFAULT = 1
        const val CO2_MIN = 10
        const val CO2_MAX = 3600
        const val CO2_DEFAULT = 300
        const val PM_MIN = 30
        const val PM_MAX = 3600

        fun decode(b: ByteArray): Config {
            requireLength("Config", b, LENGTH_V1)
            val version = b.u8(0)
            return Config(
                version = version,
                measIntervalS = b.u16(2),
                co2IntervalS = b.u16(4),
                pmIntervalS = if (version >= 2 && b.size >= LENGTH_V2) b.u16(6) else null,
            )
        }
    }
}

/** Particles 2df60006 (BMV080), 20 bytes, read + notify. Planned; optional. */
data class Particles(
    val version: Int,
    val flags: Int,
    val seq: Int,
    val timestamp: Long,
    val pm1: Double?,
    val pm25: Double?,
    val pm10: Double?,
    val ageS: Int,
    /** Seconds between readings; 0 = continuous. */
    val periodS: Int,
) {
    val valid: Boolean get() = flags and F_PM_VALID != 0
    val isNew: Boolean get() = flags and F_PM_NEW != 0
    val obstructed: Boolean get() = flags and F_OBSTRUCTED != 0
    val outOfRange: Boolean get() = flags and F_OUT_OF_RANGE != 0
    val warmingUp: Boolean get() = flags and F_WARMING_UP != 0

    /** A settled reading taken with a clear opening: safe to rate, record and alert on. */
    val usable: Boolean get() = valid && !obstructed && !warmingUp

    companion object {
        const val LENGTH = 20
        const val F_PM_VALID = 1 shl 0
        const val F_PM_NEW = 1 shl 1
        const val F_OBSTRUCTED = 1 shl 2
        const val F_OUT_OF_RANGE = 1 shl 3
        const val F_WARMING_UP = 1 shl 4
        const val F_TIME_SYNCED = 1 shl 5

        fun decode(b: ByteArray): Particles {
            requireLength("Particles", b, LENGTH)
            val f = b.u8(1)
            val ok = f and F_PM_VALID != 0
            return Particles(
                version = b.u8(0),
                flags = f,
                seq = b.u16(2),
                timestamp = b.u32(4),
                pm1 = if (ok) b.u16(8) / 10.0 else null,
                pm25 = if (ok) b.u16(10) / 10.0 else null,
                pm10 = if (ok) b.u16(12) / 10.0 else null,
                ageS = b.u16(14),
                periodS = b.u16(16),
            )
        }
    }
}

/** Control point 2df60005, write with response. */
object ControlPoint {
    const val SET_TIME = 0x01
    const val CO2_NOW = 0x02
    const val PM_NOW = 0x03 // BMV080 firmware only

    fun setTime(unixSeconds: Long): ByteArray {
        require(unixSeconds in 0..0xFFFF_FFFFL) { "time out of range" }
        val out = ByteArray(5)
        out[0] = SET_TIME.toByte()
        out.putU32(1, unixSeconds)
        return out
    }

    fun co2Now(): ByteArray = byteArrayOf(CO2_NOW.toByte())
    fun pmNow(): ByteArray = byteArrayOf(PM_NOW.toByte())
}

/** Battery Level 0x2A19: one byte, 0..100 %. */
fun decodeBatteryLevel(b: ByteArray): Int? =
    if (b.isEmpty()) null else b.u8(0).takeIf { it <= 100 }

fun hex(b: ByteArray): String = b.joinToString(" ") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) }
