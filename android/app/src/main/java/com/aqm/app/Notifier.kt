package com.aqm.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.aqm.app.logic.AlertKind
import com.aqm.app.logic.Format
import com.aqm.app.logic.Link
import com.aqm.app.logic.LiveState
import com.aqm.app.logic.TempUnit
import com.aqm.app.logic.Verdicts

/** Posts the "Tell me when" alerts. Plain framework APIs (minSdk 26 has channels). */
class Notifier(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        val channel = NotificationChannel(CHANNEL, "Air quality alerts", NotificationManager.IMPORTANCE_DEFAULT)
        channel.description = "High CO₂, high particles and low battery"
        manager?.createNotificationChannel(channel)
        val status = NotificationChannel(STATUS_CHANNEL, "Staying connected", NotificationManager.IMPORTANCE_LOW)
        status.description = "Shown while alerts keep the app connected in the background"
        status.setShowBadge(false)
        manager?.createNotificationChannel(status)
    }

    private fun openApp(requestCode: Int): PendingIntent? {
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return open?.let { PendingIntent.getActivity(context, requestCode, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
    }

    /** The foreground service's ongoing notification: latest readings in one line. */
    fun status(live: LiveState, temp: TempUnit): Notification {
        val name = live.name ?: "AQM"
        val m = live.measurement
        val text = when {
            live.link != Link.CONNECTED -> "Looking for $name…"
            m == null -> "Connected"
            else -> listOfNotNull(
                m.co2Ppm?.let { "CO₂ ${Format.int(it)} ppm" },
                live.currentPm25(SystemClock.elapsedRealtime())?.let { "PM2.5 ${Verdicts.formatPm(it)}" },
                m.vocIndex?.let { "VOCs $it" },
                m.tempC?.let { "${Format.oneDecimal(temp.fromC(it))} ${temp.symbol}" },
            ).joinToString(" · ").ifEmpty { "Warming up" }
        }
        return Notification.Builder(context, STATUS_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_aqm)
            .setContentTitle(if (live.link == Link.CONNECTED) "$name connected" else name)
            .setContentText(text)
            .setContentIntent(openApp(100))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    fun updateStatus(live: LiveState, temp: TempUnit) {
        try {
            manager?.notify(STATUS_ID, status(live, temp))
        } catch (_: SecurityException) {
        }
    }

    fun canPost(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun post(kind: AlertKind, title: String, text: String) {
        if (!canPost()) return
        val pi = openApp(kind.ordinal)
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_aqm)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try {
            manager?.notify(kind.ordinal + 1, n)
        } catch (_: SecurityException) {
            // permission revoked between the check and here
        }
    }

    companion object {
        private const val CHANNEL = "alerts"
        private const val STATUS_CHANNEL = "status"
        const val STATUS_ID = 100
    }
}
