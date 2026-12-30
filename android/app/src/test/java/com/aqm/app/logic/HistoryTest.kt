package com.aqm.app.logic

import com.aqm.app.data.HistoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

class HistoryTest {
    private val utc: ZoneId = ZoneOffset.UTC
    private val us = Locale.US
    private val min = 60_000L

    private fun at(h: Int, m: Int = 0, day: Int = 15): Long =
        LocalDateTime.of(2026, 10, day, h, m).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test
    fun aggregatorMakesOneRowPerMinute() {
        val a = MinuteAggregator()
        val t0 = at(12)
        assertNull(a.add(t0, voc = 100, tempC = 23.0, rh = 40.0))
        assertNull(a.add(t0 + 30_000, voc = 102, tempC = 23.2, rh = 41.0, co2New = 650))
        val row = a.add(t0 + 60_000, voc = 90, tempC = 23.4, rh = 42.0)!!
        assertEquals(t0, row.tMs)
        assertEquals(650, row.co2)
        assertEquals(101, row.voc)
        assertEquals(23.1, row.tempC!!, 1e-9)
        assertEquals(40.5, row.rh!!, 1e-9)
        assertNull(row.pm25)
        val last = a.flush()!!
        assertEquals(t0 + 60_000, last.tMs)
        assertNull(last.co2) // CO2 only in the minute a new reading arrived
        assertNull(a.flush())
    }

    @Test
    fun segmentsAndBuckets() {
        val pts = listOf(Point(0, 1.0), Point(min, 3.0), Point(2 * min, 5.0), Point(60 * min, 7.0))
        val segs = Series.segments(pts, 16 * min)
        assertEquals(2, segs.size)
        assertEquals(3, segs[0].size)
        val b = Series.bucket(pts, 0, 5 * min)
        assertEquals(listOf(Point(150_000, 3.0), Point(60 * min + 150_000, 7.0)), b)
        assertEquals(2 * min, Series.coverage(pts, 16 * min))
    }

    @Test
    fun minutesAboveThreshold() {
        val now = at(12)
        val pts = listOf(
            Point(now - 50 * min, 700.0),
            Point(now - 45 * min, 820.0),
            Point(now - 40 * min, 900.0),
            Point(now - 35 * min, 950.0),
            Point(now - 5 * min, 1000.0), // 30 min gap: break
            Point(now, 1040.0),
        )
        assertEquals(5, Series.minutesAtOrAbove(pts, 800.0, now, 16 * min))
        assertEquals(45, Series.minutesAtOrAbove(pts, 800.0, now, 31 * min))
        assertNull(Series.minutesAtOrAbove(pts, 1100.0, now, 16 * min))
        assertNull(Series.minutesAtOrAbove(pts, 800.0, now + 20 * min, 16 * min)) // stale
    }

    @Test
    fun timeAboveAndChange() {
        val pts = (0..12).map { Point(it * 5 * min, if (it in 3..8) 900.0 else 600.0) }
        assertEquals(30 * min, Series.timeAtOrAbove(pts, 800.0, 16 * min))
        val temps = (0..60).map { Point(it * min, 22.0 + it * 0.01) }
        assertEquals(0.6, Series.changeOverLastHour(temps, 60 * min)!!, 1e-9)
        assertNull(Series.changeOverLastHour(temps.take(30), 30 * min))
    }

    @Test
    fun chartSpecs() {
        val co2 = Charts.spec(Metric.CO2, listOf(Point(0, 1300.0)))
        assertEquals(400.0, co2.yMin, 0.0)
        assertEquals(1600.0, co2.yMax, 0.0)
        assertEquals(listOf(400.0, 800.0, 1200.0, 1600.0), co2.yTicks)
        assertEquals(3, co2.bands.size)
        assertEquals(2000.0, Charts.spec(Metric.CO2, listOf(Point(0, 1900.0))).yMax, 0.0)
        val t = Charts.spec(Metric.TEMP, listOf(Point(0, 22.2), Point(1, 22.6)))
        assertTrue(t.yMax - t.yMin >= 4)
        assertTrue(t.yMin <= 22.2 && t.yMax >= 22.6)
        val rh = Charts.spec(Metric.HUMIDITY, listOf(Point(0, 45.0)))
        assertEquals(listOf(20.0, 30.0, 60.0, 80.0), rh.yTicks)
        assertEquals(50.0, Charts.spec(Metric.PM25, emptyList()).yMax, 0.0)
    }

    @Test
    fun fahrenheitSeriesChartAndInsight() {
        val rows = listOf(HistoryRow(0, tempC = 20.0), HistoryRow(60 * min, tempC = 25.0))
        val f = Series.of(rows, Metric.TEMP, TempUnit.FAHRENHEIT)
        assertEquals(68.0, f[0].v, 1e-9)
        assertEquals(77.0, f[1].v, 1e-9)
        assertEquals(9.0, Series.changeOverLastHour(f, 60 * min)!!, 1e-9) // a difference: no +32
        val spec = Charts.spec(Metric.TEMP, f, TempUnit.FAHRENHEIT)
        assertTrue(spec.yMin <= 68.0 && spec.yMax >= 77.0)
        assertTrue(spec.yTicks.size in 3..7)
        val empty = Charts.spec(Metric.TEMP, emptyList(), TempUnit.FAHRENHEIT)
        assertTrue(empty.yMin in 60.0..68.0 && empty.yMax - empty.yMin >= 8)
        val i = Insights.of(Metric.TEMP, f, Span.DAY, 60 * min, 16 * min, utc, us, TempUnit.FAHRENHEIT)!!
        assertEquals("Between 68.0 and 77.0 °F", i.title)
        assertTrue(i.body, i.body.startsWith("The average was 72.5 °F."))
        assertEquals(45.0, Series.of(listOf(HistoryRow(0, rh = 45.0)), Metric.HUMIDITY, TempUnit.FAHRENHEIT)[0].v, 0.0)
    }

    @Test
    fun chartGapFollowsTheInterval() {
        assertEquals(16 * min, Series.maxGapMs(Span.DAY, null))
        assertEquals(16 * min, Series.maxGapMs(Span.DAY, 300))
        assertEquals(150 * min, Series.maxGapMs(Span.DAY, 3600))
    }

    /** The mockup's story: stuffy overnight, peak 1,300, window opened in the morning. */
    @Test
    fun co2InsightOvernight() {
        val now = at(9, 0, 16)
        val pts = ArrayList<Point>()
        var t = at(9, 0, 15)
        while (t <= now) {
            val h = (t - at(0, 0, 15)) / 3_600_000.0
            val v = when {
                h < 20 -> 600.0               // day before: fresh until 20:00
                h < 23 -> 900.0               // stuffy evening
                h < 31 -> 1300.0              // overnight above 1,200 (23:00 → 07:00)
                h < 31.25 -> 1000.0           // window open...
                else -> 650.0                 // ...fresh by 07:20
            }
            pts.add(Point(t, if (t == at(3, 0, 16)) 1310.0 else v))
            t += 5 * min
        }
        val i = Insights.of(Metric.CO2, pts, Span.DAY, now, 16 * min, utc, us)!!
        assertEquals("Overnight it reached 1,310 ppm", i.title)
        assertTrue(i.body, i.body.startsWith("The room was stuffy (above 800 ppm) for about 11 hours in total."))
        assertTrue(i.body, i.body.endsWith("back to fresh within 20 minutes."))
    }

    @Test
    fun otherInsights() {
        val now = at(12)
        val fresh = (0..10).map { Point(now - it * 5 * min, 600.0 + it) }.reversed()
        assertEquals("Fresh the whole time", Insights.of(Metric.CO2, fresh, Span.DAY, now, 16 * min, utc, us)!!.title)
        val stuffy = (0..10).map { Point(now - it * 5 * min, if (it == 3) 1040.0 else 700.0) }.reversed()
        val s = Insights.of(Metric.CO2, stuffy, Span.DAY, now, 16 * min, utc, us)!!
        assertEquals("It got stuffy at times", s.title)
        assertTrue(s.body, s.body.endsWith("peaking at 1,040 ppm in the morning."))
        val week = Insights.of(Metric.CO2, listOf(Point(at(12, 0, 13), 1250.0), Point(at(12, 5, 13), 700.0)), Span.WEEK, now, 3 * 3_600_000L, utc, us)!!
        assertEquals("On Tuesday it reached 1,250 ppm", week.title)
        val temp = Insights.of(Metric.TEMP, listOf(Point(0, 21.0), Point(min, 23.0)), Span.DAY, now, 16 * min, utc, us)!!
        assertEquals("Between 21.0 and 23.0 °C", temp.title)
        val rh = Insights.of(Metric.HUMIDITY, listOf(Point(0, 40.0), Point(min, 70.0), Point(2 * min, 50.0)), Span.DAY, now, 16 * min, utc, us)!!
        assertEquals("It was in the comfortable range (30–60 %) 50 % of the time.", rh.body)
        assertNull(Insights.of(Metric.VOC, listOf(Point(0, 100.0)), Span.DAY, now, 16 * min, utc, us))
    }

    @Test
    fun storeRoundTripAndPrune() {
        val dir = Files.createTempDirectory("aqm").toFile()
        val f = File(dir, "history.csv")
        val now = at(12)
        val s = HistoryStore(f)
        s.load(now)
        s.append(HistoryRow(now - 9 * 24 * 3_600_000L, co2 = 500), now) // older than 8 days
        s.append(HistoryRow(now - 2 * min, co2 = 600, voc = 100, tempC = 23.45, rh = 40.0), now)
        s.append(HistoryRow(now - min, voc = 101, pm25 = 4.5), now)
        assertEquals(3, s.rows().size)
        val again = HistoryStore(f).load(now)
        assertEquals(2, again.size) // the 9-day-old row is dropped on load
        assertEquals(HistoryRow(now - 2 * min, co2 = 600, voc = 100, tempC = 23.45, rh = 40.0), again[0])
        assertEquals(4.5, again[1].pm25!!, 1e-9)
        assertNotNull(HistoryStore.parse("1,,,,,"))
        assertNull(HistoryStore.parse("garbage"))
        // The same minute again (reconnect) merges instead of dropping the first part
        val s3 = HistoryStore(f)
        s3.load(now)
        s3.append(HistoryRow(now - min, co2 = 650), now)
        val merged = HistoryStore(f).load(now).last()
        assertEquals(650, merged.co2)
        assertEquals(101, merged.voc)
        // A minute that goes backwards replaces later rows instead of corrupting order
        val s2 = HistoryStore(f)
        s2.load(now)
        s2.append(HistoryRow(now - 2 * min, co2 = 700), now)
        assertEquals(listOf(now - 2 * min), HistoryStore(f).load(now).map { it.tMs })
        dir.deleteRecursively()
    }
}
