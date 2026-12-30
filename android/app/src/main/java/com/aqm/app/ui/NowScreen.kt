package com.aqm.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aqm.app.R
import com.aqm.app.logic.Format
import com.aqm.app.logic.HistoryRow
import com.aqm.app.logic.Level
import com.aqm.app.logic.Link
import com.aqm.app.logic.LiveState
import com.aqm.app.logic.Metric
import com.aqm.app.logic.Point
import com.aqm.app.logic.Progress
import com.aqm.app.logic.Ratings
import com.aqm.app.logic.Series
import com.aqm.app.logic.TempUnit
import com.aqm.app.logic.Thresholds
import com.aqm.app.logic.VerdictInput
import com.aqm.app.logic.Verdicts
import com.aqm.app.logic.Warmup
import com.aqm.app.logic.Warmups

enum class Tab { NOW, HISTORY, DEVICE }

/** "Connected · updated 2 s ago" and its dot colour. */
fun linkStatus(live: LiveState, warm: Warmup, now: Long, bluetoothOn: Boolean): Pair<Color, String> {
    if (!bluetoothOn) return AqmColors.Faint to "Bluetooth is off"
    return when (live.link) {
        Link.CONNECTED -> {
            val on = warm.onForS
            val text = if (warm.active && on != null) {
                "Connected · turned on ${Format.ago(on.toLong())}"
            } else if (live.measurement != null) {
                "Connected · updated ${Format.ago((now - live.measurementAt) / 1000)}"
            } else {
                "Connected"
            }
            AqmColors.GoodFg to text
        }
        Link.CONNECTING -> AqmColors.ModerateFg to "Connecting…"
        Link.SEARCHING -> AqmColors.Faint to if (live.measurement != null) {
            "Looking for it · last update ${Format.ago((now - live.measurementAt) / 1000)}"
        } else {
            "Looking for it · keep it nearby and on"
        }
        Link.IDLE -> AqmColors.Faint to "Not connected"
    }
}

@Composable
fun NowScreen(
    live: LiveState,
    history: List<HistoryRow>,
    now: Long,
    wallNow: Long,
    bluetoothOn: Boolean,
    banner: Pair<String, String>?,
    onBanner: () -> Unit,
    onOpen: (Metric) -> Unit,
    onTab: (Tab) -> Unit,
    tempUnit: TempUnit = TempUnit.CELSIUS,
) {
    val warm = Warmups.of(live, now)
    val m = live.measurement
    val co2Points = remember(history) { Series.of(history, Metric.CO2) }
    val tempPoints = remember(history, tempUnit) { Series.of(history, Metric.TEMP, tempUnit) }
    val gap = Series.maxGapMs(com.aqm.app.logic.Span.DAY, live.config?.co2IntervalS)
    val showPm = live.showParticles(now)
    // While reconnecting, the verdict is labelled "Last reading", so age doesn't matter.
    val pm25 = if (live.connected) live.currentPm25(now) else live.particles?.takeIf { it.usable }?.pm25

    val verdict = Verdicts.of(
        VerdictInput(
            co2 = if (warm.co2 == null) m?.co2Ppm else null,
            pm25 = if (warm.pm == null && showPm) pm25 else null,
            voc = if (warm.voc == null) m?.vocIndex else null,
            warmingUp = warm.active && (warm.co2 != null || warm.voc != null),
            particlesFitted = showPm,
            co2MinutesAboveStuffy = Series.minutesAtOrAbove(co2Points, Thresholds.CO2_FRESH_BELOW.toDouble(), wallNow, gap),
            co2MinutesAboveHigh = Series.minutesAtOrAbove(co2Points, Thresholds.CO2_HIGH_FROM.toDouble(), wallNow, gap),
            live = live.connected,
        ),
    )

    Column(Modifier.fillMaxSize().background(AqmColors.Ground)) {
        Column(
            Modifier
                .weight(1f)
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
        ) {
            // Header
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(live.name ?: "AQM", style = ts(20, FontWeight.ExtraBold, letterSpacing = -0.2))
                    val (dot, status) = linkStatus(live, warm, now, bluetoothOn)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusDot(dot)
                        Text(status, style = ts(13, color = AqmColors.Muted), maxLines = 1)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (m != null && (live.batteryPercent != null || live.usbPower)) BatteryChip(live.batteryPercent, live.usbPower)
                    CircleIconButton(R.drawable.ic_settings, "Device settings", { onTab(Tab.DEVICE) })
                }
            }

            if (banner != null) {
                Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
                    AqmCard(padding = 16.dp) {
                        Text(banner.first, style = ts(15, FontWeight.Bold))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(banner.second, style = ts(13, color = AqmColors.Body2, lineHeight = 19.sp), modifier = Modifier.weight(1f).padding(end = 12.dp))
                            SmallButton("Fix", onBanner)
                        }
                    }
                }
            }
            if (live.firmwareNewerThanApp) {
                Text(
                    "This AQM has newer firmware than the app knows. Readings still work; update the app for new features.",
                    style = ts(13, color = AqmColors.ModerateFg, lineHeight = 19.sp),
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }

            VerdictCard(verdict.level, verdict.eyebrow, verdict.title, verdict.body)

            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Text("Readings", style = ts(16, FontWeight.Bold))
                if (!warm.active) Text("Tap one for its history", style = ts(13, color = AqmColors.Muted))
            }

            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Co2Tile(live, warm, now, wallNow, co2Points) { onOpen(Metric.CO2) }
                if (showPm) {
                    TwoTiles(
                        { mod -> ParticlesTile(live, warm, now, mod) { onOpen(Metric.PM25) } },
                        { mod -> VocTile(live, warm, mod) { onOpen(Metric.VOC) } },
                    )
                } else {
                    VocTile(live, warm, Modifier.fillMaxWidth()) { onOpen(Metric.VOC) }
                }
                TwoTiles(
                    { mod -> TempTile(live, warm, tempPoints, wallNow, tempUnit, mod) { onOpen(Metric.TEMP) } },
                    { mod -> HumidityTile(live, warm, mod) { onOpen(Metric.HUMIDITY) } },
                )
            }
        }
        BottomNav(Tab.NOW, onTab)
    }
}

@Composable
private fun TwoTiles(left: @Composable (Modifier) -> Unit, right: @Composable (Modifier) -> Unit) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        left(Modifier.weight(1f).fillMaxHeight())
        right(Modifier.weight(1f).fillMaxHeight())
    }
}

@Composable
fun VerdictCard(level: Level, eyebrow: String, title: String, body: String) {
    val (fg, bg) = levelColors(level)
    val titleColor = if (level == Level.NEUTRAL) AqmColors.Ink else fg
    Column(
        Modifier
            .padding(start = 16.dp, end = 16.dp, top = 4.dp)
            .fillMaxWidth()
            .background(bg, RoundedCornerShape(24.dp))
            .padding(start = 22.dp, end = 22.dp, top = 22.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(eyebrow.uppercase(), style = ts(13, FontWeight.Bold, fg, letterSpacing = 0.6))
        Text(title, style = ts(34, FontWeight.ExtraBold, titleColor, letterSpacing = -0.6, lineHeight = 37.sp))
        Text(body, style = ts(15, color = AqmColors.Body, lineHeight = 22.sp))
    }
}

@Composable
private fun TileHeader(label: String, pill: Pair<String, Level>?, right: String? = null) {
    // Same height with or without a pill, so values line up across a row of tiles.
    Row(
        Modifier.fillMaxWidth().heightIn(min = 24.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = ts(14, FontWeight.Bold, AqmColors.Muted))
        if (pill != null) Pill(pill.first, pill.second)
        if (right != null) Text(right, style = ts(13, color = AqmColors.Muted))
    }
}

@Composable
private fun BigValue(value: String, unit: String, size: Int = 32) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(value, style = ts(size, FontWeight.ExtraBold, letterSpacing = -0.8, lineHeight = (size * 1.1).sp), modifier = Modifier.alignByBaseline())
        Text(unit, style = ts(if (size >= 40) 15 else 13, FontWeight.SemiBold, AqmColors.Muted), modifier = Modifier.alignByBaseline())
    }
}

@Composable
private fun Sub(text: String) {
    Text(text, style = ts(12, color = AqmColors.Muted, lineHeight = 17.sp))
}

private fun leftText(p: Progress, unknown: String): String =
    p.secondsLeft?.let { if (it <= 0) "Any moment now" else "About ${Format.left(it)} left" } ?: unknown

@Composable
private fun Co2Tile(live: LiveState, warm: Warmup, now: Long, wallNow: Long, points: List<Point>, onClick: () -> Unit) {
    val m = live.measurement
    val co2 = m?.co2Ppm
    val interval = live.config?.co2IntervalS
    val w = warm.co2
    AqmCard(Modifier.fillMaxWidth(), onClick = onClick, padding = 18.dp) {
        when {
            w != null -> {
                val right = w.secondsLeft?.let { if (it <= 0) "First reading any moment" else "First reading in ${it} s" } ?: "First reading soon"
                TileHeader("CO₂", null, right)
                WarmBar(w.fraction, Modifier.padding(vertical = 4.dp))
                Text("The first CO₂ measurement after power-on is a warm-up and is thrown away.", style = ts(13, color = AqmColors.Muted, lineHeight = 19.sp))
            }
            co2 == null -> {
                TileHeader("CO₂", null)
                BigValue("—", "ppm", 40)
                Text(
                    if (interval == 0) "CO₂ measurement is off. Turn it on in Device." else "No reading yet",
                    style = ts(13, color = AqmColors.Muted),
                )
            }
            else -> {
                val r = Ratings.co2(co2)
                val (fg, _) = levelColors(r.level)
                TileHeader("CO₂", r.word to r.level)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween) {
                    BigValue(Format.int(co2), "ppm", 40)
                    Sparkline(points, wallNow, fg)
                }
                val at = live.co2At
                val text = when {
                    live.co2Pending(now) -> "Measuring now…"
                    at == null -> "Last reading"
                    interval == null || interval == 0 -> "Measured ${Format.ago((now - at) / 1000)}"
                    else -> "Measured ${Format.ago((now - at) / 1000)} · next ${Format.inTime(interval - (now - at) / 1000)}"
                }
                Text(text, style = ts(13, color = AqmColors.Muted))
            }
        }
    }
}

/** Last 3 hours of CO2 as a small line, like the mockup's tile. */
@Composable
private fun Sparkline(points: List<Point>, wallNow: Long, color: Color) {
    val recent = points.filter { it.tMs >= wallNow - 3 * 3_600_000L }
    if (recent.size < 2) return
    Canvas(Modifier.size(width = 150.dp, height = 44.dp)) {
        val lo = recent.minOf { it.v }
        val hi = recent.maxOf { it.v }
        val span = (hi - lo).coerceAtLeast(100.0)
        val mid = (hi + lo) / 2
        val t0 = wallNow - 3 * 3_600_000L
        val pad = 3.dp.toPx()
        fun x(t: Long) = pad + (size.width - 2 * pad) * ((t - t0).toFloat() / (3 * 3_600_000f))
        fun y(v: Double) = (size.height / 2 - (v - mid) / span * (size.height - 2 * pad)).toFloat()
        val path = Path()
        recent.forEachIndexed { i, p -> if (i == 0) path.moveTo(x(p.tMs), y(p.v)) else path.lineTo(x(p.tMs), y(p.v)) }
        drawPath(path, color, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        val last = recent.last()
        drawCircle(color, radius = 3.dp.toPx(), center = Offset(x(last.tMs), y(last.v)))
    }
}

@Composable
private fun ParticlesTile(live: LiveState, warm: Warmup, now: Long, modifier: Modifier, onClick: () -> Unit) {
    val p = live.particles
    val pm25 = p?.pm25
    val w = warm.pm
    AqmCard(modifier, onClick = onClick) {
        if (w != null) {
            TileHeader("Particles", null)
            Text("Settling", style = ts(15, FontWeight.Bold))
            WarmBar(w.fraction, Modifier.padding(vertical = 4.dp))
            Sub(leftText(w, "About 30 s"))
        } else if (p == null || pm25 == null || p.obstructed) {
            // A blocked opening makes the number meaningless, so don't show or rate it.
            TileHeader("Particles", null)
            BigValue("—", "µg/m³")
            Sub(
                when {
                    live.pmPending(now) -> "Measuring now…"
                    p?.obstructed == true -> "Sensor opening blocked?"
                    live.config?.pmIntervalS == 0 -> "Particle measurement is off"
                    else -> "No reading yet"
                },
            )
        } else {
            val r = Ratings.pm25(pm25)
            val current = !live.connected || live.currentPm25(now) != null
            TileHeader("Particles", if (current) r.word to r.level else null)
            BigValue(Verdicts.formatPm(pm25), "µg/m³ PM2.5")
            Sub(
                when {
                    live.pmPending(now) -> "Measuring now…"
                    !current -> "Measured ${Format.ago(live.particlesAgeS(now) ?: 0)}"
                    p.outOfRange -> "Out of the sensor's range"
                    else -> "PM1 ${Verdicts.formatPm(p.pm1 ?: 0.0)} · PM10 ${Verdicts.formatPm(p.pm10 ?: 0.0)}"
                },
            )
        }
    }
}

@Composable
private fun VocTile(live: LiveState, warm: Warmup, modifier: Modifier, onClick: () -> Unit) {
    val v = live.measurement?.vocIndex
    val w = warm.voc
    AqmCard(modifier, onClick = onClick) {
        if (w != null) {
            TileHeader("VOCs", null)
            Text("Learning this room", style = ts(15, FontWeight.Bold))
            WarmBar(w.fraction, Modifier.padding(vertical = 4.dp))
            Sub(leftText(w, "Takes about 2 min"))
        } else if (v == null) {
            TileHeader("VOCs", null)
            BigValue("—", "index")
            Sub("No reading yet")
        } else {
            val r = Ratings.voc(v)
            TileHeader("VOCs", r.word to r.level)
            BigValue(v.toString(), "index")
            Sub("100 = this room's normal")
        }
    }
}

@Composable
private fun TempTile(live: LiveState, warm: Warmup, points: List<Point>, wallNow: Long, unit: TempUnit, modifier: Modifier, onClick: () -> Unit) {
    val t = live.measurement?.tempC?.let { unit.fromC(it) }
    AqmCard(modifier, onClick = onClick) {
        TileHeader("Temperature", null)
        BigValue(t?.let { Format.oneDecimal(it) } ?: "—", unit.symbol)
        val change = Series.changeOverLastHour(points, wallNow)
        Sub(
            when {
                t == null -> "No reading yet"
                warm.tempSettling -> "Settling, may read high"
                change != null -> "${Format.signed(change)} in the last hour"
                else -> "Right now"
            },
        )
    }
}

@Composable
private fun HumidityTile(live: LiveState, warm: Warmup, modifier: Modifier, onClick: () -> Unit) {
    val rh = live.measurement?.humidity
    AqmCard(modifier, onClick = onClick) {
        if (rh == null) {
            TileHeader("Humidity", null)
            BigValue("—", "%")
            Sub("No reading yet")
        } else {
            val r = Ratings.humidity(rh)
            TileHeader("Humidity", if (warm.active || warm.tempSettling) null else r.word to r.level)
            BigValue(Math.round(rh).toString(), "%")
            Sub(if (warm.tempSettling) "Settling, may read low" else "Relative humidity")
        }
    }
}

@Composable
fun BottomNav(selected: Tab, onTab: (Tab) -> Unit) {
    Column(Modifier.fillMaxWidth().background(AqmColors.Card)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(AqmColors.Line))
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 14.dp)) {
            NavItem(Tab.NOW, "Now", R.drawable.ic_now, selected, onTab, Modifier.weight(1f))
            NavItem(Tab.HISTORY, "History", R.drawable.ic_history, selected, onTab, Modifier.weight(1f))
            NavItem(Tab.DEVICE, "Device", R.drawable.ic_device, selected, onTab, Modifier.weight(1f))
        }
    }
}

@Composable
private fun NavItem(tab: Tab, label: String, icon: Int, selected: Tab, onTab: (Tab) -> Unit, modifier: Modifier) {
    val sel = tab == selected
    val color = if (sel) AqmColors.Primary else AqmColors.Muted
    Column(
        modifier.clickable(role = Role.Tab, onClick = { onTab(tab) }).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier
                .background(if (sel) AqmColors.GoodBg else Color.Transparent, RoundedCornerShape(16.dp))
                .padding(horizontal = 18.dp, vertical = 4.dp),
        ) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(icon),
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(22.dp),
            )
        }
        Text(label, style = ts(12, if (sel) FontWeight.ExtraBold else FontWeight.SemiBold, color))
    }
}
