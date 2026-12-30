/*
 * AQM particle values <-> BLE bytes (layouts in aqm_ble_protocol.h).
 * Pure functions, no hardware: tested in app/tests/pm.
 */

#ifndef AQM_PM_PROTO_H_
#define AQM_PM_PROTO_H_

#include <stdbool.h>
#include <stdint.h>
#include "aqm_ble_protocol.h"

struct aqm_pm;

/* ug/m3 -> 0.1 ug/m3, rounded; negative and NaN -> 0, saturates at 6553.5 */
uint16_t pm_tenths(float ug_m3);

/* now_ms: uptime. unix_offset_ms: added to the timestamp if synced. */
void pm_pack(uint8_t out[AQM_PM_LEN], const struct aqm_pm *pm, uint16_t period_s, bool is_new,
	     int64_t now_ms, bool synced, int64_t unix_offset_ms);

bool pm_interval_valid(uint32_t seconds);

#endif /* AQM_PM_PROTO_H_ */
