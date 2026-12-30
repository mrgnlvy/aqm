/*
 * AQM particle sensor (Bosch BMV080): PM1 / PM2.5 / PM10
 *
 * Runs Bosch's closed driver library (the "BMV080 SDK", not part of this
 * repository) on a low-priority thread of its own, over the sensor bus owned
 * by sensors.c. Only built with CONFIG_AQM_BMV080=y.
 *
 * The sensor is by far the largest load on the board (~68 mA while it
 * measures), so it runs in Bosch's duty-cycling mode: ~11 s of measuring at
 * the start of every pm_interval_s period, asleep for the rest.
 */

#ifndef AQM_PM_H_
#define AQM_PM_H_

#include <stdbool.h>
#include <stdint.h>
#include <zephyr/shell/shell.h>

struct aqm_pm {
	bool valid;         /* a reading exists (since the rail was switched on) */
	bool warming_up;    /* measuring, first reading not there yet */
	bool obstructed;    /* something is in front of the optics */
	bool out_of_range;  /* PM2.5 outside 0..1000 ug/m3 */
	uint16_t seq;       /* +1 per reading since boot */
	int64_t uptime_ms;  /* when the reading completed */
	uint16_t pm1;       /* 0.1 ug/m3 */
	uint16_t pm2_5;
	uint16_t pm10;
};

typedef void (*pm_listener_t)(void);

void pm_get(struct aqm_pm *out);

/* The BMV080 answers, and its last access succeeded */
bool pm_sensor_ok(void);

/* Called from the particle thread after every reading (one listener) */
void pm_set_listener(pm_listener_t cb);

void pm_set_interval(uint16_t seconds); /* 0 = off, else 30..3600 */
uint16_t pm_get_interval(void);
void pm_now(void); /* start a reading now, also while the interval is 0 */

/* sensors.c: the sensor rail was just switched on */
void pm_rail_on(void);

void pm_print_status(const struct shell *sh);

#endif /* AQM_PM_H_ */
