/*
 * Test stand-in for Bosch's driver (see bmv080.h here). Invented registers,
 * by header: 0x01 ID (3 words), 0x02 control (1 = measure, 0 = sleep),
 * 0x03 result (5 words: PM1, PM2.5, PM10 in 0.1 ug/m3, obstructed, range).
 * Strict about call order, so misuse of the real driver would show here.
 */
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include "bmv080.h"

#define MEASURE_MS 11170 /* datasheet: integration time + 1.17 s */

static struct {
	bool open, running, measuring;
	bmv080_callback_read_t rd;
	bmv080_callback_write_t wr;
	bmv080_callback_delay_t delay;
	bmv080_callback_tick_t tick;
	uint16_t period_s;
	uint32_t cycle_start;
} f;

static bmv080_status_code_t control(uint16_t v)
{
	return f.wr(NULL, 0x02, &v, 1) ? E_BMV080_FAKE_BUS : E_BMV080_OK;
}

bmv080_status_code_t bmv080_get_driver_version(uint16_t *major, uint16_t *minor, uint16_t *patch,
					       char git_hash[12], int32_t *num_commits_ahead)
{
	*major = *minor = *patch = 0;
	strcpy(git_hash, "fake");
	*num_commits_ahead = 0;
	return E_BMV080_OK;
}

bmv080_status_code_t bmv080_open(bmv080_handle_t *handle, const bmv080_sercom_handle_t sercom,
				 const bmv080_callback_read_t read,
				 const bmv080_callback_write_t write,
				 const bmv080_callback_delay_t delay_ms)
{
	uint16_t id[3];

	if (sercom == NULL || *handle != NULL || f.open) {
		return E_BMV080_FAKE_STATE;
	}
	memset(&f, 0, sizeof(f));
	f.rd = read;
	f.wr = write;
	f.delay = delay_ms;
	if (f.rd(NULL, 0x01, id, 3)) {
		return E_BMV080_FAKE_BUS;
	}
	f.open = true;
	*handle = &f;
	return E_BMV080_OK;
}

bmv080_status_code_t bmv080_reset(const bmv080_handle_t h)
{
	if (!h || !f.open) {
		return E_BMV080_FAKE_STATE;
	}
	f.running = false;
	f.period_s = 30;
	f.delay(2);
	return control(0);
}

bmv080_status_code_t bmv080_close(bmv080_handle_t *h)
{
	if (!*h || !f.open) {
		return E_BMV080_FAKE_STATE;
	}
	f.open = false;
	*h = NULL;
	return E_BMV080_OK;
}

bmv080_status_code_t bmv080_get_sensor_id(const bmv080_handle_t h, char id[13])
{
	uint16_t w[3];

	if (!h || !f.open || f.running) {
		return E_BMV080_FAKE_STATE;
	}
	if (f.rd(NULL, 0x01, w, 3)) {
		return E_BMV080_FAKE_BUS;
	}
	snprintf(id, 13, "%04X%04X%04X", w[0], w[1], w[2]);
	return E_BMV080_OK;
}

bmv080_status_code_t bmv080_set_parameter(const bmv080_handle_t h, const char *key,
					  const void *value)
{
	if (!h || !f.open || f.running || strcmp(key, "duty_cycling_period") != 0) {
		return E_BMV080_FAKE_STATE;
	}
	memcpy(&f.period_s, value, sizeof(f.period_s));
	return f.period_s >= 12 ? E_BMV080_OK : E_BMV080_FAKE_STATE;
}

bmv080_status_code_t bmv080_start_duty_cycling_measurement(const bmv080_handle_t h,
							   const bmv080_callback_tick_t tick_ms,
							   bmv080_duty_cycling_mode_t mode)
{
	(void)mode;
	if (!h || !f.open || f.running) {
		return E_BMV080_FAKE_STATE;
	}
	f.tick = tick_ms;
	f.running = f.measuring = true;
	f.cycle_start = f.tick();
	return control(1);
}

bmv080_status_code_t bmv080_serve_interrupt(const bmv080_handle_t h,
					    bmv080_callback_data_ready_t data_ready, void *param)
{
	if (!h || !f.open || !f.running) {
		return E_BMV080_FAKE_STATE;
	}

	uint32_t t = f.tick() - f.cycle_start;
	uint16_t w[5];

	if (f.measuring && t >= MEASURE_MS) {
		if (f.rd(NULL, 0x03, w, 5)) {
			return E_BMV080_FAKE_BUS;
		}
		f.measuring = false;

		bmv080_output_t out = {
			.pm1_mass_concentration = w[0] / 10.0f,
			.pm2_5_mass_concentration = w[1] / 10.0f,
			.pm10_mass_concentration = w[2] / 10.0f,
			.is_obstructed = w[3],
			.is_outside_measurement_range = w[4],
		};
		data_ready(out, param);
		return control(0);
	}
	if (!f.measuring && t >= (uint32_t)f.period_s * 1000) {
		f.cycle_start += (uint32_t)f.period_s * 1000;
		f.measuring = true;
		return control(1);
	}
	/* like a FIFO poll: fails when the sensor is gone */
	return f.rd(NULL, 0x01, w, 3) ? E_BMV080_FAKE_BUS : E_BMV080_OK;
}

bmv080_status_code_t bmv080_stop_measurement(const bmv080_handle_t h)
{
	if (!h || !f.open || !f.running) {
		return E_BMV080_FAKE_STATE;
	}
	f.running = false;
	return control(0);
}
