# Hardware notes (board v1.1)

Bring-up findings that the firmware depends on. Planned fixes are in [rev2-changes.md](rev2-changes.md).

## Pins and power

| Signal | Pin | Notes |
| --- | --- | --- |
| Blue LED | P0.15 → D3 → R6 1.5 kΩ → GND | active high |
| POWER_SW button | P0.31 to GND, 100 nF | no external pull-up (use the internal one); GPIO only, switches no rail |
| PPH_VCC_CTRL | P0.13 → XC6220 EN (2 MΩ pull-down) | switched 3.3 V rail for the SCD41 and the BMV080 connector |
| I²C | SCL P0.19, SDA P0.23 | no pull-up resistors fitted; the nRF's ~13 kΩ internal pull-ups work at 100 kHz |
| Charger control | CHARGE_CTRL_1 P0.26, CHARGE_CTRL_2 P1.15 | |

The nRF52840 runs in high-voltage mode: VDDH comes from the BQ24075's OUT pin, and VDD_NRF is the nRF's REG0 output, set to 3.3 V (UICR.REGOUT0; the board code sets it on first boot).

| Part | Supply |
| --- | --- |
| SHT4x | VDD_NRF |
| SGP40 (VDD and VDDH) | VDD_NRF |
| MAX17048 | VBAT |
| SCD41 | PPH_VCC (switched) |
| BMV080 connector | PPH_VCC (switched) |
| BQ24075 | BAT = VBAT, OUT = VDDH |

So System OFF can't cut the SGP40 (34 µA idle), SHT4x, gauge or charger quiescent current. See [power-budget.md](power-budget.md).

## The I²C bus only works with PPH_VCC on

With the switched rail off, an I²C scan finds nothing; with it on, it finds 0x36 (MAX17048), 0x44 (SHT4x), 0x59 (SGP40) and 0x62 (SCD41). The unpowered SCD41's I/O protection diodes clamp SDA/SCL low, and the weak internal pull-ups can't fight that. Firmware rule on this board: switch the rail and the I²C pins together, and park the pins (inputs, no pulls) when the rail is off. While the AQM is on, the rail stays on and the SCD41 idles (~0.2 mA) between single shots. Rev 2 splits the bus.

## Bootloader and flash layout

- Adafruit nRF52 UF2 bootloader 0.11.0 (stock `ADM_B_NRF52840_1` build, drive label `ADM840BOOT`), SoftDevice S140 6.1.1 at 0x1000–0x25FFF. **Apps must be linked at 0x26000.** UF2 writes are accepted up to 0xEA000; 0xEA000–0xF3FFF is preserved as app data. UF2 family ID 0xADA52840.
- The bootloader accepts writes from 0x1000, so a UF2 built for the wrong base address overwrites the SoftDevice. The firmware build checks for this.
- The bootloader's own LED and DFU-button pins don't match this board, and there is no reset button. Once an app is running, the ways back into UF2 mode are the app's own escape hatches (hold the button 5 s, the `dfu` shell command, or any fault), or SWD. The app writes GPREGRET = 0x57 and resets.
- Don't make POWER_SW a custom bootloader's DFU button: every wake from System OFF is a reset with the button held.
- A full chip erase over SWD resets UICR.REGOUT0 to 1.8 V; the firmware sets it back to 3.3 V on first boot.

## Button and power behaviour (firmware 0.5.1)

- **On:** LED on, sensor rail on, sampling every second, BLE advertising.
- **On → hold ≥ 1 s** (the LED goes out as the "let go now" cue) and release: on battery → System OFF; on USB power → standby (LED, sensor rail and BLE off, USB shell still up). Unplugging USB in standby gives System OFF.
- **Off or standby → hold 1 s → on.** Short presses and plugging in USB don't turn it on.
- **Hold 5 s → UF2 bootloader**, from any state.
- Turning off disconnects a connected phone cleanly and switches the SGP40 heater off first.

## First readings (USB power, no battery, no BMV080)

- SHT4x 25.3 °C / 38.6 %RH; SCD41 583 ppm CO₂ (its own 21.8 °C / 45.4 %RH, with Sensirion's default 4 °C offset applied).
- Both T/RH sensors saw the same air (same absolute humidity within ~5 %). The board runs a few degrees warm, so the SHT4x reads high and its RH low. Against a reference thermometer it read 5–6 °F high a minute after start-up and almost equal after 50 minutes, so no fixed offset is applied; the cause of the start-up error isn't known. The firmware reports the SHT4x values.
- MAX17048 reads 0 V without a cell; recheck with a battery fitted.

## USB shell

COM port "AQM air-quality keychain": `aqm status`, `aqm read`, `aqm config [meas_s co2_s]`, `aqm ble`, `aqm battery`, `aqm pph on|off`, `aqm off`, `dfu`, plus Zephyr's `i2c`, `kernel` and `device` commands. Don't run `i2c` commands with the rail off.
