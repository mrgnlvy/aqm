/*
 * AQM sensors: sensor rail (PPH_VCC) + I2C bus, and the sampler thread
 *
 * The sampler is the only user of the sensor bus. While the rail is on it
 * takes one sample per second:
 *   SHT4x     temperature + humidity (high repeatability)
 *   SGP40     raw VOC signal, compensated with the SHT4x values, run in
 *             Sensirion's low-power mode (heater on ~230 ms per second),
 *             then Sensirion's gas index algorithm -> VOC index
 *   SCD41     CO2 single shot every co2_interval_s (5 s per measurement;
 *             the first one after power-up is discarded, per Sensirion)
 *   MAX17048  battery voltage + state of charge every 10 s
 */

#ifndef AQM_SENSORS_H_
#define AQM_SENSORS_H_

#include <stdbool.h>
#include <stdint.h>

struct aqm_sample {
	uint32_t seq;           /* +1 per sample since boot */
	int64_t uptime_ms;      /* when it was taken */
	uint8_t valid;          /* AQM_MEAS_F_TRH_VALID ... AQM_MEAS_F_BATT_VALID */
	int16_t temp_centi;     /* 0.01 degC */
	uint16_t rh_centi;      /* 0.01 %RH */
	uint16_t voc_index;     /* 1..500, 0 while the algorithm is still learning */
	uint16_t voc_raw;       /* SGP40 SRAW ticks */
	uint16_t co2_ppm;
	int64_t co2_uptime_ms;  /* when the CO2 value was measured */
	uint16_t batt_mv;
	uint8_t batt_pct;
	uint8_t sensors_ok;     /* AQM_SENSOR_* bits: last access succeeded */
};

typedef void (*sensors_listener_t)(const struct aqm_sample *s);

/* Main thread only. Switches PPH_VCC and the I2C pins together (rev 1: the
 * bus only works with the rail on). Turning off first switches the SGP40
 * heater off: the SGP40 is always powered and would otherwise keep heating.
 */
void sensors_set_power(bool on);
bool sensors_powered(void);

/* Latest sample; false if there is none since boot */
bool sensors_get_latest(struct aqm_sample *out);

/* Called from the sampler thread after every sample (one listener) */
void sensors_set_listener(sensors_listener_t cb);

void sensors_set_co2_interval(uint16_t seconds); /* 0 = CO2 off */
uint16_t sensors_get_co2_interval(void);
void sensors_co2_now(void);
uint16_t sensors_i2c_errors(void);

#endif /* AQM_SENSORS_H_ */
