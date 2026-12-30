# AQM Android app (v0.2.0)

Kotlin + Jetpack Compose app for the AQM keychain, built from the approved
design mockup. Talks to firmware 0.5.1 over BLE
protocol v1, so **no reflash is needed**.

## Screens

| Screen | What it does |
| --- | --- |
| Find your AQM | Scans for AQMs (by service UUID), shows signal strength, connects. Handles the Bluetooth permission, Bluetooth off and (Android 11 and older) Location off. |
| Now | Big verdict card ("Air is fresh" / "Getting stuffy" / "Open a window"), tiles for CO₂ (with a 3-hour sparkline), particles, VOCs, temperature and humidity, battery/USB chip. Shows the warm-up state after power-on (CO₂ first reading, "Learning this room" for VOCs). |
| History | Day / Week chart per metric with the coloured bands, a plain-language summary ("Overnight it reached 1,310 ppm…"), and "Measure CO₂ now". |
| Device | Firmware, battery, sensor health, how often (live updates, CO₂ and particle intervals), °C or °F, alerts, Disconnect. |

The app remembers the AQM it last connected to and reconnects by itself.
Disconnect (on the Device screen) forgets it.

## Install the ready-made APK

`apk/AQM-0.2.0.apk` is a release build (not debuggable, so it runs smoothly). Copy it to the phone and open it
(allow "install unknown apps" for your file manager or browser when Android asks). Android 8.0 or newer.

It's signed with a throwaway debug key from the machine that built it, a different one from 0.1.0: uninstall 0.1.0
first, which also deletes the history it saved on the phone. In the same way, if you later install a build from your own
Android Studio, uninstall this one first (Android refuses an update signed with a different key).

## Build and run yourself

1. Install Android Studio (any 2025 or 2026 release) and open this `android` folder.
2. Let it sync. The first sync downloads Gradle 8.11.1 and the Android libraries.
3. On the phone, turn on Developer options → USB debugging and plug it in.
4. Press **Run**. To sideload instead: `gradlew assembleRelease`, then copy `app/build/outputs/apk/release/app-release.apk`
   to the phone (release builds are signed with your local debug key, for personal use; see `app/build.gradle.kts`).
5. Tests: `gradlew test` (or right-click `app/src/test` → Run tests). The first run downloads Robolectric's Android images (~100 MB).
   The screenshot test writes every screen to `app/build/screenshots/`.

If Studio offers to upgrade the Android Gradle plugin, it's safe to accept or ignore.
If sync complains about the JDK, set Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK to the bundled one (JetBrains Runtime 21).

Toolchain: AGP 8.7.3, Gradle 8.11.1, Kotlin 2.1.0, Compose BOM 2024.12.01 (Material 3), compileSdk/targetSdk 35, minSdk 26 (Android 8.0+).

## How it uses the AQM

- On connect: sets the AQM's clock (control point 0x01), reads firmware version, Config and Status, subscribes to Measurement, Battery level and (if present) Particles.
- Polls Status every 10 s (sensor health, battery %, CO₂ age).
- Settings write the Config characteristic and read it back. The AQM forgets them when it's turned off (by design in 0.5.x).
- History: one row per minute while connected, kept 8 days in the app's private storage (`history.csv`). The AQM itself stores nothing, so gaps mean the phone wasn't connected.
- Alerts (optional, off by default): CO₂ ≥ 1,200 ppm, PM2.5 > 35 µg/m³, battery ≤ 15 %. Each fires once and re-arms after the value drops back (1,100 ppm / 30 µg/m³ / 20 %). While any alert is on, a foreground service keeps the app connected in the background with a quiet ongoing notification.

## Ready for the BMV080

Everything particle-related appears only when the AQM has the Particles characteristic (`2df60006-…`):
the Particles tile and history, the "particles high" alert, "Measure particles now", and the particle interval (when Config v2 is present).
With firmware 0.5.1 none of it shows.

- A reading taken with the opening blocked (or while the sensor settles) isn't shown, rated, saved or alerted on; the tile asks "Sensor opening blocked?".
- If the firmware has the characteristic but no BMV080 answers within two minutes, the tile hides and Device says "Not detected".
- A reading much older than its interval no longer counts towards the verdict or alerts.
 The layouts follow the reserved protocol in [docs/ble-protocol.md](../docs/ble-protocol.md); they become final once the BMV080 firmware exists.

## What was verified (and what wasn't)

- `gradlew clean assembleDebug assembleRelease test lintDebug` passes: no compiler warnings in the app code, lint 0 errors.
- 73 tests pass:
  - 48 unit tests: protocol (including the protocol doc's worked example), ratings, verdicts, warm-up estimation, history, insights, alerts, storage, °F conversion.
  - End-to-end (Robolectric): the real app against `FakeAqm`, a pretend AQM following firmware 0.5.1's GATT rules and error codes.
    Scan → connect → setup (clock, firmware, config, status, notifications) → live readings and verdict changes → change the CO₂ interval →
    Measure CO₂ now → link lost and reconnect → Bluetooth off/on → Disconnect, on both the Android 14 and Android 12 Bluetooth APIs.
    Also: a rejected setting shows the firmware's error, and an alert fires once and starts the background service.
    The BMV080 is covered the same way: `FakeAqm` can also follow the reserved particle protocol (no real BMV080 or firmware for it yet).
  - A startup smoke test, and 16 screenshots (checked by eye).
- Not yet run on a real phone with the real AQM. First things to check: connect and reconnect, the warm-up screen after power-on,
  Measure CO₂ now, and an alert with the app in the background.

## Known limits

- Rev 1 temperature reads high at first: 5-6 °F above a reference thermometer a minute after start-up, almost equal after 50 minutes.
  For the first 20 minutes (a guess; the curve hasn't been measured) the app says "Settling, may read high". It doesn't change the values,
  and it can only tell when it saw the AQM start.
- History only covers time the phone was connected.
- Android 10 and 11: reconnecting from the background needs background location, which the app doesn't ask for; open the app to reconnect.
- Only one phone can be connected to the AQM at a time.
- Light theme only.

## Layout

```
app/src/main/java/com/aqm/app/
  protocol/AqmProtocol.kt   UUIDs, decoders/encoders (mirrors firmware aqm_ble_protocol.h)
  logic/                    ratings + verdicts, live state + warm-up, history maths + insights, alerts, formatting
  data/HistoryStore.kt      minute history CSV
  ble/                      GattSession (one connection, serialized GATT ops), AqmBle (scan, link loop)
  AqmController.kt          app-wide state: BLE, history, alerts, prefs, background service
  AqmService.kt, Notifier.kt
  ui/                       Compose screens, theme (Manrope, mockup colours), previews
app/src/test/...            unit tests; ui/ has FakeAqm, end-to-end, smoke and screenshot tests (Robolectric)
apk/AQM-0.2.0.apk           ready-made release build
```

Font: Manrope (SIL Open Font License, see `Manrope-OFL.txt`).
