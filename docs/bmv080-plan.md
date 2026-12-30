# BMV080 (particulate matter) integration plan

**Status (firmware 0.6.0):** implemented in `firmware/zephyr/app/src/pm.c`; it gives real readings on a rev 1 board (sensor at 0x54). PS high = I²C is confirmed by the datasheet (section 4.4.1.1).

Building it needs Bosch's BMV080 SDK (tested with 11.2.0). Its licence doesn't allow passing the SDK on, so it is not in this repository and never should be. Download it from Bosch, unpack it outside the repository, then from `firmware/zephyr`:

    west build -b aqm/nrf52840 app -- -DBOARD_ROOT=.. -DEXTRA_CONF_FILE=bmv080.conf -DBMV080_SDK_DIR=<absolute path to the SDK>

Without those last two options the firmware builds as before, with no particle support. Tests that need neither the sensor nor the SDK: `west build -b native_sim/native/64 app/tests/pm -d build-test -t run`.

On the board, `aqm read` shows the readings and `aqm pm` the driver version, errors, largest I²C transfers and stack headroom.

The rest of this page is the original plan.

## Connector U4 vs the BMV080's 13-pin flex

Mapping by net names in `production/netlist.ipc`, assuming connector pin n meets flex pin n (check the FPC contact side / pin-1 orientation against the layout before plugging in).

| BMV080 pin | Function | U4 net | Verdict |
| --- | --- | --- | --- |
| 1 VDDL | laser supply, 3.3 V | PPH_VCC | OK |
| 2 VSSA | analog ground | GND | OK |
| 3 VDDA | ADC supply 2.5–3.3 V | PPH_VCC | OK |
| 4 CSB | SPI chip select / I²C address bit 1 | GND | bit 1 = 0 |
| 5 MOSI | SPI MOSI / I²C SDA | SDA | OK |
| 6 SCK | serial clock | SCL | OK |
| 7 PS | interface select | PPH_VCC (high) | **check** in Bosch's datasheet that high = I²C |
| 8 VDDIO | interface supply 1.2–3.3 V | PPH_VCC | OK |
| 9 VSSD | digital ground | GND | OK |
| 10 VDDD | digital supply 2.5–3.3 V | PPH_VCC | OK |
| 11 MISO | SPI MISO / I²C address bit 0 | GND | bit 0 = 0 |
| 12 IRQ | interrupt, active low | not connected | OK: poll instead |
| 13 | do not connect | not connected | OK |

- I²C address with both address pins low: **0x54**. No clash with 0x36, 0x44, 0x59 or 0x62.
- First check after fitting: turn the AQM on and run `i2c scan i2c@40003000`; 0x54 should appear along with the other four.
- It sits on PPH_VCC like the SCD41, so the v1.1 rule (rail and I²C pins together) already covers it.

## Power

Bosch specifies < 68 mA average during continuous measurement and < 30 µA asleep: by far the largest load on the board. The firmware must duty-cycle it (~10 s per reading); pick the default period after measuring current. See [power-budget.md](power-budget.md).

## Firmware plan

1. Get Bosch's BMV080 SDK (closed, precompiled). Check it ships an ARM GCC build for Cortex-M4F and its float ABI; if it's hard-float, re-enable `CONFIG_FPU`.
2. RAM/flash: users report the SDK needing ~17 KB of RAM. The AQM uses 48 KB of 256 KB RAM and 206 KB of 784 KB flash, so there's room.
3. Implement the SDK's host callbacks on top of `sensors.c`: I²C read/write through the existing bus lock, delay, millisecond tick.
4. Run it on its own thread so the 1 s sampler keeps its timing; duty-cycling mode, polled (no IRQ on v1.1).
5. Outputs: PM1, PM2.5, PM10, obstruction and out-of-range flags → `aqm read`, Status bit 4, the Particles BLE characteristic.
6. Warm-up: report WARMING_UP for the first ~30 s.

## BLE and app

The Particles characteristic, Config v2 and control point 0x03 are reserved in [ble-protocol.md](ble-protocol.md). Existing characteristics don't change, so the current app keeps working; it already shows particle tiles, history, alerts and the particle interval as soon as the characteristic appears.
