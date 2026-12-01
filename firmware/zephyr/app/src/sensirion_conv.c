/*
 * Pure helpers for the AQM sensors, see sensirion_conv.h
 */

#include "sensirion_conv.h"

uint8_t sensirion_crc8(const uint8_t *data, size_t len)
{
	uint8_t crc = 0xFF;

	for (size_t i = 0; i < len; i++) {
		crc ^= data[i];
		for (int bit = 0; bit < 8; bit++) {
			crc = (crc & 0x80) ? (uint8_t)((crc << 1) ^ 0x31) : (uint8_t)(crc << 1);
		}
	}
	return crc;
}

int sensirion_unpack_words(const uint8_t *buf, size_t n, uint16_t *words)
{
	for (size_t i = 0; i < n; i++) {
		const uint8_t *p = &buf[3 * i];

		if (sensirion_crc8(p, 2) != p[2]) {
			return -1;
		}
		words[i] = (uint16_t)((p[0] << 8) | p[1]);
	}
	return 0;
}

void sensirion_pack_word(uint16_t word, uint8_t *out)
{
	out[0] = (uint8_t)(word >> 8);
	out[1] = (uint8_t)(word & 0xFF);
	out[2] = sensirion_crc8(out, 2);
}

int16_t sht4x_temp_centi(uint16_t raw)
{
	/* -4500 + 17500 * raw / 65535, rounded to nearest */
	int32_t t = -4500 + (int32_t)((17500LL * raw + 32767) / 65535);

	return (int16_t)t;
}

uint16_t sht4x_rh_centi(uint16_t raw)
{
	int32_t rh = -600 + (int32_t)((12500LL * raw + 32767) / 65535);

	if (rh < 0) {
		rh = 0;
	} else if (rh > 10000) {
		rh = 10000;
	}
	return (uint16_t)rh;
}

uint16_t sgp40_rh_ticks(int32_t rh_centi)
{
	if (rh_centi < 0) {
		rh_centi = 0;
	} else if (rh_centi > 10000) {
		rh_centi = 10000;
	}
	return (uint16_t)(((int64_t)rh_centi * 65535 + 5000) / 10000);
}

uint16_t sgp40_t_ticks(int32_t t_centi)
{
	if (t_centi < -4500) {
		t_centi = -4500;
	} else if (t_centi > 13000) {
		t_centi = 13000;
	}
	return (uint16_t)(((int64_t)(t_centi + 4500) * 65535 + 8750) / 17500);
}

uint16_t max17048_mv(uint16_t vcell_raw)
{
	/* 78.125 uV = 5/64 mV */
	return (uint16_t)(((uint32_t)vcell_raw * 5 + 32) / 64);
}

uint8_t max17048_pct(uint16_t soc_raw)
{
	uint8_t pct = (uint8_t)(soc_raw >> 8);

	return pct > 100 ? 100 : pct;
}
