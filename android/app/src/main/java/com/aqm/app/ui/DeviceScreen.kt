package com.aqm.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aqm.app.logic.AlertSettings
import com.aqm.app.logic.Format
import com.aqm.app.logic.LiveState
import com.aqm.app.logic.TempUnit
import com.aqm.app.logic.Warmups
import com.aqm.app.protocol.Config
import com.aqm.app.protocol.Status
import java.util.Locale

@Composable
fun DeviceScreen(
    live: LiveState,
    now: Long,
    alerts: AlertSettings,
    appVersion: String,
    onBack: () -> Unit,
    onConfig: (Config, (String?) -> Unit) -> Unit,
    onAlerts: (AlertSettings) -> Unit,
    onDisconnect: () -> Unit,
    onClearHistory: () -> Unit,
    tempUnit: TempUnit = TempUnit.CELSIUS,
    onTempUnit: (TempUnit) -> Unit = {},
) {
    var pending by remember { mutableStateOf<Config?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val config = pending ?: live.config
    val canEdit = live.connected && live.config != null

    fun change(c: Config) {
        pending = c
        message = null
        onConfig(c) { err ->
            pending = null
            message = err
        }
    }

    Column(Modifier.fillMaxSize().background(AqmColors.Ground).statusBarsPadding()) {
        BackHeader("Device", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            InfoCard(live, now)

            SectionLabel("How often")
            Column(
                Modifier
                    .padding(horizontal = 16.dp)
                    .fillMaxWidth()
                    .background(AqmColors.Card, RoundedCornerShape(20.dp))
                    .border(1.dp, AqmColors.Line, RoundedCornerShape(20.dp))
                    .padding(horizontal = 18.dp, vertical = 6.dp),
            ) {
                SettingRow("Live updates", divider = true) {
                    Segmented(
                        listOf(1 to "Every second", 5 to "5 s", 60 to "1 min"),
                        config?.measIntervalS,
                        { v -> config?.let { change(it.copy(measIntervalS = v)) } },
                        enabled = canEdit,
                    )
                }
                val co2 = config?.co2IntervalS
                SettingRow("CO₂ measurement", divider = (config?.version ?: 1) >= 2) {
                    Segmented(
                        listOf(60 to "1 min", 300 to "5 min", 0 to "Off"),
                        co2,
                        { v -> config?.let { change(it.copy(co2IntervalS = v)) } },
                        enabled = canEdit,
                    )
                    Text(
                        when (co2) {
                            null -> "Connect to change settings."
                            0 -> "No CO₂ readings until you turn it back on (or press Measure CO₂ now)."
                            60 -> "Tracks changes faster, but uses more battery than every 5 min."
                            300 -> "Every 5 min uses the least battery."
                            else -> "Currently ${Format.every(co2)}."
                        },
                        style = ts(12, color = AqmColors.Muted, lineHeight = 17.sp),
                    )
                }
                if (config != null && config.version >= 2) {
                    SettingRow("Particle measurement", divider = false) {
                        Segmented(
                            listOf(60 to "1 min", 300 to "5 min", 900 to "15 min", 0 to "Off"),
                            config.pmIntervalS,
                            { v -> change(config.copy(pmIntervalS = v)) },
                            enabled = canEdit,
                        )
                        Text(
                            when (val pm = config.pmIntervalS) {
                                null -> "Connect to change settings."
                                0 -> "No particle readings until you turn it back on (or press Measure particles now)."
                                60, 300, 900 -> "The particle sensor uses the most power, so a longer interval saves the most battery."
                                else -> "Currently ${Format.every(pm)}."
                            },
                            style = ts(12, color = AqmColors.Muted, lineHeight = 17.sp),
                        )
                    }
                }
            }
            Text(
                message ?: "The AQM goes back to its defaults (every second, CO₂ every 5 min) each time it's turned on.",
                style = ts(12, color = if (message != null) AqmColors.PoorFg else AqmColors.Muted, lineHeight = 17.sp),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
            )

            SectionLabel("Temperature")
            Column(
                Modifier
                    .padding(horizontal = 16.dp)
                    .fillMaxWidth()
                    .background(AqmColors.Card, RoundedCornerShape(20.dp))
                    .border(1.dp, AqmColors.Line, RoundedCornerShape(20.dp))
                    .padding(horizontal = 18.dp, vertical = 12.dp),
            ) {
                Segmented(
                    listOf(TempUnit.CELSIUS to "Celsius (°C)", TempUnit.FAHRENHEIT to "Fahrenheit (°F)"),
                    tempUnit,
                    onTempUnit,
                )
            }

            SectionLabel("Tell me when")
            Column(
                Modifier
                    .padding(horizontal = 16.dp)
                    .fillMaxWidth()
                    .background(AqmColors.Card, RoundedCornerShape(20.dp))
                    .border(1.dp, AqmColors.Line, RoundedCornerShape(20.dp))
                    .padding(horizontal = 18.dp, vertical = 4.dp),
            ) {
                val pm = live.showParticles(now)
                SwitchRow("CO₂ goes above 1,200 ppm", alerts.co2, { onAlerts(alerts.copy(co2 = it)) }, showDivider = true)
                if (pm) SwitchRow("Particles go above 35 µg/m³", alerts.pm, { onAlerts(alerts.copy(pm = it)) }, showDivider = true)
                SwitchRow("Battery is low", alerts.battery, { onAlerts(alerts.copy(battery = it)) }, showDivider = false)
            }
            Text(
                "Alerts come from this phone. While one is on, the app stays connected in the background and shows a quiet \"connected\" notification with the latest readings.",
                style = ts(12, color = AqmColors.Muted, lineHeight = 17.sp),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
            )

            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlineButton("Disconnect", onDisconnect)
                Text(
                    "Disconnecting also forgets this AQM, so the app stops looking for it.",
                    style = ts(12, color = AqmColors.Muted, lineHeight = 17.sp),
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("App $appVersion · protocol v${live.config?.version ?: 1}", style = ts(12, color = AqmColors.Faint))
                Text(
                    if (confirmClear) "Tap again to clear history" else "Clear history",
                    style = ts(12, FontWeight.Bold, if (confirmClear) AqmColors.PoorFg else AqmColors.Primary),
                    modifier = Modifier.clickable(role = Role.Button) {
                        if (confirmClear) {
                            confirmClear = false
                            onClearHistory()
                        } else {
                            confirmClear = true
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingRow(title: String, divider: Boolean, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = ts(15, FontWeight.Bold))
        content()
    }
    if (divider) Box(Modifier.fillMaxWidth().height(1.dp).background(AqmColors.Track))
}

private fun sensorText(st: Status?, bit: Int): Pair<String, Color> = when {
    st == null -> "—" to AqmColors.Muted
    st.sensorOk(bit) -> "OK" to AqmColors.GoodFg
    else -> "Not responding" to AqmColors.PoorFg
}

private fun uptime(s: Long): String = when {
    s < 60 -> "$s s"
    s < 3600 -> "${s / 60} min"
    s < 86_400 -> "${s / 3600} h ${(s % 3600) / 60} min"
    else -> "${s / 86_400} d ${(s % 86_400) / 3600} h"
}

@Composable
private fun InfoCard(live: LiveState, now: Long) {
    val st = live.status
    val warm = Warmups.of(live, now)
    AqmCard(Modifier.padding(horizontal = 16.dp).fillMaxWidth(), padding = 18.dp) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(live.name ?: "AQM", style = ts(18, FontWeight.ExtraBold))
            Text(
                when {
                    !live.connected -> "Not connected"
                    live.firmware != null -> "Firmware ${live.firmware.substringBefore('+')}"
                    else -> ""
                },
                style = ts(13, color = AqmColors.Muted),
            )
        }
        val batt = live.batteryPercent
        val battText = when {
            batt != null -> "$batt %"
            live.measurement != null && live.measurement.batteryMv == null && live.usbPower -> "None"
            else -> "—"
        }
        val particles = when {
            live.particlesFitted != true -> "Not fitted" to AqmColors.Muted
            live.particlesNotDetected(now) -> "Not detected" to AqmColors.Muted
            live.particles?.obstructed == true -> "Blocked?" to AqmColors.ModerateFg
            warm.pm != null -> "Warming up" to AqmColors.Muted
            live.config?.pmIntervalS == 0 -> "Off" to AqmColors.Muted
            else -> sensorText(st, Status.SENSOR_BMV080)
        }
        val cells = listOf(
            Triple("Battery", battText, AqmColors.Ink),
            Triple("USB power", if (live.measurement == null && st == null) "—" else if (live.usbPower) "Yes" else "No", AqmColors.Ink),
            sensorText(st, Status.SENSOR_SHT4X).let { Triple("Temp & humidity", it.first, it.second) },
            sensorText(st, Status.SENSOR_SGP40).let { Triple("VOCs", it.first, it.second) },
            (if (warm.co2 != null) "Warming up" to AqmColors.Muted else sensorText(st, Status.SENSOR_SCD41))
                .let { Triple("CO₂", it.first, it.second) },
            Triple("Particles", particles.first, particles.second),
        )
        Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            cells.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { (k, v, c) -> KeyValue(k, v, c, Modifier.weight(1f)) }
                }
            }
        }
        if (st != null && live.connected) {
            Text(
                "On for ${uptime(st.uptimeS)} · ${st.i2cErrors} I²C errors · reset reason 0x${java.lang.Long.toHexString(st.resetReason).uppercase(Locale.ROOT)}",
                style = ts(12, color = AqmColors.Faint),
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}
