package com.aqm.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.aqm.app.protocol.AqmProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** A GATT failure. [status] is the ATT/GATT status, or a negative local code. */
class GattException(message: String, val status: Int = LOCAL) : Exception(message) {
    companion object {
        const val LOCAL = -1
        const val TIMEOUT = -2
    }
}

/**
 * One GATT connection. Android allows a single outstanding GATT operation,
 * so every operation goes through [op]: a mutex, a deferred completed by the
 * callback, and a timeout. Callbacks arrive on a binder thread.
 */
@SuppressLint("MissingPermission") // callers check BLUETOOTH_CONNECT first
internal class GattSession(
    private val context: Context,
    val device: BluetoothDevice,
    private val onNotify: (UUID, ByteArray) -> Unit,
) {
    private enum class Kind { DISCOVER, READ, WRITE, DESCRIPTOR }

    /** The one outstanding operation: which callback (and UUID) will finish it. */
    private class Pending(val kind: Kind, val uuid: UUID?, val result: CompletableDeferred<ByteArray?>)

    private val opLock = Mutex()
    private val pending = AtomicReference<Pending?>(null)
    private val connectedSignal = CompletableDeferred<Unit>()

    /** Completes with the GATT status when the link goes down (or [close] is called). */
    val disconnected = CompletableDeferred<Int>()

    @Volatile
    private var gatt: BluetoothGatt? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectedSignal.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val e = GattException("disconnected (status $status)", status)
                connectedSignal.completeExceptionally(e)
                pending.getAndSet(null)?.result?.completeExceptionally(e)
                disconnected.complete(status)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = finish(Kind.DISCOVER, null, status, null)

        // Android 13+
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            finish(Kind.READ, c.uuid, status, value.copyOf())

        // Android 12 and older (13+ calls the overload above instead)
        @Deprecated("Android 12 and older")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            finish(Kind.READ, c.uuid, status, legacyValue(c))

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            finish(Kind.WRITE, c.uuid, status, null)

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            finish(Kind.DESCRIPTOR, d.uuid, status, null)

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            onNotify(c.uuid, value.copyOf())

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            legacyValue(c)?.let { onNotify(c.uuid, it) }
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyValue(c: BluetoothGattCharacteristic): ByteArray? = c.value?.copyOf()

    private fun finish(kind: Kind, uuid: UUID?, status: Int, value: ByteArray?) {
        val p = pending.get() ?: return
        // Ignore callbacks that don't belong to the outstanding operation
        // (e.g. a discovery Android runs on its own after Service Changed).
        if (p.kind != kind || (p.uuid != null && p.uuid != uuid)) return
        if (!pending.compareAndSet(p, null)) return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            p.result.complete(value)
        } else {
            p.result.completeExceptionally(GattException(AqmProtocol.attErrorText(status), status))
        }
    }

    /** Connects (direct, not autoConnect). Throws on failure or timeout. */
    suspend fun connect(timeoutMs: Long) {
        val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw GattException("Android couldn't start the connection")
        gatt = g
        try {
            withTimeout(timeoutMs) { connectedSignal.await() }
        } catch (e: TimeoutCancellationException) {
            throw GattException("no answer from the AQM", GattException.TIMEOUT)
        }
    }

    fun service(uuid: UUID): BluetoothGattService? = gatt?.getService(uuid)

    suspend fun discoverServices() {
        op(Kind.DISCOVER, null, timeoutMs = 15_000) { it.discoverServices() }
    }

    suspend fun read(c: BluetoothGattCharacteristic): ByteArray =
        op(Kind.READ, c.uuid) { it.readCharacteristic(c) } ?: ByteArray(0)

    /** Write with response: completes when the AQM has accepted (or rejected) the value. */
    suspend fun write(c: BluetoothGattCharacteristic, value: ByteArray) {
        op(Kind.WRITE, c.uuid) { g ->
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                legacyWrite(g, c, value)
            }
        }
    }

    suspend fun enableNotifications(c: BluetoothGattCharacteristic) {
        val g = gatt ?: throw GattException("not connected")
        if (!g.setCharacteristicNotification(c, true)) throw GattException("couldn't enable notifications")
        val cccd = c.getDescriptor(AqmProtocol.CCCD) ?: throw GattException("characteristic has no CCCD")
        op(Kind.DESCRIPTOR, cccd.uuid) { g2 ->
            if (Build.VERSION.SDK_INT >= 33) {
                g2.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                legacyWriteDescriptor(g2, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.setValue(value)
        return g.writeCharacteristic(c)
    }

    @Suppress("DEPRECATION")
    private fun legacyWriteDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean {
        d.setValue(value)
        return g.writeDescriptor(d)
    }

    private suspend fun op(kind: Kind, uuid: UUID?, timeoutMs: Long = 5_000, start: (BluetoothGatt) -> Boolean): ByteArray? = opLock.withLock {
        val g = gatt ?: throw GattException("not connected")
        if (disconnected.isCompleted) throw GattException("not connected")
        val p = Pending(kind, uuid, CompletableDeferred())
        pending.set(p)
        try {
            val started = try {
                start(g)
            } catch (e: SecurityException) {
                throw GattException("Bluetooth permission was removed")
            }
            if (!started) throw GattException("Android refused the request")
            try {
                withTimeout(timeoutMs) { p.result.await() }
            } catch (e: TimeoutCancellationException) {
                throw GattException("the AQM didn't answer", GattException.TIMEOUT)
            }
        } finally {
            pending.compareAndSet(p, null)
        }
    }

    /** Asks for a clean disconnect and waits briefly for it, then releases everything. */
    suspend fun disconnectGracefully(timeoutMs: Long = 1_000) {
        val g = gatt
        if (g != null && !disconnected.isCompleted) {
            try {
                g.disconnect()
            } catch (_: SecurityException) {
            }
            withTimeoutOrNull(timeoutMs) { disconnected.await() }
        }
        close()
    }

    fun close() {
        val g = gatt
        gatt = null
        if (g != null) {
            try {
                g.disconnect()
                g.close()
            } catch (_: SecurityException) {
            }
        }
        pending.getAndSet(null)?.result?.completeExceptionally(GattException("closed"))
        connectedSignal.completeExceptionally(GattException("closed"))
        disconnected.complete(GattException.LOCAL)
    }
}
