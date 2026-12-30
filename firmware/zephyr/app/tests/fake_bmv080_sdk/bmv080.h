/*
 * Test stand-in for the interface of Bosch's BMV080 driver, written for this
 * project from the BMV080 datasheet (BST-BMV080-DS000, section 5). It is not
 * Bosch code, and its register protocol is invented: it only lets the AQM
 * side (bus callbacks, thread, duty cycling, BLE values) be tested without the
 * closed library.
 */
#ifndef FAKE_BMV080_H_
#define FAKE_BMV080_H_

#include "bmv080_defs.h"

bmv080_status_code_t bmv080_get_driver_version(uint16_t *major, uint16_t *minor, uint16_t *patch,
					       char git_hash[12], int32_t *num_commits_ahead);
bmv080_status_code_t bmv080_open(bmv080_handle_t *handle,
				 const bmv080_sercom_handle_t sercom_handle,
				 const bmv080_callback_read_t read,
				 const bmv080_callback_write_t write,
				 const bmv080_callback_delay_t delay_ms);
bmv080_status_code_t bmv080_reset(const bmv080_handle_t handle);
bmv080_status_code_t bmv080_close(bmv080_handle_t *handle);
bmv080_status_code_t bmv080_get_sensor_id(const bmv080_handle_t handle, char id[13]);
bmv080_status_code_t bmv080_set_parameter(const bmv080_handle_t handle, const char *key,
					  const void *value);
bmv080_status_code_t bmv080_start_duty_cycling_measurement(const bmv080_handle_t handle,
							   const bmv080_callback_tick_t tick_ms,
							   bmv080_duty_cycling_mode_t mode);
bmv080_status_code_t bmv080_serve_interrupt(const bmv080_handle_t handle,
					    bmv080_callback_data_ready_t data_ready,
					    void *callback_parameters);
bmv080_status_code_t bmv080_stop_measurement(const bmv080_handle_t handle);

#endif
