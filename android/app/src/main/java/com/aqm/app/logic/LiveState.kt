package com.aqm.app.logic

import com.aqm.app.protocol.Config
import com.aqm.app.protocol.Measurement
import com.aqm.app.protocol.Particles
import com.aqm.app.protocol.Status

enum class Link { IDLE, SEARCHING, CONNECTING, CONNECTED }

/**
 * Everything the app knows about the AQM. Times are in the clock passed to
 * the reducer (SystemClock.elapsedRealtime() in the app), never wall time.
 */
data class LiveState(
    val link: Link = Link.IDLE,
    val name: String? = null,
    val address: String? = null,
    val firmware: String? = null,
    val measurement: Measurement? = null,
    val measurementAt: Long = 0,
    val status: Status? = null,
    val statusAt: Long = 0,
    val config: Config? = null,
    /** Null until the app has seen the AQM's GATT table once. */
    val particlesFitted: Boolean? = null,
    val particles: Particles? = null,
    val particlesAt: Long = 0,
    val batteryLevel: Int? = null,
    /** When the CO2 value in [measurement] was taken. */
    val co2At: Long? = null,
    /** Estimated moment the sensors were switched on (start of warm-up). */
    val sensorsOnAt: Long? = null,
    /** This connection has seen the VOC index still learning / no CO2 yet. */
    val sawVocLearning: Boolean = false,
    val sawNoCo2: Boolean = false,
    val co2RequestedAt: Long? = null,
    val pmRequestedAt: Long? = null,
    /** When the current connection was set up (lower bound for "time since on"). */
    val connectedAt: Long? = null,
    val message: String? = null,
) {
    val connected: Boolean get() = link == Link.CONNECTED

    /** A "measure now" request is still waiting for its reading (gives up after 30 s). */
    fun co2Pending(now: Long): Boolean = co2RequestedAt?.let { now - it < REQUEST_TIMEOUT_MS } == true
    fun pmPending(now: Long): Boolean = pmRequestedAt?.let { now - it < PM_REQUEST_TIMEOUT_MS } == true

    /** Seconds since the particle reading in [particles] was taken. */
    fun particlesAgeS(now: Long): Long? = particles?.let { (now - particlesAt) / 1000 + it.ageS }

    /**
     * PM2.5 when it describes the air now: settled, opening clear, and not left
     * over from before particle measurement was switched off or stopped.
     */
    fun currentPm25(now: Long): Double? {
        val p = particles?.takeIf { particlesFitted == true && it.usable } ?: return null
        val periodS = config?.pmIntervalS ?: p.periodS
        val maxAgeS = maxOf(PM_MAX_AGE_S, periodS * 5L / 2)
        return p.pm25.takeIf { particlesAgeS(now)!! <= maxAgeS }
    }

    /**
     * The firmware has the Particles characteristic but no BMV080 has answered:
     * the health bit is clear and no reading came, well past warm-up. Says
     * nothing while particle measurement is off, as the sensor isn't used then.
     */
    fun particlesNotDetected(now: Long): Boolean =
        particlesFitted == true && config?.pmIntervalS != 0 && particles?.valid != true &&
            status != null && !status.sensorOk(Status.SENSOR_BMV080) &&
            connectedAt != null && now - connectedAt >= Live.PM_GIVE_UP_S * 1000L

    /** Show particle readings, history actions and alerts. */
    fun showParticles(now: Long): Boolean = particlesFitted == true && !particlesNotDetected(now)

    /** Battery %, or null when there's no battery to report (e.g. none fitted). */
    val batteryPercent: Int?
        get() {
            val m = measurement ?: return null
            if (m.batteryMv == null) return null
            return status?.batteryPercent ?: batteryLevel
        }

    val usbPower: Boolean get() = measurement?.usbPower ?: status?.usbPower ?: false

    val firmwareNewerThanApp: Boolean
        get() = measurement?.newerThanApp == true || status?.newerThanApp == true ||
            (config?.version ?: 0) > com.aqm.app.protocol.AqmProtocol.KNOWN_VERSION

    companion object {
        const val REQUEST_TIMEOUT_MS = 30_000L

        /** The BMV080 starts its laser, then integrates for about 10 s and can take 30 s to settle. */
        const val PM_REQUEST_TIMEOUT_MS = 60_000L
        private const val PM_MAX_AGE_S = 15 * 60L
    }
}

object Live {
    /** Typical times after the sensors switch on (firmware 0.5.x). */
    const val FIRST_CO2_S = 13
    const val VOC_BLACKOUT_S = 45
    const val VOC_SETTLED_S = 120
    const val PM_SETTLED_S = 30

    /**
     * Rev 1 read 5-6 °F above a reference thermometer a minute after start-up
     * and matched it at 50 min. When it settled in between wasn't measured, so
     * this only drives a hint; the values are not altered.
     */
    const val TEMP_SETTLED_S = 20 * 60

    /** Past these, a missing reading is a sensor problem, not warm-up. */
    const val CO2_GIVE_UP_S = 60
    const val VOC_GIVE_UP_S = 150
    const val PM_GIVE_UP_S = 120
    private const val UPTIME_TRUST_S = 300

    fun connecting(s: LiveState, name: String?, address: String): LiveState =
        s.copy(link = Link.CONNECTING, name = name ?: s.name, address = address, message = null)

    /** A new connection: forget per-connection tracking, keep last values for display. */
    fun connected(s: LiveState, particlesFitted: Boolean, now: Long): LiveState = s.copy(
        link = Link.CONNECTED,
        connectedAt = now,
        particlesFitted = particlesFitted,
        particles = if (particlesFitted) s.particles else null,
        sensorsOnAt = null,
        sawVocLearning = false,
        sawNoCo2 = false,
        co2RequestedAt = null,
        pmRequestedAt = null,
        message = null,
    )

    fun onStatus(s: LiveState, st: Status, now: Long): LiveState {
        // On battery the AQM boots straight into ON, so a small uptime is the
        // time since the sensors came on. On USB it boots into standby and is
        // turned on later, so uptime says nothing; onMeasurement's clues
        // (VOC index coming alive, first CO2 reading) take over.
        val onAt = s.sensorsOnAt
            ?: if (st.railOn && !st.usbPower && st.uptimeS <= UPTIME_TRUST_S) {
                now - st.uptimeS * 1000L
            } else {
                null
            }
        return s.copy(status = st, statusAt = now, co2At = st.co2AgeS?.let { now - it * 1000L }, sensorsOnAt = onAt)
    }

    fun onMeasurement(s: LiveState, m: Measurement, now: Long): LiveState {
        var onAt = s.sensorsOnAt
        // Learning = the SGP40 answers (raw valid) but the index isn't ready. A failed
        // read clears both flags, so a one-off I2C glitch doesn't look like a restart.
        val learning = m.vocRaw != null && m.vocIndex == null
        if (m.vocIndex != null && s.sawVocLearning && onAt == null) {
            onAt = now - VOC_BLACKOUT_S * 1000L // just watched the VOC index come alive
        }
        if (m.co2Ppm != null && s.sawNoCo2 && onAt == null && m.co2New) {
            onAt = now - FIRST_CO2_S * 1000L // just watched the first CO2 reading arrive
        }
        val co2At = when {
            m.co2Ppm == null -> null
            m.co2New -> now
            else -> s.co2At ?: now
        }
        return s.copy(
            measurement = m,
            measurementAt = now,
            co2At = co2At,
            sensorsOnAt = onAt,
            sawVocLearning = s.sawVocLearning || learning,
            sawNoCo2 = s.sawNoCo2 || m.co2Ppm == null,
            co2RequestedAt = if (m.co2New) null else s.co2RequestedAt,
        )
    }

    fun onParticles(s: LiveState, p: Particles, now: Long): LiveState = s.copy(
        particles = p,
        particlesAt = now,
        pmRequestedAt = if (p.isNew) null else s.pmRequestedAt,
    )
}

/** Progress of one sensor's warm-up. Nulls = unknown (shown as an indeterminate bar). */
data class Progress(val fraction: Float?, val secondsLeft: Int?)

data class Warmup(
    val co2: Progress?,
    val voc: Progress?,
    val pm: Progress?,
    /** Seconds since the sensors came on, if known. */
    val onForS: Int?,
    /** Temperature (and so humidity) may still be off after start-up. Not part of [active]. */
    val tempSettling: Boolean = false,
) {
    val active: Boolean get() = co2 != null || voc != null || pm != null
}

object Warmups {
    private fun progress(elapsedS: Int?, totalS: Int): Progress =
        if (elapsedS == null) {
            Progress(null, null)
        } else {
            Progress(
                (elapsedS.toFloat() / totalS).coerceIn(0.02f, 1f),
                (totalS - elapsedS).coerceAtLeast(0),
            )
        }

    fun of(s: LiveState, now: Long): Warmup {
        val m = s.measurement ?: return Warmup(null, null, null, null)
        val elapsed = s.sensorsOnAt?.let { ((now - it) / 1000).toInt().coerceAtLeast(0) }
        // The sensors have been on at least as long as we've been connected.
        val atLeast = elapsed ?: s.connectedAt?.let { ((now - it) / 1000).toInt().coerceAtLeast(0) } ?: 0
        val co2Off = s.config?.co2IntervalS == 0
        val co2 = if (!co2Off && m.co2Ppm == null && atLeast < Live.CO2_GIVE_UP_S) progress(elapsed, Live.FIRST_CO2_S) else null
        val voc = when {
            m.vocRaw != null && m.vocIndex == null && atLeast < Live.VOC_GIVE_UP_S -> progress(elapsed, Live.VOC_SETTLED_S)
            m.vocIndex != null && elapsed != null && elapsed < Live.VOC_SETTLED_S -> progress(elapsed, Live.VOC_SETTLED_S)
            else -> null
        }
        val pmOff = s.config?.pmIntervalS == 0
        val p = s.particles
        val pmWaiting = p == null || p.warmingUp || !p.valid
        val pm = if (s.particlesFitted == true && !pmOff && pmWaiting && atLeast < Live.PM_GIVE_UP_S) {
            progress(elapsed, Live.PM_SETTLED_S)
        } else {
            null
        }
        return Warmup(co2, voc, pm, elapsed?.takeIf { it < 600 }, tempSettling = elapsed != null && elapsed < Live.TEMP_SETTLED_S)
    }
}
