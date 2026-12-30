/* Test stand-in, not Bosch code: see bmv080.h next to this file */
#ifndef FAKE_BMV080_DEFS_H_
#define FAKE_BMV080_DEFS_H_

#include <stdbool.h>
#include <stdint.h>

typedef void *bmv080_handle_t;
typedef void *bmv080_sercom_handle_t;

typedef enum {
	E_BMV080_OK = 0,
	E_BMV080_ERROR_NULLPTR = 100,
	E_BMV080_WARNING_FIFO_EVENTS_OVERFLOW = 4,
	E_BMV080_WARNING_FIFO_SW_BUFFER_SIZE = 208,
	E_BMV080_WARNING_FIFO_HW_BUFFER_SIZE = 209,
	E_BMV080_FAKE_BUS = 900,   /* only in this fake */
	E_BMV080_FAKE_STATE = 901, /* only in this fake: wrong call order */
} bmv080_status_code_t;

typedef enum { E_BMV080_DUTY_CYCLING_MODE_0 = 0 } bmv080_duty_cycling_mode_t;

typedef struct {
	float runtime_in_sec;
	float pm2_5_mass_concentration;
	float pm1_mass_concentration;
	float pm10_mass_concentration;
	float pm2_5_number_concentration;
	float pm1_number_concentration;
	float pm10_number_concentration;
	bool is_obstructed;
	bool is_outside_measurement_range;
	float reserved_0;
	float reserved_1;
	float reserved_2;
	struct bmv080_extended_info_s *extended_info;
} bmv080_output_t;

typedef int8_t (*bmv080_callback_read_t)(bmv080_sercom_handle_t sercom_handle, uint16_t header,
					 uint16_t *payload, uint16_t payload_length);
typedef int8_t (*bmv080_callback_write_t)(bmv080_sercom_handle_t sercom_handle, uint16_t header,
					  const uint16_t *payload, uint16_t payload_length);
typedef int8_t (*bmv080_callback_delay_t)(uint32_t duration_in_ms);
typedef uint32_t (*bmv080_callback_tick_t)(void);
typedef void (*bmv080_callback_data_ready_t)(bmv080_output_t bmv080_output,
					     void *callback_parameters);

#endif
