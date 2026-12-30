# AQM: a keychain air-quality monitor

A keychain-sized air-quality monitor built around a Nordic **nRF52840**. It measures CO₂, VOCs, temperature and humidity (particulate matter is planned), streams them over Bluetooth Low Energy, and comes with an Android app that turns the numbers into plain advice like "Getting stuffy, open a window".

![AQM board, version 1.1](docs/images/aqm-board-v1.1.jpg)

## What's on the board

| Part | Job |
| --- | --- |
| Nordic nRF52840 | MCU, BLE 5 radio (PCB meander antenna), USB |
| Sensirion SCD41 | CO₂ (photoacoustic NDIR), single-shot every 5 min |
| Sensirion SGP40 | VOC index (Sensirion's gas index algorithm runs on the nRF) |
| Sensirion SHT4x | Temperature and relative humidity |
| Bosch BMV080 (optional, needs Bosch's SDK to build) | PM1 / PM2.5 / PM10 |
| Maxim MAX17048 | Li-ion fuel gauge |
| TI BQ24075 | USB-C Li-ion charger and power path |
| Torex XC6220 | Switched 3.3 V rail for the CO₂ and particle sensors |

One button (hold 1 s for on/off) and one blue LED (steady while on). Test points for I²C, the rails and SWD are along the bottom edge. Designed in **KiCad 9**.

## Repository layout

```
aqm.kicad_pro / .kicad_sch / .kicad_pcb   current board (silkscreen "Version 1.1")
aqmv1.kicad_pro / .kicad_pcb              earlier v1 layout
footprints.pretty/  lib/                  project footprints, 3D models and symbols
bom/                                      BOM, pick-and-place files, interactive BOM (ibom.html)
production/  gerbers.zip                  fabrication outputs (gerbers, drill, netlist)
firmware/zephyr/                          Zephyr firmware: board definition (boards/aqm) and app
firmware/blink/                           first bare-metal bring-up test (superseded)
android/                                  Android app (Kotlin, Jetpack Compose) + prebuilt APK
docs/                                     BLE protocol, power budget, hardware notes, rev 2 plans
```

## Firmware

Zephyr 4.4 (nRF Connect SDK v3.4.1), app version **0.6.0**.

- Samples every second: SHT4x, then the SGP40 low-power sequence feeding Sensirion's VOC gas-index algorithm (fixed-point port). The SCD41 takes a single-shot reading every 5 min (the first one after power-up is discarded). The fuel gauge is read every 10 s.
- BLE peripheral with Device Information, Battery and a custom AQM service (live measurements, status, settings, commands). See [docs/ble-protocol.md](docs/ble-protocol.md).
- Power: on battery, "off" is nRF System OFF; on USB power it's a standby with the USB shell still available.
- USB serial shell (`aqm status`, `aqm read`, `aqm config`, `aqm ble`, `aqm battery`, `dfu`, …).

**Flashing** (no programmer needed): the board runs the Adafruit nRF52 UF2 bootloader with SoftDevice S140 6.1.1, and the app is linked at `0x26000`. Hold the button for 5 s (or run `dfu` in the USB shell) and the board appears as a USB drive called `ADM840BOOT`. Drag `firmware/zephyr/aqm_zephyr_ble.uf2` onto it. That prebuilt file is version 0.5.1, without particle support: a build with BMV080 support contains Bosch's library, so it isn't published here. Build it yourself as described in [docs/bmv080-plan.md](docs/bmv080-plan.md). Any firmware fault also drops back into the bootloader.

**Building:**

```sh
cd firmware/zephyr
west build -b aqm/nrf52840 app -- -DBOARD_ROOT=..
```

A post-build check (`boards/aqm/check_aqm_image.py`) refuses images linked at the wrong address, since the bootloader would let them overwrite the SoftDevice.

## Android app

![App screens: Find your AQM, Now, History, Device](docs/images/app-screens.png)

Scan and connect, a "right now" verdict with warm-up handling, per-sensor tiles, day/week history charts with plain-language summaries, settings and optional alerts that keep working in the background. It is ready for the BMV080: particle tiles and settings appear automatically once the firmware exposes them.

Install `android/apk/AQM-0.2.0.apk` (Android 8.0+), or open `android/` in Android Studio. Details, tests and build notes are in [android/README.md](android/README.md).

## Status

- Board v1.1 is up: all four fitted sensors and the USB shell work, and BLE has been checked with nRF Connect.
- The Android app is tested end-to-end against a simulated AQM; on-phone testing with the real board is the next step.
- Estimated current draw (not yet measured): about 1.5 mA while on, about 45 µA while off. See [docs/power-budget.md](docs/power-budget.md).
- Known board issues and the plan for rev 2 are in [docs/rev2-changes.md](docs/rev2-changes.md). The BMV080 integration plan is in [docs/bmv080-plan.md](docs/bmv080-plan.md). Pinout and bring-up findings are in [docs/hardware-notes.md](docs/hardware-notes.md).

## License

- Firmware and Android app: [MIT](LICENSE).
- Hardware design files (KiCad schematic and PCB, BOM, fabrication outputs): [CERN-OHL-P v2](LICENSE-HARDWARE).

Third-party parts keep their own licenses:

- Sensirion's gas index algorithm in `firmware/zephyr/app/src/gas_index/` (BSD-3-Clause, see the LICENSE there).
- The Manrope font in the Android app (SIL Open Font License, `android/Manrope-OFL.txt`).
- Some symbols, footprints and 3D models in `lib/` and `footprints.pretty/` come from component vendors and other open-hardware projects and remain under their original terms.
