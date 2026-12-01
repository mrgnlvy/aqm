# Power budget (estimate)

Paper estimate for firmware 0.5.1 on battery (USB unplugged, no BMV080), from datasheet typical values. **Not measured yet**: confirm with a power profiler (e.g. a Nordic PPK2 in source-meter mode at ~3.7 V on the battery connector, USB unplugged).
All loads sit behind linear regulators (the nRF's REG0 and the XC6220), so battery current ≈ load current.

## On: ≈ 1.5 mA (likely 1.3–2 mA)

| Load | Estimate | Basis |
| --- | --- | --- |
| SGP40 | 0.62 mA | 2.6 mA heater × 23 % duty (measure, 170 ms, measure, heater off, every second) + 34 µA idle |
| SCD41 | 0.46 mA | 0.20 mA idle + 77 mC per single shot / 300 s (Sensirion low-power app note: 450 µA) |
| Blue LED (steady on) | ~0.37 mA | (3.3 V − ~2.75 V) / 1.5 kΩ |
| nRF52840 + BLE | 0.05–0.1 mA | idle + RC-oscillator calibration, 1 Hz I²C/CPU, slow advertising or a 100 ms / latency 4 connection; no DC/DC. Fast advertising (first 30 s) adds ~0.2–0.3 mA |
| MAX17048, SHT4x, XC6220, BQ24075 | ~0.02 mA | ~4 µA (gauge hibernates at low C-rate), ~3 µA, 8 µA, ≤ 6.5 µA |

## Off (System OFF on battery): ≈ 45 µA typical (up to ~120 µA) ≈ 1.1 mAh/day

The always-powered SGP40 dominates: 34 µA typical, 105 µA max idle. Then the BQ24075 (≤ 6.5 µA), the MAX17048 in hibernate (3–4 µA) and the nRF in System OFF (< 1 µA). Rev 2 moves the SGP40 to the switched rail, giving ~12 µA.

## Battery life examples

| Cell | On continuously | Left off (v1.1) | Left off (rev 2) |
| --- | --- | --- | --- |
| 100 mAh | ~2.7 days | ~3 months | ~1 year |
| 250 mAh | ~7 days | ~7.5 months | ~2.5 years |

## Levers

- SGP40 sampled every 10 s instead of every second (the gas-index algorithm supports it): ~0.09 mA instead of 0.62 mA.
- LED: steady-on is about a quarter of the on current; a short blink every few seconds would save most of it.
- CO₂ every 60 s instead of 5 min: SCD41 ~1.5 mA. CO₂ off: 0.2 mA (idle).
- BMV080: < 68 mA while measuring. At ~10 s per reading that's ~11 mA average at one reading per minute, ~2.3 mA at one per 5 min, so it will dominate. Pick its interval after measuring.
- DC/DC on the nRF's REG1 only trims the nRF's share, which is small.

## Sources

- [Sensirion SCD4x low power operation app note](https://sensirion.com/en/media/documents/077BC86F/62BF01B9/CD_AN_SCD4x_Low_Power_Operation_D1.pdf)
- [Sensirion SGP40 datasheet](https://cdn.sparkfun.com/assets/8/3/0/e/9/SGP40_Datasheet.pdf)
- [TI BQ2407xT electrical characteristics](https://www.ti.com/document-viewer/lit/html/SLUS937C/electrical-characteristics-slus9374398)
- [MAX17048 datasheet](https://cdn.sparkfun.com/assets/b/b/2/c/b/MAX17048.pdf)
- nRF52840, SHT4x and XC6220 figures are typical datasheet values.
