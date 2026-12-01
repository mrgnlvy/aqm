package com.aqm.app.logic

/**
 * Fires once when a value crosses [onAt] (inclusive when [inclusive]) and
 * re-arms only after it falls back below [offBelow], so a reading hovering
 * around the threshold doesn't notify over and over.
 */
class Hysteresis(private val onAt: Double, private val offBelow: Double, private val inclusive: Boolean = true) {
    var active = false
        private set

    /** Returns true exactly when the alert should fire. Null input leaves the state alone. */
    fun update(v: Double?): Boolean {
        if (v == null) return false
        val over = if (inclusive) v >= onAt else v > onAt
        if (!active && over) {
            active = true
            return true
        }
        if (active && v < offBelow) active = false
        return false
    }

    fun reset() {
        active = false
    }
}

enum class AlertKind { CO2_HIGH, PM_HIGH, BATTERY_LOW }

data class AlertSettings(val co2: Boolean = true, val pm: Boolean = true, val battery: Boolean = false)

/** Decides when to notify. Pure; the app posts the notifications. */
class AlertLogic {
    private val co2 = Hysteresis(Thresholds.CO2_HIGH_FROM.toDouble(), 1100.0)
    private val pm = Hysteresis(Thresholds.PM25_MODERATE_MAX, 30.0, inclusive = false)
    // Battery uses negated values so "low" is "high": fire at <= 15 %, re-arm at >= 20 %.
    private val battery = Hysteresis(-15.0, -19.5)

    fun onReadings(settings: AlertSettings, co2Ppm: Int?, pm25: Double?, batteryPercent: Int?, usbPower: Boolean): List<AlertKind> {
        val out = ArrayList<AlertKind>(1)
        if (co2.update(co2Ppm?.toDouble()) && settings.co2) out.add(AlertKind.CO2_HIGH)
        if (pm.update(pm25) && settings.pm) out.add(AlertKind.PM_HIGH)
        val batt = if (usbPower) null else batteryPercent?.let { -it.toDouble() }
        if (usbPower) battery.reset()
        if (battery.update(batt) && settings.battery) out.add(AlertKind.BATTERY_LOW)
        return out
    }
}

/**
 * Android quietly returns no results to an app that starts more than 5 scans
 * in 30 s. This keeps us at 4: returns how long to wait before the next start.
 */
class ScanLimiter(private val maxStarts: Int = 4, private val windowMs: Long = 30_000L) {
    private val starts = ArrayDeque<Long>()

    fun waitMs(now: Long): Long {
        while (starts.isNotEmpty() && now - starts.first() >= windowMs) starts.removeFirst()
        return if (starts.size < maxStarts) 0 else starts.first() + windowMs - now
    }

    fun record(now: Long) {
        starts.addLast(now)
    }
}
