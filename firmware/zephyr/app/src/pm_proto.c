/* AQM particle values <-> BLE bytes (see pm_proto.h) */

#include <string.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/sys/util.h>

#include "pm.h"
#include "pm_proto.h"

uint16_t pm_tenths(float ug_m3)
{
	if (!(ug_m3 > 0.0f)) {
		return 0; /* also NaN */
	}
	if (ug_m3 >= 6553.5f) {
		return UINT16_MAX;
	}
	return (uint16_t)(ug_m3 * 10.0f + 0.5f);
}

void pm_pack(uint8_t out[AQM_PM_LEN], const struct aqm_pm *pm, uint16_t period_s, bool is_new,
	     int64_t now_ms, bool synced, int64_t unix_offset_ms)
{
	int64_t at_ms = pm->valid ? pm->uptime_ms : now_ms;
	uint8_t flags = 0;
	uint16_t age = 0;

	memset(out, 0, AQM_PM_LEN);
	if (pm->valid) {
		flags |= AQM_PM_F_VALID;
		flags |= is_new ? AQM_PM_F_NEW : 0;
		flags |= pm->obstructed ? AQM_PM_F_OBSTRUCTED : 0;
		flags |= pm->out_of_range ? AQM_PM_F_OUT_OF_RANGE : 0;
		age = (uint16_t)CLAMP((now_ms - at_ms) / 1000, 0, UINT16_MAX);
		sys_put_le16(pm->pm1, &out[8]);
		sys_put_le16(pm->pm2_5, &out[10]);
		sys_put_le16(pm->pm10, &out[12]);
	}
	flags |= pm->warming_up ? AQM_PM_F_WARMING_UP : 0;
	flags |= synced ? AQM_PM_F_TIME_SYNCED : 0;

	out[0] = AQM_PROTO_VERSION;
	out[1] = flags;
	sys_put_le16(pm->seq, &out[2]);
	sys_put_le32((uint32_t)((at_ms + (synced ? unix_offset_ms : 0)) / 1000), &out[4]);
	sys_put_le16(age, &out[14]);
	sys_put_le16(period_s, &out[16]);
}

bool pm_interval_valid(uint32_t seconds)
{
	return seconds == 0 ||
	       (seconds >= AQM_CFG_PM_INTERVAL_MIN && seconds <= AQM_CFG_PM_INTERVAL_MAX);
}
