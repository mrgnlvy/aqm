package com.aqm.app.ui

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowBluetoothGatt
import java.util.UUID

/**
 * A pretend AQM running firmware 0.5.1's GATT rules (ble.c): same layouts,
 * same validation and ATT error codes, and the same quirk of flagging the
 * first notification after subscribing as CO2_NEW. With [bmv080] set it also
 * follows the reserved BMV080 protocol: Particles, Config v2, Status bit 4, PM_NOW.
 */
object FakeAqm {
    private fun aqm(n: Int) = UUID.fromString(String.format("2df6%04x-74eb-4f6d-9f8f-0689bcfd88cb", n))
    private fun sig(n: Int) = UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", n))
    val SVC = aqm(1); val MEAS = aqm(2); val STATUS = aqm(3); val CONFIG = aqm(4); val CTRL = aqm(5); val PM = aqm(6)
    val CCCD = sig(0x2902); val DIS = sig(0x180A); val FW = sig(0x2A26); val BAS = sig(0x180F); val BATT = sig(0x2A19)

    // device state
    var uptimeS = 3600L
    var seq = 100
    var tempCenti = 2530
    var rhCenti = 3900
    var vocIndex = 102          // 0 = still learning
    var vocRaw: Int? = 29577    // null = SGP40 read failed
    var co2: Int? = 583
    var co2AgeS = 120
    var battMv: Int? = null     // no battery fitted (like the user's board today)
    var usb = true
    var measInterval = 1
    var co2Interval = 300
    var unixOffset: Long? = null
    var notifyOn = false

    // BMV080 firmware (planned)
    var bmv080 = false
    var pmAnswers = true        // false = characteristic present, no sensor on the connector
    var pmInterval = 300
    var pmFlags = 0x10          // warming up
    var pm25Tenths = 0
    var pmNotifyOn = false
    var pmNowRequests = 0
    private var notifyRestart = false
    private var co2NewPending = false

    // what the app did
    val writes = mutableListOf<Pair<UUID, ByteArray>>()
    var co2NowRequests = 0
    var lastSetTime: Long? = null

    var shadow: FakeAqmGattShadow? = null

    fun reset() {
        uptimeS = 3600; seq = 100; tempCenti = 2530; rhCenti = 3900; vocIndex = 102; vocRaw = 29577
        co2 = 583; co2AgeS = 120; battMv = null; usb = true; measInterval = 1; co2Interval = 300
        unixOffset = null; notifyOn = false; notifyRestart = false; co2NewPending = false
        writes.clear(); co2NowRequests = 0; lastSetTime = null; shadow = null
        bmv080 = false; pmAnswers = true; pmInterval = 300; pmFlags = 0x10; pm25Tenths = 0; pmNotifyOn = false; pmNowRequests = 0
    }

    private fun le16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
    private fun le32(b: ByteArray, o: Int, v: Long) { le16(b, o, (v and 0xFFFF).toInt()); le16(b, o + 2, ((v shr 16) and 0xFFFF).toInt()) }

    fun measurement(co2New: Boolean): ByteArray {
        val b = ByteArray(20)
        var f = 0x01 // TRH
        if (vocRaw != null) f = f or 0x02
        if (vocRaw != null && vocIndex > 0) f = f or 0x04
        if (co2 != null) f = f or 0x08
        if (co2New && co2 != null) f = f or 0x10
        if (battMv != null) f = f or 0x20
        if (unixOffset != null) f = f or 0x40
        if (usb) f = f or 0x80
        b[0] = 1; b[1] = f.toByte()
        le16(b, 2, seq and 0xFFFF)
        le32(b, 4, uptimeS + (unixOffset ?: 0))
        le16(b, 8, tempCenti); le16(b, 10, rhCenti)
        le16(b, 12, if (vocRaw != null) vocIndex else 0); le16(b, 14, vocRaw ?: 0)
        le16(b, 16, co2 ?: 0); le16(b, 18, battMv ?: 0)
        return b
    }

    fun status(): ByteArray {
        val b = ByteArray(16)
        b[0] = 1
        b[1] = (0x01 or (if (vocRaw != null) 0x02 else 0) or (if (co2 != null) 0x04 else 0) or (if (bmv080 && pmAnswers) 0x10 else 0)).toByte()
        b[2] = 0xFF.toByte()
        b[3] = ((if (usb) 1 else 0) or (if (unixOffset != null) 2 else 0) or 4).toByte()
        le32(b, 4, uptimeS); le32(b, 8, 1); le16(b, 12, 0)
        le16(b, 14, if (co2 != null) co2AgeS else 0xFFFF)
        return b
    }

    fun config(): ByteArray = ByteArray(if (bmv080) 8 else 6).also {
        it[0] = if (bmv080) 2 else 1
        le16(it, 2, measInterval); le16(it, 4, co2Interval)
        if (bmv080) le16(it, 6, pmInterval)
    }

    fun particles(isNew: Boolean): ByteArray = ByteArray(20).also {
        it[0] = 1; it[1] = (pmFlags or (if (isNew) 0x02 else 0)).toByte()
        le16(it, 2, seq and 0xFFFF); le32(it, 4, uptimeS + (unixOffset ?: 0))
        le16(it, 8, pm25Tenths * 3 / 4); le16(it, 10, pm25Tenths); le16(it, 12, pm25Tenths * 3 / 2)
        le16(it, 16, pmInterval)
    }

    /** The BMV080 finishes a reading: PM2.5 in 0.1 µg/m³, [flags] = extra flag bits. */
    fun particleReading(tenths: Int, flags: Int = 0) {
        pm25Tenths = tenths; pmFlags = 0x01 or flags
        if (pmNotifyOn) shadow?.notify(PM, particles(true))
    }

    /** Returns ATT status (0 = OK). */
    fun write(uuid: UUID, v: ByteArray): Int {
        writes.add(uuid to v.copyOf())
        fun u16(o: Int) = (v[o].toInt() and 0xFF) or ((v[o + 1].toInt() and 0xFF) shl 8)
        return when (uuid) {
            CONFIG -> {
                val v2 = bmv080 && v.size == 8
                if (v.size != 6 && !v2) return 0x0D
                val m = u16(2); val c = u16(4)
                if (v2) {
                    val p = u16(6)
                    if (p != 0 && p !in 30..3600) return 0x13
                    pmInterval = p
                }
                if (v[0].toInt() != (if (v2) 2 else 1) || m !in 1..3600 || (c != 0 && c !in 10..3600)) return 0x13
                measInterval = m; co2Interval = c; 0
            }
            CTRL -> when (v.getOrNull(0)?.toInt()) {
                1 -> if (v.size != 5) 0x0D else {
                    val t = (u16(1).toLong()) or (u16(3).toLong() shl 16)
                    lastSetTime = t; unixOffset = t - uptimeS; 0
                }
                2 -> if (v.size != 1) 0x0D else { co2NowRequests++; 0 }
                3 -> if (!bmv080) 0x80 else if (v.size != 1) 0x0D else { pmNowRequests++; 0 }
                else -> 0x80
            }
            else -> 0x03 // write not permitted
        }
    }

    fun read(uuid: UUID): ByteArray = when (uuid) {
        MEAS -> measurement(false)
        STATUS -> status()
        CONFIG -> config()
        PM -> particles(false)
        FW -> "0.5.1+0".toByteArray()
        BATT -> byteArrayOf(0)
        else -> ByteArray(0)
    }

    fun onCccd(uuid: UUID, enabled: Boolean) {
        if (uuid == PM) pmNotifyOn = enabled
        if (uuid == MEAS) {
            notifyOn = enabled
            if (enabled) notifyRestart = true
        }
    }

    /** One second passes on the AQM: new sample, notify if subscribed. */
    fun tick(newCo2: Int? = null) {
        uptimeS++; seq++; co2AgeS++
        if (newCo2 != null) { co2 = newCo2; co2AgeS = 0; co2NewPending = true }
        if (!notifyOn) return
        val first = notifyRestart
        notifyRestart = false
        val isNew = (first && co2 != null) || co2NewPending // firmware quirk: first notify after CCC = CO2_NEW
        co2NewPending = false
        shadow?.notify(MEAS, measurement(isNew))
    }

    fun services(): List<BluetoothGattService> {
        fun ch(u: UUID, props: Int, perms: Int, notify: Boolean = false) = BluetoothGattCharacteristic(u, props, perms).also {
            if (notify) it.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        }
        val aqmSvc = BluetoothGattService(SVC, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(ch(MEAS, PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ, notify = true))
            addCharacteristic(ch(STATUS, PROPERTY_READ, PERMISSION_READ))
            addCharacteristic(ch(CONFIG, PROPERTY_READ or PROPERTY_WRITE, PERMISSION_READ or PERMISSION_WRITE))
            addCharacteristic(ch(CTRL, PROPERTY_WRITE, PERMISSION_WRITE))
            if (bmv080) addCharacteristic(ch(PM, PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ, notify = true))
        }
        val dis = BluetoothGattService(DIS, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(ch(FW, PROPERTY_READ, PERMISSION_READ))
        }
        val bas = BluetoothGattService(BAS, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(ch(BATT, PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ, notify = true))
        }
        return listOf(aqmSvc, dis, bas)
    }
}

/** BluetoothGatt that talks to [FakeAqm]. Callbacks are posted, like real (async) GATT. */
@Implements(BluetoothGatt::class)
class FakeAqmGattShadow : ShadowBluetoothGatt() {
    @RealObject
    lateinit var real: BluetoothGatt

    private val main = Handler(Looper.getMainLooper())

    private fun cb() = gattCallback

    fun notify(uuid: UUID, value: ByteArray) {
        val c = real.services.firstNotNullOfOrNull { it.getCharacteristic(uuid) } ?: return
        main.post {
            if (Build.VERSION.SDK_INT >= 33) {
                cb().onCharacteristicChanged(real, c, value)
            } else {
                @Suppress("DEPRECATION")
                c.setValue(value)
                @Suppress("DEPRECATION")
                cb().onCharacteristicChanged(real, c)
            }
        }
    }

    @Implementation
    override fun discoverServices(): Boolean {
        FakeAqm.shadow = this
        FakeAqm.services().forEach { addDiscoverableService(it) }
        return super.discoverServices()
    }

    @Implementation
    override fun setCharacteristicNotification(characteristic: BluetoothGattCharacteristic, enable: Boolean): Boolean = true

    @Implementation
    protected fun readCharacteristic(c: BluetoothGattCharacteristic): Boolean {
        val v = FakeAqm.read(c.uuid)
        main.post {
            if (Build.VERSION.SDK_INT >= 33) {
                cb().onCharacteristicRead(real, c, v, 0)
            } else {
                @Suppress("DEPRECATION")
                c.setValue(v)
                @Suppress("DEPRECATION")
                cb().onCharacteristicRead(real, c, 0)
            }
        }
        return true
    }

    @Implementation(minSdk = 33)
    override fun writeCharacteristic(c: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Int {
        val st = FakeAqm.write(c.uuid, value)
        main.post { cb().onCharacteristicWrite(real, c, st) }
        return 0 // BluetoothStatusCodes.SUCCESS
    }

    @Implementation
    override fun writeCharacteristic(c: BluetoothGattCharacteristic): Boolean {
        @Suppress("DEPRECATION")
        val st = FakeAqm.write(c.uuid, c.value)
        main.post { cb().onCharacteristicWrite(real, c, st) }
        return true
    }

    @Implementation(minSdk = 33)
    protected fun writeDescriptor(d: BluetoothGattDescriptor, value: ByteArray): Int {
        FakeAqm.onCccd(d.characteristic.uuid, value.isNotEmpty() && value[0].toInt() != 0)
        main.post { cb().onDescriptorWrite(real, d, 0) }
        return 0
    }

    @Implementation
    override fun writeDescriptor(d: BluetoothGattDescriptor): Boolean {
        @Suppress("DEPRECATION")
        val v = d.value
        FakeAqm.onCccd(d.characteristic.uuid, v != null && v.isNotEmpty() && v[0].toInt() != 0)
        main.post { cb().onDescriptorWrite(real, d, 0) }
        return true
    }
}
