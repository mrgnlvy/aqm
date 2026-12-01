# Board rev 2: change list

Based on bring-up of board v1.1 (see [hardware-notes.md](hardware-notes.md)) and `production/netlist.ipc`. "Unconnected" means KiCad's `unconnected-(…)` net names in the netlist; confirm against the schematic.

## Must fix

1. **BQ24075 ILIM (pin 12): fit a resistor to GND.** The netlist shows ILIM unconnected, and TI's pin table says "Leaving ILIM unconnected disables all charging", without qualifying that by mode. So even in the current USB500 configuration (EN2 = GND, EN1 = VDDH) the battery may not charge. Check on v1.1 with a battery fitted: the CHG LED (D4) should light. Value: 1.1–8 kΩ per the datasheet's ILIM equation, set at or above 500 mA so USB500 stays the active limit.
2. **Split I²C into two buses** (the nRF52840 has two TWIMs).
   - Bus A, always powered: MAX17048 (VBAT) and SHT4x (VDD_NRF), pull-ups to VDD_NRF.
   - Bus B, switched: SGP40, SCD41 and BMV080, all on PPH_VCC, pull-ups to PPH_VCC.
   - Why: on v1.1 the unpowered SCD41 holds the whole bus low, so nothing answers unless PPH_VCC is on. With the split, battery and T/RH can be read at any time, and unpowered parts can't clamp powered ones.
3. **Move the SGP40 to the switched rail** (part of 2). Its idle current is 34 µA typical / 105 µA max, versus well under 1 µA for nRF System OFF, and today it's powered whenever a battery is connected: about 0.8 mAh/day, flattening a 100 mAh cell in about 4 months while "off". Trade-off: the VOC index re-learns its baseline after each power-up (it already does in firmware 0.5.x).
4. **Add real I²C pull-ups (2.2–4.7 kΩ) on each bus, to that bus's own rail.** v1.1 relies on the nRF's ~13 kΩ internal pull-ups, which work at 100 kHz but leave no margin for 400 kHz or longer traces/flex. Pulling bus B to the switched rail leaves no leakage path when it's off.
5. **Add a reset button on P0.18.** The UF2 bootloader enables P0.18 as pin reset and enters the UF2 drive on a double reset (second press within 500 ms). Today a firmware hang without a fault can only be recovered over SWD. Also add a standard SWD footprint (e.g. Tag-Connect) if the SWD pads aren't one already.

## Should do

6. **MAX17048 ALRT (pin 5) → GPIO.** Unconnected today. It's open-drain, so the internal pull-up is enough. Gives low-SOC, voltage and 1 % change interrupts (also a System OFF wake source) instead of polling.
7. **BQ24075 /CHG and /PGOOD → GPIOs.** /CHG only drives LED D4 and /PGOOD is unconnected, so firmware can't tell charging from charged. Check the /CHG logic levels with the LED still in the path.
8. **Current-measurement jumper.** A solder jumper or 0 Ω in series with the battery (optionally also on VDDH/PPH_VCC) so a power profiler can measure the whole board without cutting traces.
9. **Thermal isolation for the SHT4x and SGP40.** Place them at the board edge, away from the BQ24075, XC6220 and nRF, with slots in the PCB around them and venting in the enclosure. Charger dissipation is about (VBUS − VBAT) × Icharge, e.g. ~0.4 W at 300 mA: enough to skew T/RH by degrees on a keychain-sized board.
10. **Consider a true ship/storage mode.** BQ24075 SYSOFF is tied to GND, so the battery can never be disconnected; "off" is System OFF plus the gauge, charger and (today) the SGP40. Driving SYSOFF needs a small latch: once the nRF is unpowered, its pin protection diodes pull SYSOFF low. The alternative is a charger with a built-in ship mode exited by the button or USB.

## Nice to have

11. **LED.** The blue LED through R6 (1.5 kΩ) from 3.3 V gets only a fraction of a mA, and VDD_NRF sags near the end of the battery, so the LED fades just when a low-battery warning is needed. Lower R6 or use a lower-Vf colour.
12. **Keep SCL off P0.19, or build an AQM-specific bootloader.** The stock bootloader drives P0.19 as its status LED while the UF2 drive is up, which pushes 3.3 V into the unpowered SCD41's SCL pin. Probably harmless, but avoidable. A custom bootloader also gets the right LED and a real DFU pin (never POWER_SW).

## Verify on v1.1 before freezing rev 2

- Charging with a battery fitted (item 1).
- System OFF current with a power profiler (confirms item 3's numbers).
- 32.768 kHz crystal (Y2) start-up; the firmware still uses the internal RC oscillator.
- DC/DC with the fitted L2/L4.
- BMV080 on its connector: pinout vs Bosch's flex, interface/address strapping, power-up time.
- BLE range with the current antenna.

## Sources

- [TI BQ24075 pin functions](https://www.ti.com.cn/document-viewer/cn/lit/html/ZHCSIF0N/GUID-B4D15AEA-2056-4E83-8CC3-9D1E9E758367)
- [Sensirion SGP40 datasheet](https://cdn.sparkfun.com/assets/8/3/0/e/9/SGP40_Datasheet.pdf)
