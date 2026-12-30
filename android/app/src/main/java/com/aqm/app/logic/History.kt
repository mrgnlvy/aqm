package com.aqm.app.logic

import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * One row per minute while connected (wall-clock ms at the start of the
 * minute). co2 / pm25 are only set in the minute a new reading arrived, so a
 * 5-minute CO2 cadence gives one CO2 value every 5 rows.
 */
data class HistoryRow(
    val tMs: Long,
    val co2: Int? = null,
    val voc: Int? = null,
    val pm25: Double? = null,
    val tempC: Double? = null,
    val rh: Double? = null,
)

data class Point(val tMs: Long, val v: Double)

/** Folds 1 s measurements into one [HistoryRow] per wall-clock minute. */
class MinuteAggregator {
    private var minute = Long.MIN_VALUE
    private var co2: Int? = null
    private var pm25: Double? = null
    private var vocSum = 0L
    private var vocN = 0
    private var tSum = 0.0
    private var tN = 0
    private var rhSum = 0.0
    private var rhN = 0

    /**
     * Adds one sample. Returns the finished row when [wallMs] starts a new
     * minute and the previous minute had data, else null.
     */
    fun add(
        wallMs: Long,
        co2New: Int? = null,
        voc: Int? = null,
        pm25New: Double? = null,
        tempC: Double? = null,
        rh: Double? = null,
    ): HistoryRow? {
        val m = Math.floorDiv(wallMs, 60_000L) * 60_000L
        val done = if (m != minute) flush() else null
        minute = m
        if (co2New != null) co2 = co2New
        if (pm25New != null) pm25 = pm25New
        if (voc != null) { vocSum += voc; vocN++ }
        if (tempC != null) { tSum += tempC; tN++ }
        if (rh != null) { rhSum += rh; rhN++ }
        return done
    }

    /** Finishes the current minute (e.g. on disconnect). */
    fun flush(): HistoryRow? {
        if (minute == Long.MIN_VALUE) return null
        val row = HistoryRow(
            tMs = minute,
            co2 = co2,
            voc = if (vocN > 0) Math.round(vocSum.toDouble() / vocN).toInt() else null,
            pm25 = pm25,
            tempC = if (tN > 0) round2(tSum / tN) else null,
            rh = if (rhN > 0) round2(rhSum / rhN) else null,
        )
        minute = Long.MIN_VALUE
        co2 = null; pm25 = null; vocSum = 0; vocN = 0; tSum = 0.0; tN = 0; rhSum = 0.0; rhN = 0
        return row.takeIf { it.co2 != null || it.voc != null || it.pm25 != null || it.tempC != null || it.rh != null }
    }

    private fun round2(v: Double) = Math.round(v * 100) / 100.0
}

enum class Span(val ms: Long, val bucketMs: Long, val label: String) {
    DAY(24 * 3_600_000L, 5 * 60_000L, "Day"),
    WEEK(7 * 24 * 3_600_000L, 60 * 60_000L, "Week"),
}

object Series {
    /** One metric's points, with temperatures converted to [temp] (rows are always °C). */
    fun of(rows: List<HistoryRow>, metric: Metric, temp: TempUnit = TempUnit.CELSIUS): List<Point> = rows.mapNotNull { r ->
        val v: Double? = when (metric) {
            Metric.CO2 -> r.co2?.toDouble()
            Metric.PM25 -> r.pm25
            Metric.VOC -> r.voc?.toDouble()
            Metric.TEMP -> r.tempC?.let { temp.fromC(it) }
            Metric.HUMIDITY -> r.rh
        }
        v?.let { Point(r.tMs, it) }
    }

    fun window(points: List<Point>, fromMs: Long, toMs: Long): List<Point> =
        points.filter { it.tMs in fromMs..toMs }

    /** Averages points into fixed buckets; each output point sits mid-bucket. Empty buckets are skipped. */
    fun bucket(points: List<Point>, fromMs: Long, bucketMs: Long): List<Point> {
        if (points.isEmpty()) return emptyList()
        val out = ArrayList<Point>()
        var cur = Long.MIN_VALUE
        var sum = 0.0
        var n = 0
        for (p in points) {
            val b = fromMs + Math.floorDiv(p.tMs - fromMs, bucketMs) * bucketMs
            if (b != cur && n > 0) {
                out.add(Point(cur + bucketMs / 2, sum / n))
                sum = 0.0; n = 0
            }
            cur = b
            sum += p.v; n++
        }
        if (n > 0) out.add(Point(cur + bucketMs / 2, sum / n))
        return out
    }

    /** Splits where consecutive points are more than [maxGapMs] apart (not connected then). */
    fun segments(points: List<Point>, maxGapMs: Long): List<List<Point>> {
        val out = ArrayList<List<Point>>()
        var cur = ArrayList<Point>()
        for (p in points) {
            if (cur.isNotEmpty() && p.tMs - cur.last().tMs > maxGapMs) {
                out.add(cur); cur = ArrayList()
            }
            cur.add(p)
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    /**
     * How long the value has been at or above [threshold] without a break,
     * ending at the newest point. Null if the newest point is below it or
     * older than [maxGapMs].
     */
    fun minutesAtOrAbove(points: List<Point>, threshold: Double, nowMs: Long, maxGapMs: Long): Int? {
        if (points.isEmpty()) return null
        var i = points.size - 1
        if (points[i].v < threshold || nowMs - points[i].tMs > maxGapMs) return null
        while (i > 0 && points[i - 1].v >= threshold && points[i].tMs - points[i - 1].tMs <= maxGapMs) i--
        return ((nowMs - points[i].tMs) / 60_000L).toInt()
    }

    /** Total time spent at or above [threshold], counting each interval between close-enough points. */
    fun timeAtOrAbove(points: List<Point>, threshold: Double, maxGapMs: Long): Long {
        var total = 0L
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val dt = b.tMs - a.tMs
            if (dt <= maxGapMs && a.v >= threshold) total += dt
        }
        return total
    }

    /** Time covered by data (sum of segment lengths). */
    fun coverage(points: List<Point>, maxGapMs: Long): Long =
        segments(points, maxGapMs).sumOf { if (it.size > 1) it.last().tMs - it.first().tMs else 0L }

    /** Change over the last hour (newest minus the value about an hour earlier), if there is enough data. */
    fun changeOverLastHour(points: List<Point>, nowMs: Long): Double? {
        val last = points.lastOrNull() ?: return null
        if (nowMs - last.tMs > 5 * 60_000L) return null
        val target = last.tMs - 3_600_000L
        val then = points.filter { kotlin.math.abs(it.tMs - target) <= 10 * 60_000L }
            .minByOrNull { kotlin.math.abs(it.tMs - target) } ?: return null
        return last.v - then.v
    }

    /** Max gap that still counts as continuous, for a metric measured every [intervalS] (null = not periodic). */
    fun maxGapMs(span: Span, intervalS: Int?): Long = when (span) {
        Span.WEEK -> 3 * 3_600_000L
        Span.DAY -> max(16 * 60_000L, (intervalS ?: 0) * 2500L)
    }

    /** Points to draw for a span: CO2 and PM keep their own readings over a day, everything else is bucketed. */
    fun forChart(points: List<Point>, metric: Metric, span: Span, nowMs: Long): List<Point> {
        val from = nowMs - span.ms
        val w = window(points, from, nowMs)
        val raw = span == Span.DAY && (metric == Metric.CO2 || metric == Metric.PM25)
        return if (raw) w else bucket(w, from, span.bucketMs)
    }
}

data class Band(val from: Double, val to: Double, val level: Level, val label: String)

data class ChartSpec(val yMin: Double, val yMax: Double, val bands: List<Band>, val yTicks: List<Double>, val decimals: Int)

object Charts {
    private fun up(v: Double, step: Double) = ceil(v / step) * step
    private fun down(v: Double, step: Double) = floor(v / step) * step

    /** [points] are in the units shown, so temperatures already in [temp]. */
    fun spec(metric: Metric, points: List<Point>, temp: TempUnit = TempUnit.CELSIUS): ChartSpec {
        val hi = points.maxOfOrNull { it.v }
        val lo = points.minOfOrNull { it.v }
        return when (metric) {
            Metric.CO2 -> {
                val top = max(1600.0, up(hi ?: 0.0, 400.0))
                ChartSpec(
                    400.0, top,
                    listOf(
                        Band(400.0, 800.0, Level.GOOD, "Fresh"),
                        Band(800.0, 1200.0, Level.MODERATE, "Stuffy"),
                        Band(1200.0, top, Level.POOR, "Open a window"),
                    ),
                    generateSequence(400.0) { it + 400.0 }.takeWhile { it <= top }.toList(), 0,
                )
            }
            Metric.PM25 -> {
                val top = max(50.0, up(hi ?: 0.0, 25.0))
                ChartSpec(
                    0.0, top,
                    listOf(
                        Band(0.0, Thresholds.PM25_CLEAN_MAX, Level.GOOD, "Clean"),
                        Band(Thresholds.PM25_CLEAN_MAX, Thresholds.PM25_MODERATE_MAX, Level.MODERATE, "Moderate"),
                        Band(Thresholds.PM25_MODERATE_MAX, top, Level.POOR, "High"),
                    ),
                    listOf(0.0, Thresholds.PM25_CLEAN_MAX, Thresholds.PM25_MODERATE_MAX, top), 0,
                )
            }
            Metric.VOC -> {
                val top = min(500.0, max(300.0, up(hi ?: 0.0, 100.0)))
                ChartSpec(
                    0.0, top,
                    listOf(
                        Band(0.0, 70.0, Level.GOOD, "Fresher"),
                        Band(70.0, 150.0, Level.NEUTRAL, "Usual"),
                        Band(150.0, 250.0, Level.MODERATE, "Elevated"),
                        Band(250.0, top, Level.POOR, "High"),
                    ),
                    generateSequence(0.0) { it + 100.0 }.takeWhile { it <= top }.toList(), 0,
                )
            }
            Metric.TEMP -> {
                val f = temp == TempUnit.FAHRENHEIT
                val minSpan = if (f) 8.0 else 4.0
                var a = down((lo ?: temp.fromC(20.0)) - 0.5, 1.0)
                var b = up((hi ?: temp.fromC(24.0)) + 0.5, 1.0)
                if (b - a < minSpan) { val mid = (a + b) / 2; a = floor(mid - minSpan / 2); b = a + minSpan }
                val step = when {
                    f && b - a > 30 -> 10.0
                    f && b - a > 12 -> 5.0
                    !f && b - a > 12 -> 4.0
                    else -> 2.0
                }
                ChartSpec(a, b, emptyList(), generateSequence(up(a, step)) { it + step }.takeWhile { it <= b }.toList(), 0)
            }
            Metric.HUMIDITY -> {
                val a = min(20.0, down(lo ?: 20.0, 10.0))
                val b = max(80.0, up(hi ?: 80.0, 10.0))
                ChartSpec(
                    a, b,
                    listOf(Band(Thresholds.RH_COMFY_MIN, Thresholds.RH_COMFY_MAX, Level.GOOD, "Comfy")),
                    listOf(a, 30.0, 60.0, b).distinct().sorted(), 0,
                )
            }
        }
    }
}

data class Insight(val title: String, val body: String)

object Insights {
    private fun partOfDay(tMs: Long, zone: ZoneId): String = when (Instant.ofEpochMilli(tMs).atZone(zone).hour) {
        in 0..5, 22, 23 -> "Overnight"
        in 6..11 -> "In the morning"
        in 12..17 -> "In the afternoon"
        else -> "In the evening"
    }

    private fun dayName(tMs: Long, nowMs: Long, zone: ZoneId, locale: Locale): String {
        val d = Instant.ofEpochMilli(tMs).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return when (d) {
            today -> "Today"
            today.minusDays(1) -> "Yesterday"
            else -> "On " + d.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
        }
    }

    private fun peakWhen(tMs: Long, nowMs: Long, span: Span, zone: ZoneId, locale: Locale) =
        if (span == Span.DAY) partOfDay(tMs, zone) else dayName(tMs, nowMs, zone, locale)

    /**
     * A plain-language summary of [points] (already limited to the span).
     * Null when there's too little data to say anything.
     */
    fun of(
        metric: Metric,
        points: List<Point>,
        span: Span,
        nowMs: Long,
        maxGapMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        temp: TempUnit = TempUnit.CELSIUS,
    ): Insight? {
        if (points.size < 2) return null
        val peak = points.maxByOrNull { it.v }!!
        val low = points.minByOrNull { it.v }!!
        val whenPeak = peakWhen(peak.tMs, nowMs, span, zone, locale)
        fun n(v: Double) = Format.int(Math.round(v).toInt(), locale)
        return when (metric) {
            Metric.CO2 -> {
                val stuffy = Series.timeAtOrAbove(points, Thresholds.CO2_FRESH_BELOW.toDouble(), maxGapMs)
                when {
                    peak.v >= Thresholds.CO2_HIGH_FROM -> {
                        val recovery = recovery(points, peak, Thresholds.CO2_HIGH_FROM.toDouble(), Thresholds.CO2_FRESH_BELOW.toDouble(), maxGapMs)
                        val tail = recovery?.let { " After its last high reading it was back to fresh within ${within(it)}." } ?: ""
                        Insight("$whenPeak it reached ${n(peak.v)} ppm", "The room was stuffy (above 800 ppm) for ${Format.duration(stuffy)} in total.$tail")
                    }
                    peak.v >= Thresholds.CO2_FRESH_BELOW ->
                        Insight("It got stuffy at times", "CO₂ was above 800 ppm for ${Format.duration(stuffy)} in total, peaking at ${n(peak.v)} ppm ${whenPeak.replaceFirstChar { it.lowercase(locale) }}.")
                    else ->
                        Insight("Fresh the whole time", "CO₂ stayed under 800 ppm. The highest reading was ${n(peak.v)} ppm.")
                }
            }
            Metric.PM25 -> {
                val dirty = Series.timeAtOrAbove(points, Thresholds.PM25_CLEAN_MAX, maxGapMs)
                val pk = Verdicts.formatPm(peak.v, locale)
                when {
                    peak.v > Thresholds.PM25_MODERATE_MAX ->
                        Insight("$whenPeak it reached $pk µg/m³", "PM2.5 was above the clean range for ${Format.duration(dirty)} in total. Cooking, candles, smoke and traffic are common causes.")
                    peak.v > Thresholds.PM25_CLEAN_MAX ->
                        Insight("Mostly clean", "PM2.5 went above 9 µg/m³ for ${Format.duration(dirty)} in total, peaking at $pk µg/m³.")
                    else -> Insight("Clean the whole time", "PM2.5 stayed at or under 9 µg/m³. The highest reading was $pk µg/m³.")
                }
            }
            Metric.VOC -> when {
                peak.v > Thresholds.VOC_USUAL_MAX ->
                    Insight("$whenPeak it reached ${n(peak.v)}", "Cooking, cleaning products, paint and new furniture push the VOC index up. 100 is this room's normal.")
                else -> Insight("About usual", "The VOC index stayed between ${n(low.v)} and ${n(peak.v)}. 100 is this room's normal.")
            }
            Metric.TEMP -> {
                val avg = points.sumOf { it.v } / points.size
                Insight(
                    "Between ${Format.oneDecimal(low.v, locale)} and ${Format.oneDecimal(peak.v, locale)} ${temp.symbol}",
                    "The average was ${Format.oneDecimal(avg, locale)} ${temp.symbol}. The AQM measures right where it is, so a pocket or a sunny spot reads warmer.",
                )
            }
            Metric.HUMIDITY -> {
                val total = Series.coverage(points, maxGapMs).coerceAtLeast(1)
                var inRange = 0L
                for (i in 1 until points.size) {
                    val dt = points[i].tMs - points[i - 1].tMs
                    val v = points[i - 1].v
                    if (dt <= maxGapMs && v >= Thresholds.RH_COMFY_MIN && v <= Thresholds.RH_COMFY_MAX) inRange += dt
                }
                val pct = (100.0 * inRange / total).coerceIn(0.0, 100.0)
                Insight(
                    "Between ${n(low.v)} and ${n(peak.v)} %",
                    "It was in the comfortable range (30–60 %) ${n(pct)} % of the time.",
                )
            }
        }
    }

    private fun within(ms: Long): String {
        val d = Format.duration(ms)
        return if (d == "under a minute") "a minute" else d.removePrefix("about ")
    }

    /** Time from the last point at/above [high] (at or after the peak) to the next point below [ok]. */
    private fun recovery(points: List<Point>, peak: Point, high: Double, ok: Double, maxGapMs: Long): Long? {
        val start = points.indexOf(peak)
        var lastHigh = start
        for (i in start + 1 until points.size) {
            if (points[i].tMs - points[i - 1].tMs > maxGapMs) return null
            if (points[i].v >= high) lastHigh = i
            if (points[i].v < ok) return points[i].tMs - points[lastHigh].tMs
        }
        return null
    }
}
