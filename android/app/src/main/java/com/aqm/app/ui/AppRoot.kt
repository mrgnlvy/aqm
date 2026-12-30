package com.aqm.app.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.aqm.app.AqmController
import com.aqm.app.ble.BlePermissions
import com.aqm.app.logic.AlertSettings
import com.aqm.app.logic.Metric
import com.aqm.app.logic.Span
import kotlinx.coroutines.delay

/** Top level: the Connect flow until an AQM is chosen, then Now / History / Device. */
@Composable
fun AppRoot(controller: AqmController, appVersion: String) {
    val live by controller.live.collectAsState()
    val scan by controller.scan.collectAsState()
    val bluetoothOn by controller.bluetoothOn.collectAsState()
    val permissionsOk by controller.permissionsOk.collectAsState()
    val saved by controller.saved.collectAsState()
    val history by controller.history.collectAsState()
    val alerts by controller.alerts.collectAsState()
    val tempUnit by controller.tempUnit.collectAsState()

    // One tick a second drives every "… ago" and countdown.
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            value = SystemClock.elapsedRealtime()
            delay(1_000)
        }
    }
    val wallNow = remember(now) { System.currentTimeMillis() }

    val context = LocalContext.current
    var askedPermissions by rememberSaveable { mutableStateOf(false) }
    val locationOff = remember(now / 5_000) { BlePermissions.locationOffBlocksScan(context) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        askedPermissions = true
        controller.refreshPermissions()
    }
    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        controller.refreshPermissions()
    }
    var alertsWaitingForPermission by remember { mutableStateOf<AlertSettings?>(null) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val a = alertsWaitingForPermission
        if (granted && a != null) controller.setAlerts(a)
        alertsWaitingForPermission = null
    }

    val blocker = when {
        !permissionsOk -> {
            val activity = context as? Activity
            val permanentlyDenied = askedPermissions && activity != null &&
                BlePermissions.required().none { activity.shouldShowRequestPermissionRationale(it) }
            if (permanentlyDenied) Blocker.PERMISSION_SETTINGS else Blocker.PERMISSION
        }
        !bluetoothOn -> Blocker.BLUETOOTH_OFF
        locationOff -> Blocker.LOCATION_OFF
        else -> Blocker.NONE
    }

    val fix: () -> Unit = {
        try {
            when (blocker) {
                Blocker.PERMISSION -> permissionLauncher.launch(BlePermissions.required())
                Blocker.PERMISSION_SETTINGS -> context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                )
                Blocker.BLUETOOTH_OFF -> enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                Blocker.LOCATION_OFF -> context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                Blocker.NONE -> Unit
            }
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
            controller.refreshPermissions()
        }
    }

    // Landscape: keep content clear of a side navigation bar or display cutout.
    // (Each screen pads the top/bottom bars itself; this consumes the sides.)
    Box(
        Modifier
            .fillMaxSize()
            .background(AqmColors.Ground)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        val device = saved
        if (device == null) {
            val searchStart = remember { SystemClock.elapsedRealtime() }
            DisposableEffect(Unit) {
                controller.setConnectVisible(true)
                onDispose { controller.setConnectVisible(false) }
            }
            ConnectScreen(
                scan = scan,
                blocker = blocker,
                searchingForS = ((now - searchStart) / 1000).toInt(),
                onFix = fix,
                onConnect = { controller.connect(it) },
            )
        } else {
            var tab by rememberSaveable { mutableStateOf(Tab.NOW) }
            var metric by rememberSaveable { mutableStateOf(Metric.CO2) }
            var span by rememberSaveable { mutableStateOf(Span.DAY) }
            var actionMessage by remember { mutableStateOf<String?>(null) }

            BackHandler(enabled = tab != Tab.NOW) { tab = Tab.NOW }

            val banner = when (blocker) {
                Blocker.NONE -> null
                Blocker.PERMISSION, Blocker.PERMISSION_SETTINGS ->
                    "Bluetooth access needed" to "Allow Nearby devices so the app can reconnect to ${device.name}."
                Blocker.BLUETOOTH_OFF -> "Bluetooth is off" to "Turn it on to reconnect to ${device.name}."
                Blocker.LOCATION_OFF -> "Location is off" to "Android 11 and older need Location on to find Bluetooth devices."
            }

            when (tab) {
                Tab.NOW -> NowScreen(
                    live = live,
                    history = history,
                    now = now,
                    wallNow = wallNow,
                    bluetoothOn = bluetoothOn,
                    banner = banner,
                    onBanner = fix,
                    onOpen = {
                        metric = it
                        actionMessage = null
                        tab = Tab.HISTORY
                    },
                    onTab = { tab = it },
                    tempUnit = tempUnit,
                )
                Tab.HISTORY -> HistoryScreen(
                    metric = metric,
                    onMetric = {
                        metric = it
                        actionMessage = null
                    },
                    span = span,
                    onSpan = { span = it },
                    live = live,
                    history = history,
                    now = now,
                    wallNow = wallNow,
                    message = actionMessage,
                    onBack = { tab = Tab.NOW },
                    onMeasureCo2 = { controller.measureCo2Now { actionMessage = it } },
                    onMeasurePm = { controller.measureParticlesNow { actionMessage = it } },
                    tempUnit = tempUnit,
                )
                Tab.DEVICE -> {
                    LaunchedEffect(Unit) { controller.refreshStatus() }
                    DeviceScreen(
                        live = live,
                        now = now,
                        alerts = alerts,
                        appVersion = appVersion,
                        onBack = { tab = Tab.NOW },
                        onConfig = { c, done -> controller.setConfig(c, done) },
                        onAlerts = { a ->
                            val turningOn = (a.co2 && !alerts.co2) || (a.pm && !alerts.pm) || (a.battery && !alerts.battery)
                            if (turningOn && Build.VERSION.SDK_INT >= 33 && !controller.notificationsAllowed()) {
                                alertsWaitingForPermission = a
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                controller.setAlerts(a)
                            }
                        },
                        onDisconnect = {
                            controller.disconnect()
                            tab = Tab.NOW
                        },
                        onClearHistory = { controller.clearHistory() },
                        tempUnit = tempUnit,
                        onTempUnit = { controller.setTempUnit(it) },
                    )
                }
            }
        }
    }
}
