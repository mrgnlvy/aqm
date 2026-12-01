package com.aqm.app.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.aqm.app.logic.Link
import com.aqm.app.logic.Live
import com.aqm.app.logic.LiveState
import com.aqm.app.logic.ScanLimiter
import com.aqm.app.protocol.AqmProtocol
import com.aqm.app.protocol.Config
import com.aqm.app.protocol.ControlPoint
import com.aqm.app.protocol.Measurement
import com.aqm.app.protocol.Particles
import com.aqm.app.protocol.ProtocolException
import com.aqm.app.protocol.Status
import com.aqm.app.protocol.decodeBatteryLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.min

/** An AQM seen while scanning. */
data class Found(val name: String, val address: String, val rssi: Int, val seenAt: Long)

data class ScanUi(val scanning: Boolean = false, val devices: List<Found> = emptyList(), val error: String? = null)

object BlePermissions {
    /** Runtime permissions needed to scan and connect on this Android version. */
    fun required(): Array<String> = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun granted(context: Context): Boolean = required().all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    /** Android 11 and older only return scan results while Location is on. */
    fun locationOffBlocksScan(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 31) return false
        val lm = context.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= 28) {
            !lm.isLocationEnabled
        } else {
            !lm.isProviderEnabled(LocationManager.GPS_PROVIDER) && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }
}

/**
 * Finds AQMs, keeps one connected, and turns its GATT traffic into
 * [LiveState]. All public methods are for the main thread; [scope] must use
 * the main dispatcher.
 *
 * Connection model: the app remembers one AQM. A "link loop" scans for that
 * address, connects, sets up, and when the link drops goes back to scanning,
 * until [forget] is called.
 */
@SuppressLint("MissingPermission") // every entry point checks BlePermissions.granted()
class AqmBle(
    private val context: Context,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val manager: BluetoothManager? = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter

    private val _live = MutableStateFlow(LiveState())
    val live: StateFlow<LiveState> = _live

    private val _scan = MutableStateFlow(ScanUi())
    val scan: StateFlow<ScanUi> = _scan

    private val _bluetoothOn = MutableStateFlow(adapterOn())
    val bluetoothOn: StateFlow<Boolean> = _bluetoothOn

    private val _permissionsOk = MutableStateFlow(BlePermissions.granted(context))
    val permissionsOk: StateFlow<Boolean> = _permissionsOk

    private val _measurements = MutableSharedFlow<Measurement>(extraBufferCapacity = 64)
    /** Every Measurement received (after [live] has been updated). */
    val measurements: SharedFlow<Measurement> = _measurements

    private val _particleReadings = MutableSharedFlow<Particles>(extraBufferCapacity = 16)
    val particleReadings: SharedFlow<Particles> = _particleReadings

    private val notifications = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)

    private var session: GattSession? = null
    private var controlChar: BluetoothGattCharacteristic? = null
    private var configChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var linkJob: Job? = null

    // ---- scanning state (main thread only) ----
    private val limiter = ScanLimiter()
    private var listWanted = false
    private var target: String? = null
    private var targetFound: CompletableDeferred<BluetoothDevice>? = null
    private var scanning = false
    private var scanRetry: Job? = null
    private var pruneJob: Job? = null

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            _bluetoothOn.value = st == BluetoothAdapter.STATE_ON
            if (st != BluetoothAdapter.STATE_ON) {
                scanning = false // the stack drops scans when Bluetooth goes off
                _scan.update { it.copy(scanning = false) }
            }
            if (st == BluetoothAdapter.STATE_TURNING_OFF || st == BluetoothAdapter.STATE_OFF) {
                // Android doesn't always report the disconnect when the adapter goes
                // down, so end the session here; the link loop then waits for Bluetooth.
                session?.close()
            }
            updateScan()
        }
    }

    init {
        // A protected system broadcast: no export flag needed.
        context.registerReceiver(stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        scope.launch {
            for ((uuid, value) in notifications) handleValue(uuid, value, notified = true)
        }
    }

    private fun adapterOn(): Boolean = try {
        adapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    /** Call after the permission dialog, and when the app returns to the foreground. */
    fun refreshPermissions() {
        _permissionsOk.value = BlePermissions.granted(context)
        _bluetoothOn.value = adapterOn()
        updateScan()
    }

    // ---- scanning --------------------------------------------------------

    /** The Connect screen wants a live list of nearby AQMs. */
    fun setListScan(on: Boolean) {
        listWanted = on
        if (!on) _scan.update { it.copy(devices = emptyList()) }
        updateScan()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = onResult(result)

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            val why = when (errorCode) {
                SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "Android's Bluetooth is busy. Try turning Bluetooth off and on."
                else -> "Scanning failed (error $errorCode)."
            }
            _scan.update { it.copy(scanning = false, error = why) }
            scanRetry?.cancel()
            scanRetry = scope.launch { delay(5_000); updateScan() }
        }
    }

    private fun onResult(r: ScanResult) {
        val address = r.device.address ?: return
        val now = clock()
        if (listWanted) {
            _scan.update { s ->
                // The name is in the scan response, so an early result may not have it yet.
                val known = s.devices.firstOrNull { it.address == address }?.name
                val name = r.scanRecord?.deviceName ?: deviceName(r.device) ?: known ?: "AQM"
                val others = s.devices.filter { it.address != address }
                s.copy(devices = (others + Found(name, address, r.rssi, now)).sortedBy { it.address }, error = null)
            }
        }
        if (address.equals(target, ignoreCase = true)) targetFound?.complete(r.device)
    }

    private fun deviceName(d: BluetoothDevice): String? = try {
        d.name
    } catch (_: SecurityException) {
        null
    }

    private var foreground = true
    private var scanMode = ScanSettings.SCAN_MODE_LOW_LATENCY

    /** Scan hard while the app is visible, gently (to save the phone's battery) while it isn't. */
    fun setForeground(fg: Boolean) {
        foreground = fg
        updateScan()
    }

    private fun desiredScanMode() =
        if (foreground) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_LOW_POWER

    private fun updateScan() {
        val want = (listWanted || targetFound != null) && _permissionsOk.value && _bluetoothOn.value
        if (want && scanning && scanMode != desiredScanMode()) {
            val wait = limiter.waitMs(clock())
            if (wait == 0L) {
                stopScan() // restarted in the new mode just below
            } else if (scanRetry?.isActive != true) {
                scanRetry = scope.launch { delay(wait); updateScan() } // switch as soon as Android allows
            }
        }
        if (want && !scanning) startScan() else if (!want && scanning) stopScan()
        if (listWanted && pruneJob?.isActive != true) {
            pruneJob = scope.launch {
                while (listWanted) {
                    delay(2_000)
                    val cutoff = clock() - 8_000
                    _scan.update { s -> s.copy(devices = s.devices.filter { it.seenAt >= cutoff }) }
                }
            }
        }
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        val wait = limiter.waitMs(clock())
        if (wait > 0) {
            if (scanRetry?.isActive != true) scanRetry = scope.launch { delay(wait); updateScan() }
            return
        }
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(AqmProtocol.SERVICE)).build())
        val mode = desiredScanMode()
        val settings = ScanSettings.Builder().setScanMode(mode).build()
        try {
            scanner.startScan(filters, settings, scanCallback)
            limiter.record(clock())
            scanning = true
            scanMode = mode
            _scan.update { it.copy(scanning = true, error = null) }
        } catch (e: SecurityException) {
            _permissionsOk.value = false
        } catch (e: IllegalStateException) {
            _bluetoothOn.value = false // adapter turned off underneath us
        }
    }

    private fun stopScan() {
        scanning = false
        _scan.update { it.copy(scanning = false) }
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
            // Bluetooth already off, or permission gone: the scan is dead either way
        }
    }

    private suspend fun findDevice(address: String): BluetoothDevice {
        val d = CompletableDeferred<BluetoothDevice>()
        target = address
        targetFound = d
        updateScan()
        try {
            return d.await()
        } finally {
            if (targetFound === d) {
                target = null
                targetFound = null
            }
            updateScan()
        }
    }

    // ---- connection ------------------------------------------------------

    /** Start (or restart) keeping [address] connected. */
    fun link(address: String, name: String?) {
        linkJob?.cancel()
        _live.value = Live.connecting(LiveState(), name, address).copy(link = Link.SEARCHING)
        linkJob = scope.launch { linkLoop(address) }
    }

    /** Disconnect and stop reconnecting. */
    fun forget() {
        linkJob?.cancel()
        linkJob = null
        _live.value = LiveState()
    }

    private suspend fun linkLoop(address: String) {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            combine(_permissionsOk, _bluetoothOn) { p, on -> p && on }.first { it }
            _live.update { it.copy(link = Link.SEARCHING) }
            val device = findDevice(address)
            _live.update { Live.connecting(it, deviceName(device), address) }
            val ok = try {
                runSession(device)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "session failed", e)
                _live.update { it.copy(message = e.message) }
                false
            }
            _live.update { it.copy(link = Link.SEARCHING) }
            failures = if (ok) 0 else failures + 1
            // Quick retry after a normal drop; back off when connecting keeps failing.
            delay(if (ok) 500L else min(30_000L, 1_000L shl min(failures, 5)))
        }
    }

    /** Returns true if the session got through setup (so a later drop isn't a "failure"). */
    private suspend fun runSession(device: BluetoothDevice): Boolean {
        val s = GattSession(context, device) { uuid, value -> notifications.trySend(uuid to value) }
        session = s
        var setUp = false
        try {
            s.connect(timeoutMs = 20_000)
            s.discoverServices()
            val svc = s.service(AqmProtocol.SERVICE) ?: throw GattException("This device doesn't have the AQM service.")
            val meas = svc.getCharacteristic(AqmProtocol.MEASUREMENT) ?: throw GattException("Measurement characteristic missing")
            val status = svc.getCharacteristic(AqmProtocol.STATUS) ?: throw GattException("Status characteristic missing")
            val config = svc.getCharacteristic(AqmProtocol.CONFIG) ?: throw GattException("Config characteristic missing")
            val control = svc.getCharacteristic(AqmProtocol.CONTROL_POINT) ?: throw GattException("Control point missing")
            val particles: BluetoothGattCharacteristic? = svc.getCharacteristic(AqmProtocol.PARTICLES)
            controlChar = control
            configChar = config
            statusChar = status
            _live.update { Live.connected(it, particlesFitted = particles != null, now = clock()) }

            // Clock first, so every timestamp from here on is Unix time.
            attempt("set the AQM's clock") { s.write(control, ControlPoint.setTime(System.currentTimeMillis() / 1000)) }
            s.service(AqmProtocol.DEVICE_INFO_SERVICE)?.getCharacteristic(AqmProtocol.FIRMWARE_REVISION)?.let { c ->
                attempt("read the firmware version") {
                    val fw = String(s.read(c), Charsets.UTF_8).trim('\u0000', ' ')
                    _live.update { it.copy(firmware = fw.ifEmpty { null }) }
                }
            }
            handleValue(AqmProtocol.CONFIG, s.read(config))
            handleValue(AqmProtocol.STATUS, s.read(status))
            // The firmware marks the first notification after subscribing as CO2_NEW
            // even if that reading is minutes old (ble.c resets its "last notified").
            firstNotifyAfterSubscribe = true
            s.enableNotifications(meas)
            s.service(AqmProtocol.BATTERY_SERVICE)?.getCharacteristic(AqmProtocol.BATTERY_LEVEL)?.let { b ->
                attempt("read the battery level") {
                    handleValue(AqmProtocol.BATTERY_LEVEL, s.read(b))
                    s.enableNotifications(b)
                }
            }
            if (particles != null) {
                attempt("subscribe to particles") {
                    s.enableNotifications(particles)
                    handleValue(AqmProtocol.PARTICLES, s.read(particles))
                }
            }
            handleValue(AqmProtocol.MEASUREMENT, s.read(meas))
            setUp = true

            coroutineScope {
                val poll = launch {
                    var failures = 0
                    while (isActive) {
                        delay(STATUS_POLL_MS)
                        try {
                            handleValue(AqmProtocol.STATUS, s.read(status))
                            failures = 0
                        } catch (e: GattException) {
                            // A timeout means the link is dead; two failures in a row of any
                            // kind (e.g. "Android refused" with Bluetooth going off) too.
                            if (e.status == GattException.TIMEOUT || ++failures >= 2) s.close()
                        }
                    }
                }
                s.disconnected.await()
                poll.cancel()
            }
            return true
        } finally {
            session = null
            controlChar = null
            configChar = null
            statusChar = null
            withContext(NonCancellable) { s.disconnectGracefully() }
            if (!setUp) Log.i(TAG, "connection attempt ended before setup finished")
        }
    }

    /** Runs an optional setup step; a failure is reported but doesn't drop the connection. */
    private suspend fun attempt(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: GattException) {
            if (e.status == GattException.TIMEOUT) throw e
            Log.w(TAG, "couldn't $what: ${e.message}")
        } catch (e: ProtocolException) {
            Log.w(TAG, "couldn't $what: ${e.message}")
        }
    }

    private var firstNotifyAfterSubscribe = false

    /** [notified] = arrived as a notification (vs. our own read during setup). */
    private fun handleValue(uuid: UUID, value: ByteArray, notified: Boolean = false) {
        val now = clock()
        try {
            when (uuid) {
                AqmProtocol.MEASUREMENT -> {
                    var m = Measurement.decode(value)
                    if (notified && firstNotifyAfterSubscribe) {
                        firstNotifyAfterSubscribe = false
                        if (m.co2New) {
                            // Possibly stale: don't treat it as a fresh reading, and ask
                            // Status for the real age of the CO2 value instead.
                            m = m.copy(flags = m.flags and Measurement.F_CO2_NEW.inv())
                            scope.launch { refreshStatus() }
                        }
                    }
                    _live.update { Live.onMeasurement(it, m, now) }
                    if (notified) _measurements.tryEmit(m) // history + alerts: one entry per notification
                }
                AqmProtocol.STATUS -> {
                    val st = Status.decode(value)
                    _live.update { Live.onStatus(it, st, now) }
                }
                AqmProtocol.CONFIG -> {
                    val c = Config.decode(value)
                    _live.update { it.copy(config = c) }
                }
                AqmProtocol.PARTICLES -> {
                    val p = Particles.decode(value)
                    _live.update { Live.onParticles(it, p, now) }
                    if (notified) _particleReadings.tryEmit(p)
                }
                AqmProtocol.BATTERY_LEVEL -> {
                    val pct = decodeBatteryLevel(value)
                    _live.update { it.copy(batteryLevel = pct) }
                }
            }
        } catch (e: ProtocolException) {
            Log.w(TAG, "bad value from $uuid: ${e.message}")
            _live.update { it.copy(message = "The AQM sent something this app can't read. Update the app?") }
        }
    }

    // ---- commands from the UI --------------------------------------------

    /** Writes Config; returns null on success or a message for the user. */
    suspend fun writeConfig(c: Config): String? {
        c.problem()?.let { return it }
        val s = session ?: return "Not connected"
        val ch = configChar ?: return "Not connected"
        return try {
            s.write(ch, c.encode())
            handleValue(AqmProtocol.CONFIG, s.read(ch)) // read back what the AQM really uses
            null
        } catch (e: GattException) {
            "Couldn't change the setting: ${e.message}"
        }
    }

    suspend fun measureCo2Now(): String? = control(ControlPoint.co2Now()) {
        _live.update { it.copy(co2RequestedAt = clock()) }
    }

    suspend fun measureParticlesNow(): String? = control(ControlPoint.pmNow()) {
        _live.update { it.copy(pmRequestedAt = clock()) }
    }

    private suspend fun control(value: ByteArray, onOk: () -> Unit): String? {
        val s = session ?: return "Not connected"
        val ch = controlChar ?: return "Not connected"
        return try {
            s.write(ch, value)
            onOk()
            null
        } catch (e: GattException) {
            "The AQM didn't accept that: ${e.message}"
        }
    }

    /** Re-reads Status now (e.g. when the Device screen opens). */
    suspend fun refreshStatus() {
        val s = session ?: return
        val ch = statusChar ?: return
        try {
            handleValue(AqmProtocol.STATUS, s.read(ch))
        } catch (_: GattException) {
        }
    }

    companion object {
        private const val TAG = "AqmBle"
        private const val STATUS_POLL_MS = 10_000L
    }
}
