package com.aqm.app.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aqm.app.R
import com.aqm.app.logic.ChartSpec
import com.aqm.app.logic.Charts
import com.aqm.app.logic.Format
import com.aqm.app.logic.HistoryRow
import com.aqm.app.logic.Insights
import com.aqm.app.logic.LiveState
import com.aqm.app.logic.Metric
import com.aqm.app.logic.Point
import com.aqm.app.logic.Rating
import com.aqm.app.logic.Ratings
import com.aqm.app.logic.Series
import com.aqm.app.logic.Span
import com.aqm.app.logic.TempUnit
import com.aqm.app.logic.Verdicts
import java.util.Locale

private data class Explainer(val title: String, val body: String)

private fun explainer(m: Metric) = when (m) {
    Metric.CO2 -> Explainer(
        "What CO₂ tells you",
        "CO₂ builds up as people breathe in a closed room, so it shows how stale the air is. Under 800 ppm is fresh; above 1,200 ppm, let some air in.",
    )
    Metric.PM25 -> Explainer(
        "What particles tell you",
        "PM2.5 are particles small enough to reach deep into the lungs: smoke, cooking fumes, traffic and dust. Up to 9 µg/m³ is clean; above 35 µg/m³ is high.",
    )
    Metric.VOC -> Explainer(
        "What the VOC index tells you",
        "The AQM learns this room's usual mix of gases from cooking, cleaning products, paint and people. 100 is normal for this room; higher means more than usual, lower means fresher.",
    )
    Metric.TEMP -> Explainer(
        "About temperature",
        "Measured on the AQM itself, so in a pocket or in the sun it reads warmer than the room. It can also read a few degrees high for a while after it's turned on.",
    )
    Metric.HUMIDITY -> Explainer(
        "About humidity",
        "30–60 % is comfortable. Drier air can irritate eyes and skin; damper air helps mould and dust mites.",
    )
}

private fun currentValue(live: LiveState, metric: Metric, temp: TempUnit): Pair<String, Rating?> {
    val m = live.measurement
    return when (metric) {
        Metric.CO2 -> m?.co2Ppm?.let { Format.int(it) to Ratings.co2(it) } ?: ("—" to null)
        Metric.PM25 -> live.particles?.takeIf { it.usable }?.pm25?.let { Verdicts.formatPm(it) to Ratings.pm25(it) } ?: ("—" to null)
        Metric.VOC -> m?.vocIndex?.let { it.toString() to Ratings.voc(it) } ?: ("—" to null)
        Metric.TEMP -> m?.tempC?.let { Format.oneDecimal(temp.fromC(it)) to null } ?: ("—" to null)
        Metric.HUMIDITY -> m?.humidity?.let { Math.round(it).toString() to Ratings.humidity(it) } ?: ("—" to null)
    }
}

@Composable
fun HistoryScreen(
    metric: Metric,
    onMetric: (Metric) -> Unit,
    span: Span,
    onSpan: (Span) -> Unit,
    live: LiveState,
    history: List<HistoryRow>,
    now: Long,
    wallNow: Long,
    message: String?,
    onBack: () -> Unit,
    onMeasureCo2: () -> Unit,
    onMeasurePm: () -> Unit,
    tempUnit: TempUnit = TempUnit.CELSIUS,
) {
    val minute = wallNow / 60_000L
    val interval = when (metric) {
        Metric.CO2 -> live.config?.co2IntervalS
        Metric.PM25 -> live.config?.pmIntervalS ?: live.particles?.periodS
        else -> null
    }
    val data = remember(history, metric, span, minute, interval, tempUnit) {
        val all = Series.of(history, metric, tempUnit)
        val raw = Series.window(all, wallNow - span.ms, wallNow)
        val rawGap = Series.maxGapMs(Span.DAY, interval)
        val chart = Series.forChart(all, metric, span, wallNow)
        HistoryData(
            chart = chart,
            spec = Charts.spec(metric, chart, tempUnit),
            chartGap = if (span == Span.DAY) rawGap else Series.maxGapMs(span, interval),
            insight = Insights.of(metric, raw, span, wallNow, rawGap, temp = tempUnit),
            coverageMs = Series.coverage(raw, rawGap),
        )
    }
    val (value, rating) = currentValue(live, metric, tempUnit)
    val showPm = live.showParticles(now)
    val metrics = buildList {
        add(Metric.CO2)
        if (showPm || history.any { it.pm25 != null }) add(Metric.PM25)
        add(Metric.VOC)
        add(Metric.TEMP)
        add(Metric.HUMIDITY)
    }

    Column(Modifier.fillMaxSize().background(AqmColors.Ground).statusBarsPadding()) {
        BackHeader(metric.title, onBack) {
            Segmented(
                options = listOf(Span.DAY to "Day", Span.WEEK to "Week"),
                selected = span,
                onSelect = onSpan,
                modifier = Modifier.width(140.dp),
            )
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                metrics.forEach { m -> MetricChip(m, m == metric) { onMetric(m) } }
            }

            Row(
                Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(value, style = ts(48, FontWeight.ExtraBold, letterSpacing = -1.2, lineHeight = 52.sp), modifier = Modifier.alignByBaseline())
                Text(metric.unitIn(tempUnit), style = ts(16, FontWeight.SemiBold, AqmColors.Muted), modifier = Modifier.alignByBaseline())
                if (rating != null) Pill(rating.word, rating.level, Modifier.alignByBaseline())
            }
            Text(
                subline(live, metric, now),
                style = ts(13, color = AqmColors.Muted),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
            )

            Column(
                Modifier
                    .padding(horizontal = 12.dp)
                    .fillMaxWidth()
                    .background(AqmColors.Card, RoundedCornerShape(20.dp))
                    .border(1.dp, AqmColors.Line, RoundedCornerShape(20.dp))
                    .padding(start = 8.dp, end = 8.dp, top = 14.dp, bottom = 8.dp),
            ) {
                val labels = if (span == Span.DAY) Triple("24 h ago", "12 h", "Now") else Triple("7 days ago", "3½ days", "Now")
                Chart(data.chart, data.spec, wallNow - span.ms, wallNow, data.chartGap, labels, metric)
            }
            if (data.chart.isNotEmpty() && data.coverageMs < span.ms * 0.9) {
                Text(
                    "Recorded while connected: ${Format.duration(data.coverageMs).removePrefix("about ")} of the last ${if (span == Span.DAY) "24 hours" else "7 days"}.",
                    style = ts(12, color = AqmColors.Muted, lineHeight = 17.sp),
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
                )
            }

            val insight = data.insight
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
                AqmCard(padding = 18.dp) {
                    if (insight != null) {
                        Text(insight.title, style = ts(15, FontWeight.Bold))
                        Text(insight.body, style = ts(14, color = AqmColors.Body2, lineHeight = 21.sp))
                    } else {
                        Text("No history yet", style = ts(15, FontWeight.Bold))
                        Text(
                            "The app saves a point every minute while it's connected to your AQM, so the chart fills in as you use it.",
                            style = ts(14, color = AqmColors.Body2, lineHeight = 21.sp),
                        )
                    }
                }
            }

            val e = explainer(metric)
            Column(
                Modifier
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp)
                    .fillMaxWidth()
                    .background(AqmColors.Track, RoundedCornerShape(20.dp))
                    .padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(e.title, style = ts(14, FontWeight.Bold))
                Text(e.body, style = ts(13, color = AqmColors.Body2, lineHeight = 19.sp))
            }
        }

        val action: Pair<String, () -> Unit>? = when {
            metric == Metric.CO2 -> (if (live.co2Pending(now)) "Measuring CO₂…" else "Measure CO₂ now") to onMeasureCo2
            metric == Metric.PM25 && showPm ->
                (if (live.pmPending(now)) "Measuring particles…" else "Measure particles now") to onMeasurePm
            else -> null
        }
        Column(Modifier.navigationBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)) {
            if (message != null) {
                Text(message, style = ts(13, color = AqmColors.PoorFg, lineHeight = 19.sp), modifier = Modifier.padding(bottom = 8.dp))
            }
            if (action != null) {
                val busy = (metric == Metric.CO2 && live.co2Pending(now)) || (metric == Metric.PM25 && live.pmPending(now))
                PrimaryButton(action.first, action.second, enabled = live.connected && !busy)
            }
        }
    }
}

private data class HistoryData(
    val chart: List<Point>,
    val spec: ChartSpec,
    val chartGap: Long,
    val insight: com.aqm.app.logic.Insight?,
    val coverageMs: Long,
)

private fun subline(live: LiveState, metric: Metric, now: Long): String {
    if (live.measurement == null) return if (live.connected) "Waiting for the first reading" else "Not connected"
    val prefix = if (live.connected) "Updated" else "Last reading"
    return when (metric) {
        Metric.CO2 -> {
            val interval = live.config?.co2IntervalS
            val at = live.co2At
            when {
                live.co2Pending(now) -> "Measuring now…"
                at == null -> if (interval == 0) "CO₂ measurement is off" else "No reading yet"
                interval == null || interval == 0 -> "Measured ${Format.ago((now - at) / 1000)}"
                else -> "Measured ${Format.ago((now - at) / 1000)} · ${Format.every(interval)}"
            }
        }
        Metric.PM25 -> {
            val p = live.particles
            when {
                live.particlesFitted != true -> "Particle sensor not fitted"
                live.pmPending(now) -> "Measuring now…"
                live.particlesNotDetected(now) -> "Particle sensor not detected"
                p?.obstructed == true -> "Sensor opening blocked?"
                p == null || !p.usable -> if (live.config?.pmIntervalS == 0) "Particle measurement is off" else "No reading yet"
                else -> {
                    val every = live.config?.pmIntervalS ?: p.periodS
                    "Measured ${Format.ago(live.particlesAgeS(now) ?: 0)}" + if (every > 0) " · ${Format.every(every)}" else ""
                }
            }
        }
        else -> "$prefix ${Format.ago((now - live.measurementAt) / 1000)}"
    }
}

@Composable
private fun MetricChip(m: Metric, selected: Boolean, onClick: () -> Unit) {
    val label = when (m) {
        Metric.TEMP -> "Temperature"
        else -> m.title
    }
    val shape = RoundedCornerShape(18.dp)
    Text(
        label,
        style = ts(13, if (selected) FontWeight.Bold else FontWeight.SemiBold, if (selected) androidx.compose.ui.graphics.Color.White else AqmColors.Body2),
        modifier = Modifier
            .clip(shape)
            .background(if (selected) AqmColors.Primary else AqmColors.Card, shape)
            .border(1.dp, if (selected) AqmColors.Primary else AqmColors.Line, shape)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** Banded line chart in the mockup's style; text is drawn with the platform canvas. */
@Composable
fun Chart(
    points: List<Point>,
    spec: ChartSpec,
    fromMs: Long,
    toMs: Long,
    maxGapMs: Long,
    xLabels: Triple<String, String, String>,
    metric: Metric,
) {
    val context = LocalContext.current
    val regular = remember { font(context, R.font.manrope_medium, Typeface.DEFAULT) }
    val bold = remember { font(context, R.font.manrope_bold, Typeface.DEFAULT_BOLD) }
    val segments = remember(points, maxGapMs) { Series.segments(points, maxGapMs) }
    val peak = points.maxByOrNull { it.v }
    val description = if (points.isEmpty()) "${metric.title}: no data yet" else
        "${metric.title} chart: highest ${fmt(peak!!.v, spec.decimals)}, latest ${fmt(points.last().v, spec.decimals)}"

    Canvas(Modifier.fillMaxWidth().height(232.dp).semantics { contentDescription = description }) {
        val left = 40.dp.toPx()
        val right = size.width - 12.dp.toPx()
        val top = 20.dp.toPx()
        val bottom = size.height - 32.dp.toPx()
        val range = (spec.yMax - spec.yMin).coerceAtLeast(1e-6)
        fun x(t: Long): Float = left + (right - left) * ((t - fromMs).toFloat() / (toMs - fromMs).toFloat())
        fun y(v: Double): Float = (bottom - (bottom - top) * ((v - spec.yMin) / range).coerceIn(0.0, 1.0)).toFloat()

        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11.sp.toPx()
            typeface = regular
        }
        val canvas = drawContext.canvas.nativeCanvas

        // Bands with their labels at the top right of each band
        spec.bands.forEach { b ->
            val (fg, bg) = levelColors(b.level)
            val yTop = y(b.to)
            val yBot = y(b.from)
            drawRect(bg, topLeft = Offset(left, yTop), size = Size(right - left, yBot - yTop))
            if (yBot - yTop >= 16.dp.toPx()) {
                text.color = fg.toArgb()
                text.typeface = bold
                text.textAlign = Paint.Align.RIGHT
                canvas.drawText(b.label, right - 4.dp.toPx(), yTop + 14.dp.toPx(), text)
            }
        }
        // Y ticks (and light grid lines when there are no bands)
        text.typeface = regular
        text.color = AqmColors.Muted.toArgb()
        text.textAlign = Paint.Align.RIGHT
        spec.yTicks.forEach { t ->
            val yy = y(t)
            if (spec.bands.isEmpty()) drawLine(AqmColors.Track, Offset(left, yy), Offset(right, yy), strokeWidth = 1.dp.toPx())
            canvas.drawText(fmt(t, spec.decimals), left - 6.dp.toPx(), yy + 4.dp.toPx(), text)
        }
        // X labels
        val yLabel = size.height - 10.dp.toPx()
        text.textAlign = Paint.Align.LEFT
        canvas.drawText(xLabels.first, left, yLabel, text)
        text.textAlign = Paint.Align.CENTER
        canvas.drawText(xLabels.second, (left + right) / 2, yLabel, text)
        text.textAlign = Paint.Align.RIGHT
        text.typeface = bold
        text.color = AqmColors.Ink.toArgb()
        canvas.drawText(xLabels.third, right, yLabel, text)

        // The line, broken where the phone wasn't connected
        val stroke = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        segments.forEach { seg ->
            if (seg.size == 1) {
                drawCircle(AqmColors.Ink, radius = 1.6.dp.toPx(), center = Offset(x(seg[0].tMs), y(seg[0].v)))
            } else {
                val path = Path()
                seg.forEachIndexed { i, p -> if (i == 0) path.moveTo(x(p.tMs), y(p.v)) else path.lineTo(x(p.tMs), y(p.v)) }
                drawPath(path, AqmColors.Ink, style = stroke)
            }
        }
        if (peak != null && points.size > 1) {
            val c = Offset(x(peak.tMs), y(peak.v))
            drawCircle(Color.White, radius = 4.dp.toPx(), center = c)
            drawCircle(AqmColors.Ink, radius = 4.dp.toPx(), center = c, style = Stroke(width = 2.dp.toPx()))
        }
        points.lastOrNull()?.let { drawCircle(AqmColors.Ink, radius = 5.dp.toPx(), center = Offset(x(it.tMs), y(it.v))) }
    }
}

private fun fmt(v: Double, decimals: Int): String =
    if (decimals == 0) Format.int(Math.round(v).toInt()) else String.format(Locale.getDefault(), "%.${decimals}f", v)

private fun font(context: android.content.Context, id: Int, fallback: Typeface): Typeface = try {
    context.resources.getFont(id)
} catch (e: Exception) {
    fallback // e.g. in Android Studio's preview
}
