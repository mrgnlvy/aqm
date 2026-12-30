# AQM BLE protocol v1

Firmware 0.5.x and 0.6.x. The source of truth is [`firmware/zephyr/app/src/aqm_ble_protocol.h`](../firmware/zephyr/app/src/aqm_ble_protocol.h); the Android app mirrors it in `android/app/src/main/java/com/aqm/app/protocol/AqmProtocol.kt`.

All multi-byte fields are little-endian. Every value is at most 20 bytes, so everything works at the default ATT MTU of 23 without an MTU exchange. No pairing is needed.

## Advertising and connection

- Name `AQM-XXXX` (from the device address). The AQM service UUID is in the advertising data; the name is in the scan response.
- Advertising runs at 100–150 ms for 30 s after power-on or a disconnect, then every 1 s.
- One connection at a time. The AQM asks for a 50–100 ms interval, slave latency 4 and a 4 s supervision timeout.
- Standard services: Device Information (0x180A: manufacturer "AQM", model, firmware revision e.g. `0.5.1+0`, hardware revision) and Battery (0x180F, level in %, read + notify).

## AQM service `2df60001-74eb-4f6d-9f8f-0689bcfd88cb`

| Characteristic | UUID | Properties | Length |
| --- | --- | --- | --- |
| Measurement | `2df60002-…` | read, notify | 20 |
| Status | `2df60003-…` | read | 16 |
| Config | `2df60004-…` | read, write | 6 (8 with BMV080 support) |
| Control point | `2df60005-…` | write | 1–5 |
| Particles (BMV080 firmware only) | `2df60006-…` | read, notify | 20 |

All UUIDs share the base `2df6xxxx-74eb-4f6d-9f8f-0689bcfd88cb`. Byte 0 of Measurement, Status and Config is the protocol version; clients should check it before decoding. Layouts only grow: new fields are appended and existing offsets never move.

### Measurement (notified every `meas_interval_s`, default 1 s)

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u8 | version (1) |
| 1 | u8 | flags, see below |
| 2 | u16 | sequence number (+1 per sample, wraps) |
| 4 | u32 | timestamp, s: Unix time once the clock is set, otherwise seconds since boot |
| 8 | i16 | temperature, 0.01 °C (SHT4x) |
| 10 | u16 | relative humidity, 0.01 % (SHT4x) |
| 12 | u16 | VOC index 1–500 (100 = this room's normal), 0 while learning (first 45 s) |
| 14 | u16 | VOC raw signal, ticks (SGP40) |
| 16 | u16 | CO₂, ppm (last valid SCD41 reading) |
| 18 | u16 | battery voltage, mV |

Flags: bit 0 T/RH valid, 1 VOC raw valid, 2 VOC index valid, 3 CO₂ valid, 4 CO₂ new (changed since the previous notification), 5 battery valid, 6 timestamp is Unix time, 7 USB power. Ignore any field whose valid flag is clear.

Note: in 0.5.x the first notification after subscribing always sets "CO₂ new", even if that reading is minutes old. Read Status to get the real age of the CO₂ value.

Worked example: `01 EF D2 04 40 C0 D0 6A 2E 09 94 11 66 00 89 73 47 02 0A 0F` decodes to seq 1234, time 1792065600 (2026-10-15 12:00 UTC), 23.50 °C, 45.00 %RH, VOC index 102, raw 29577, CO₂ 583 ppm, 3850 mV, flags 0xEF.

### Status (read)

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u8 | version |
| 1 | u8 | sensors OK: bit 0 SHT4x, 1 SGP40, 2 SCD41, 3 MAX17048, 4 BMV080 |
| 2 | u8 | battery state of charge, %, 0xFF = unknown |
| 3 | u8 | flags: bit 0 USB power, 1 time synced, 2 sensor rail on |
| 4 | u32 | uptime, s |
| 8 | u32 | reset reason (nRF RESETREAS at boot) |
| 12 | u16 | I²C error count since boot (saturates) |
| 14 | u16 | age of the CO₂ reading, s (0xFFFF = none yet) |

### Config (read, write; 6 bytes; not stored, defaults at every power-on)

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u8 | version (must be 1 on write) |
| 1 | u8 | reserved, write 0 |
| 2 | u16 | `meas_interval_s`: Measurement notify period, 1–3600, default 1 |
| 4 | u16 | `co2_interval_s`: SCD41 single-shot period, 0 = off or 10–3600, default 300 |

Write all 6 bytes. A value out of range is rejected with ATT error 0x13 (Value Not Allowed), a wrong length with 0x0D.

### Control point (write with response)

| Opcode | Parameters | Action |
| --- | --- | --- |
| 0x01 SET_TIME | u32 Unix time, s | sets the clock used for timestamps (5 bytes total) |
| 0x02 CO2_NOW | none | starts a CO₂ measurement now |
| 0x03 PM_NOW | none | starts a particle reading now (BMV080 firmware only) |

Errors: 0x80 unknown opcode, 0x0D wrong length.

## Particles (BMV080 firmware only)

Present only in firmware built with BMV080 support (0.6.0 and later, see [bmv080-plan.md](bmv080-plan.md)). Clients should look for the characteristic and hide particle readings when it's missing.

**Particles** `2df60006-…`, read + notify, 20 bytes, notified when a reading completes:

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u8 | version (1) |
| 1 | u8 | flags: bit 0 PM valid, 1 PM new (notifications only), 2 obstructed, 3 out of range, 4 warming up (first reading still to come), 5 timestamp is Unix time |
| 2 | u16 | sequence number (+1 per reading, wraps) |
| 4 | u32 | time the reading completed, s (as in Measurement) |
| 8 | u16 | PM1, 0.1 µg/m³ |
| 10 | u16 | PM2.5, 0.1 µg/m³ |
| 12 | u16 | PM10, 0.1 µg/m³ |
| 14 | u16 | age of the reading, s |
| 16 | u16 | period between readings, s (0 = off) |
| 18 | u16 | reserved |

**Config v2**: 8 bytes, version byte 2, adds u16 `pm_interval_s` at offset 6 (0 = off, else 30–3600 s, default 300). Reads return v2. 6-byte v1 writes still work and leave the particle interval alone.
