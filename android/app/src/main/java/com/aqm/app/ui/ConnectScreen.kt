package com.aqm.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aqm.app.R
import com.aqm.app.ble.Found
import com.aqm.app.ble.ScanUi

/** What stands between the user and scanning, if anything. */
enum class Blocker { NONE, PERMISSION, PERMISSION_SETTINGS, BLUETOOTH_OFF, LOCATION_OFF }

@Composable
fun ConnectScreen(
    scan: ScanUi,
    blocker: Blocker,
    searchingForS: Int,
    onFix: () -> Unit,
    onConnect: (Found) -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .background(AqmColors.Ground)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 56.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Find your AQM", style = ts(34, FontWeight.ExtraBold, letterSpacing = -0.6, lineHeight = 37.sp))
            Text(
                "Hold the button on your AQM for one second until its light comes on. Keep it within a few metres of this phone.",
                style = ts(16, color = AqmColors.Muted, lineHeight = 24.sp),
            )
        }

        Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(200.dp).background(AqmColors.Track, CircleShape), contentAlignment = Alignment.Center) {
                Box(Modifier.size(136.dp).background(AqmColors.GoodBg, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_bluetooth), contentDescription = null, tint = AqmColors.Primary, modifier = Modifier.size(56.dp))
                }
            }
        }

        when (blocker) {
            Blocker.NONE -> NearbyList(scan, searchingForS, onConnect)
            Blocker.PERMISSION -> FixCard(
                "Allow Bluetooth access",
                "The app needs the Nearby devices permission to find and talk to your AQM. It doesn't use your location.",
                "Allow", onFix,
            )
            Blocker.PERMISSION_SETTINGS -> FixCard(
                "Bluetooth access is off",
                "Turn on Nearby devices (or Location on older Android) for this app in Settings, then come back.",
                "Open Settings", onFix,
            )
            Blocker.BLUETOOTH_OFF -> FixCard("Bluetooth is off", "Turn it on so the app can find your AQM.", "Turn on", onFix)
            Blocker.LOCATION_OFF -> FixCard(
                "Turn on Location",
                "Android 11 and older only find Bluetooth devices while Location is on. The app doesn't read your location.",
                "Open Settings", onFix,
            )
        }

        Text(
            "Not showing up? The AQM only shows up while its light is on, and to one phone at a time.",
            style = ts(13, color = AqmColors.Muted, lineHeight = 19.sp),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun NearbyList(scan: ScanUi, searchingForS: Int, onConnect: (Found) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            Text("Nearby", style = ts(14, FontWeight.Bold, AqmColors.Muted))
            Text(if (scan.scanning) "Searching…" else "", style = ts(13, color = AqmColors.Muted))
        }
        scan.devices.forEach { f -> DeviceRow(f, onConnect) }
        if (scan.devices.isEmpty()) {
            val hint = scan.error ?: if (searchingForS >= 10) {
                "Nothing yet. Is the AQM's light on? If another phone is connected to it, disconnect there first."
            } else {
                "Looking for AQMs…"
            }
            Text(hint, style = ts(14, color = AqmColors.Muted, lineHeight = 20.sp), modifier = Modifier.padding(vertical = 8.dp))
        }
    }
}

private fun signalText(rssi: Int): String = when {
    rssi >= -60 -> "Strong signal · close by"
    rssi >= -75 -> "Good signal"
    else -> "Weak signal · move closer"
}

@Composable
private fun DeviceRow(f: Found, onConnect: (Found) -> Unit) {
    AqmCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.size(44.dp).background(AqmColors.GoodBg, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_now), contentDescription = null, tint = AqmColors.Primary, modifier = Modifier.size(22.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(f.name, style = ts(16, FontWeight.Bold))
                Text(signalText(f.rssi), style = ts(13, color = AqmColors.Muted))
            }
            SmallButton("Connect", onClick = { onConnect(f) })
        }
    }
}

@Composable
private fun FixCard(title: String, body: String, action: String, onClick: () -> Unit) {
    AqmCard(padding = 18.dp) {
        Text(title, style = ts(16, FontWeight.Bold))
        Text(body, style = ts(14, color = AqmColors.Body2, lineHeight = 21.sp))
        Spacer(Modifier.height(6.dp))
        SmallButton(action, onClick)
    }
}
