/*
 * AQM firmware: shared declarations between main.c, sensors.c and ble.c
 */

#ifndef AQM_H_
#define AQM_H_

#include <stdbool.h>
#include <stdint.h>
#include <hal/nrf_power.h>

static inline bool aqm_vbus_present(void)
{
	return nrf_power_usbregstatus_vbusdet_get(NRF_POWER);
}

/* RESETREAS read (and cleared) by main() at boot */
uint32_t aqm_reset_reason(void);

#endif /* AQM_H_ */
