package com.aqm.app

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the app (and so the BLE link, history and alerts) alive in the
 * background while any "Tell me when" alert is on. A "connected device"
 * foreground service with a quiet ongoing notification showing the latest
 * readings. Started and stopped by [AqmController.updateService].
 */
class AqmService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var updates: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as AqmApp
        val notifier = app.controller.notifier
        val controller = app.controller
        val n = notifier.status(controller.live.value, controller.tempUnit.value)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(Notifier.STATUS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(Notifier.STATUS_ID, n)
            }
        } catch (e: Exception) {
            // AqmController.updateService() checks every precondition (app visible,
            // Bluetooth permission) before starting us, so this shouldn't happen.
            // Don't stopSelf() here: stopping a service started with
            // startForegroundService() before startForeground() is itself a crash.
            Log.w("AqmService", "couldn't go foreground", e)
            return START_NOT_STICKY
        }
        if (updates?.isActive != true) {
            updates = scope.launch {
                while (isActive) {
                    delay(15_000) // readings in the notification: a quarter-minute is plenty
                    notifier.updateStatus(controller.live.value, controller.tempUnit.value)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
