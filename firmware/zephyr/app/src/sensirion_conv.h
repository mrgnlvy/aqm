/*
 * Pure helpers for the AQM sensors (no Zephyr dependencies, so they can be
 * unit-tested on a PC): Sensirion CRC-8 and the raw-to-unit conversions for
 * the SHT4x, SGP40, SCD41 and MAX17048.
 */

#ifndef AQM_SENSIRION_CONV_H_
#define AQM_SENSIRION_CONV_H_

#include <stdint.h>
#include <stddef.h>

/* CRC-8, polynomial 0x31, init 0xFF (all Sensirion sensors). crc(BE EF) = 0x92 */
uint8_t sensirion_crc8(const uint8_t *data, size_t len);

/* Unpack n big-endian 16-bit words, each followed by its CRC byte.
 * Returns 0, or -1 on a CRC mismatch.
 */
int sensirion_unpack_words(const uint8_t *buf, size_t n, uint16_t *words);

/* Write one word + CRC (3 bytes) at out. */
void sensirion_pack_word(uint16_t word, uint8_t *out);

/* SHT4x: T = -45 + 175 * S / 65535 degC, RH = -6 + 125 * S / 65535 %
 * (RH clamped to 0..100 %, as the datasheet recommends)
 */
int16_t sht4x_temp_centi(uint16_t raw);
uint16_t sht4x_rh_centi(uint16_t raw);

/* SGP40 compensation parameters for measure_raw (datasheet table 10):
 * RH ticks = RH% * 65535 / 100, T ticks = (T + 45) * 65535 / 175
 */
uint16_t sgp40_rh_ticks(int32_t rh_centi);
uint16_t sgp40_t_ticks(int32_t t_centi);

/* MAX17048: VCELL LSB 78.125 uV, SOC high byte = %, low byte = 1/256 % */
uint16_t max17048_mv(uint16_t vcell_raw);
uint8_t max17048_pct(uint16_t soc_raw);

#endif /* AQM_SENSIRION_CONV_H_ */
