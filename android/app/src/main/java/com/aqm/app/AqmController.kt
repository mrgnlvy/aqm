package com.aqm.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import android.os.SystemClock
import com.aqm.app.ble.AqmBle
import com.aqm.app.ble.BlePermissions
import com.aqm.app.ble.Found
import com.aqm.app.ble.ScanUi
import com.aqm.app.data.HistoryStore
import com.aqm.app.logic.AlertKind
import com.aqm.app.logic.AlertLogic
import com.aqm.app.logic.AlertSettings
import com.aqm.app.logic.Format
import com.aqm.app.logic.HistoryRow
import com.aqm.app.logic.Link
import com.aqm.app.logic.LiveState
import com.aqm.app.logic.MinuteAggregator
import com.aqm.app.logic.TempUnit
import com.aqm.app.logic.Verdicts
import com.aqm.app.logic.Warmups
import com.aqm.app.protocol.Config
import com.aqm.app.protocol.Measurement
import com.aqm.app.protocol.Particles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

data class SavedDevice(val address: String, val name: String)

/**
 * App-wide state holder: owns the BLE connection, history and alerts, so they
 * outlive the activity (rotation, back to the home screen). One instance, in
 * [AqmApp]. Main thread only.
 */
class AqmController(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val prefs = app.getSharedPreferences("aqm", Context.MODE_PRIVATE)

    val ble = AqmBle(app, scope)
    val live: StateFlow<LiveState> get() = ble.live
    val scan: StateFlow<ScanUi> get() = ble.scan
    val bluetoothOn: StateFlow<Boolean> get() = ble.bluetoothOn
    val permissionsOk: StateFlow<Boolean> get() = ble.permissionsOk

    private val _saved = MutableStateFlow(loadSaved())
    val saved: StateFlow<SavedDevice?> = _saved

    private val _history = MutableStateFlow<List<HistoryRow>>(emptyList())
    val history: StateFlow<List<HistoryRow>> = _history

    private val _alerts = MutableStateFlow(loadAlerts())
    val alerts: StateFlow<AlertSettings> = _alerts

    private val _tempUnit = MutableStateFlow(
        if (prefs.getBoolean(KEY_FAHRENHEIT, false)) TempUnit.FAHRENHEIT else TempUnit.CELSIUS,
    )
    val tempUnit: StateFlow<TempUnit> = _tempUnit

    private val store = HistoryStore(File(app.filesDir, "history.csv"))
    private val aggregator = MinuteAggregator()
    private val alertLogic = AlertLogic()
    val notifier = Notifier(app)

    init {
        scope.launch {
            _history.value = withContext(io) { store.load(System.currentTimeMillis()) }
        }
        scope.launch { ble.measurements.collect { onMeasurement(it) } }
        scope.launch { ble.particleReadings.collect { onParticles(it) } }
        scope.launch {
            ble.live.map { it.link == Link.CONNECTED }.distinctUntilChanged().collect { connected ->
                if (!connected) aggregator.flush()?.let { save(it) }
            }
        }
        _saved.value?.let { ble.link(it.address, it.name) }
    }

    // ---- device ------------------------------------------------------------

    private var foreground = false
    private var connectVisible = false

    /** The activity is visible. The nearby list only scans while it is (saves battery). */
    fun setForeground(fg: Boolean) {
        foreground = fg
        ble.setForeground(fg)
        if (fg) {
            ble.refreshPermissions() // the user may have changed them in Settings
            updateService()
        }
        ble.setListScan(foreground && connectVisible)
    }

    /** The Connect screen is showing. */
    fun setConnectVisible(visible: Boolean) {
        connectVisible = visible
        ble.setListScan(foreground && connectVisible)
    }

    fun refreshPermissions() = ble.refreshPermissions()

    fun connect(f: Found) {
        val d = SavedDevice(f.address, f.name)
        prefs.edit().putString(KEY_ADDR, d.address).putString(KEY_NAME, d.name).apply()
        _saved.value = d
        ble.link(d.address, d.name)
        updateService()
    }

    /** Disconnect and forget, so the app goes back to "Find your AQM". */
    fun disconnect() {
        prefs.edit().remove(KEY_ADDR).remove(KEY_NAME).apply()
        _saved.value = null
        ble.forget()
        updateService()
    }

    fun setConfig(c: Config, done: (String?) -> Unit) {
        scope.launch { done(ble.writeConfig(c)) }
    }

    fun measureCo2Now(done: (String?) -> Unit) {
        scope.launch { done(ble.measureCo2Now()) }
    }

    fun measureParticlesNow(done: (String?) -> Unit) {
        scope.launch { done(ble.measureParticlesNow()) }
    }

    fun refreshStatus() {
        scope.launch { ble.refreshStatus() }
    }

    // ---- display -----------------------------------------------------------

    /** Display only: the AQM and the saved history stay in °C. */
    fun setTempUnit(u: TempUnit) {
        _tempUnit.value = u
        prefs.edit().putBoolean(KEY_FAHRENHEIT, u == TempUnit.FAHRENHEIT).apply()
    }

    // ---- alerts ------------------------------------------------------------

    fun setAlerts(a: AlertSettings) {
        _alerts.value = a
        prefs.edit()
            .putBoolean(KEY_ALERT_CO2, a.co2)
            .putBoolean(KEY_ALERT_PM, a.pm)
            .putBoolean(KEY_ALERT_BATT, a.battery)
            .apply()
        updateService()
    }

    /**
     * While an alert is on, a foreground service keeps the app connected in the
     * background. Only started while the app is visible (Android 12+ forbids
     * starting it from the background).
     */
    private fun updateService() {
        val a = _alerts.value
        val wanted = _saved.value != null && (a.co2 || a.pm || a.battery)
        val intent = Intent(app, AqmService::class.java)
        try {
            if (!wanted) {
                app.stopService(intent)
            } else if (foreground && BlePermissions.granted(app)) { // Android 14 requires BLUETOOTH_CONNECT for this service type
                app.startForegroundService(intent)
            }
        } catch (e: Exception) {
            Log.w("AqmController", "foreground service", e)
        }
    }

    fun notificationsAllowed(): Boolean = notifier.canPost()

    // ---- history -----------------------------------------------------------

    fun clearHistory() {
        _history.value = emptyList()
        scope.launch { withContext(io) { store.clear() } }
    }

    private fun onMeasurement(m: Measurement) {
        val s = ble.live.value
        val warm = Warmups.of(s, SystemClock.elapsedRealtime())
        val wall = System.currentTimeMillis()
        aggregator.add(
            wallMs = wall,
            co2New = if (m.co2New) m.co2Ppm else null,
            voc = if (warm.voc == null) m.vocIndex else null, // skip the warm-up ramp
            tempC = m.tempC,
            rh = m.humidity,
        )?.let { save(it) }

        val fired = alertLogic.onReadings(
            _alerts.value,
            co2Ppm = if (warm.co2 == null) m.co2Ppm else null,
            pm25 = s.currentPm25(SystemClock.elapsedRealtime()),
            batteryPercent = s.batteryPercent,
            usbPower = s.usbPower,
        )
        fired.forEach { notify(it, s) }
    }

    private fun onParticles(p: Particles) {
        if (p.isNew && p.usable && p.ageS <= 10) { // ageS: skip a stale first notification
            aggregator.add(System.currentTimeMillis(), pm25New = p.pm25)?.let { save(it) }
        }
    }

    private fun save(row: HistoryRow) {
        scope.launch {
            _history.value = withContext(io) { store.append(row, System.currentTimeMillis()) }
        }
    }

    private fun notify(kind: AlertKind, s: LiveState) {
        val name = s.name ?: "AQM"
        when (kind) {
            AlertKind.CO2_HIGH -> notifier.post(
                kind, "Time to open a window",
                "CO₂ is ${s.measurement?.co2Ppm?.let { Format.int(it) } ?: "above 1,200"} ppm at $name.",
            )
            AlertKind.PM_HIGH -> notifier.post(
                kind, "Lots of particles in the air",
                "PM2.5 is ${s.particles?.pm25?.let { Verdicts.formatPm(it) } ?: "above 35"} µg/m³ at $name.",
            )
            AlertKind.BATTERY_LOW -> notifier.post(
                kind, "$name battery is low",
                "${s.batteryPercent ?: "Under 15"} % left. Charge it over USB.",
            )
        }
    }

    // ---- prefs -------------------------------------------------------------

    private fun loadSaved(): SavedDevice? {
        val a = prefs.getString(KEY_ADDR, null) ?: return null
        return SavedDevice(a, prefs.getString(KEY_NAME, null) ?: "AQM")
    }

    private fun loadAlerts() = AlertSettings(
        co2 = prefs.getBoolean(KEY_ALERT_CO2, false),
        pm = prefs.getBoolean(KEY_ALERT_PM, false),
        battery = prefs.getBoolean(KEY_ALERT_BATT, false),
    )

    companion object {
        private const val KEY_ADDR = "device_address"
        private const val KEY_NAME = "device_name"
        private const val KEY_FAHRENHEIT = "temp_fahrenheit"
        private const val KEY_ALERT_CO2 = "alert_co2"
        private const val KEY_ALERT_PM = "alert_pm"
        private const val KEY_ALERT_BATT = "alert_battery"
    }
}

class AqmApp : Application() {
    lateinit var controller: AqmController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = AqmController(this)
    }
}
