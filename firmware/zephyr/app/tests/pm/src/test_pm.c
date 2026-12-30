/* Particle support end to end, minus Bosch's library and the radio */

#include <math.h>
#include <string.h>
#include <zephyr/device.h>
#include <zephyr/drivers/emul.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/drivers/i2c_emul.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/ztest.h>

#include "pm.h"
#include "pm_proto.h"
#include "sensors.h"

/* ---- emulated sensor: checks the wire format ----------------------------- */

static struct {
	bool absent;
	bool measuring;
	int starts;
	int bad_frames;
	uint16_t result[5];
} chip;

static int chip_xfer(const struct emul *target, struct i2c_msg *msgs, int n, int addr)
{
	ARG_UNUSED(target);
	ARG_UNUSED(addr);
	if (chip.absent) {
		return -EIO;
	}
	if ((msgs[0].flags & I2C_MSG_READ) || msgs[0].len < 2) {
		chip.bad_frames++;
		return -EIO;
	}
	uint16_t hdr = sys_get_be16(msgs[0].buf);

	if (n == 2 && msgs[0].len == 2 && (msgs[1].flags & I2C_MSG_READ)) {
		static const uint16_t id[3] = {0x1234, 0x5678, 0x9ABC};
		const uint16_t *src = hdr == (0x01 << 1) ? id : chip.result;
		uint32_t want = hdr == (0x01 << 1) ? 6 : hdr == (0x03 << 1) ? 10 : 0;

		if (msgs[1].len != want) {
			chip.bad_frames++;
			return -EIO;
		}
		for (uint32_t i = 0; i < want / 2; i++) {
			sys_put_be16(src[i], &msgs[1].buf[i * 2]);
		}
		return 0;
	}
	if (n == 1 && msgs[0].len == 4 && hdr == (0x02 << 1)) {
		chip.measuring = sys_get_be16(&msgs[0].buf[2]) == 1;
		chip.starts += chip.measuring;
		return 0;
	}
	chip.bad_frames++;
	return -EIO;
}

static const struct i2c_emul_api chip_api = {.transfer = chip_xfer};
static int chip_init(const struct emul *e, const struct device *parent)
{
	ARG_UNUSED(e);
	ARG_UNUSED(parent);
	return 0;
}
EMUL_DT_DEFINE(DT_NODELABEL(bmv080_emul), chip_init, NULL, NULL, &chip_api, NULL);

/* the emulated bus wants a device behind every node on it */
#define NODE_DEVICE(n) DEVICE_DT_DEFINE(DT_NODELABEL(n), NULL, NULL, NULL, NULL, POST_KERNEL, 99, NULL);
FOR_EACH(NODE_DEVICE, (), bmv080_emul, max17048, sht4x, sgp40, scd41)

/* ---- fixture ------------------------------------------------------------- */

static int notified;
static void on_reading(void)
{
	notified++;
}

static void before(void *f)
{
	ARG_UNUSED(f);
	sensors_set_power(false);
	pm_set_interval(AQM_CFG_PM_INTERVAL_DEF);
	k_sleep(K_SECONDS(12)); /* out of any retry wait */
	memset(&chip, 0, sizeof(chip));
	memcpy(chip.result, (uint16_t[]){52, 87, 120, 0, 0}, sizeof(chip.result));
	notified = 0;
	pm_set_listener(on_reading);
}

static void after(void *f)
{
	ARG_UNUSED(f);
	zassert_equal(chip.bad_frames, 0, "malformed I2C transfers");
}

ZTEST_SUITE(pm, NULL, NULL, before, after, NULL);

static struct aqm_pm get(void)
{
	struct aqm_pm pm;

	pm_get(&pm);
	return pm;
}

/* ---- thread + duty cycle -------------------------------------------------- */

ZTEST(pm, test_first_reading_and_period)
{
	sensors_set_power(true);
	k_sleep(K_SECONDS(3));
	zassert_true(pm_sensor_ok());
	zassert_true(get().warming_up);
	zassert_false(get().valid);
	zassert_equal(notified, 0);

	k_sleep(K_SECONDS(10));
	struct aqm_pm pm = get();

	zassert_true(pm.valid);
	zassert_false(pm.warming_up);
	zassert_equal(pm.pm1, 52);
	zassert_equal(pm.pm2_5, 87);
	zassert_equal(pm.pm10, 120);
	zassert_equal(notified, 1);
	zassert_false(chip.measuring, "asleep between readings");

	k_sleep(K_SECONDS(280));
	zassert_equal(notified, 1);
	k_sleep(K_SECONDS(25));
	zassert_equal(notified, 2, "one reading per 300 s");
	zassert_equal(chip.starts, 2);
}

ZTEST(pm, test_flags_pass_through)
{
	chip.result[3] = 1;
	chip.result[4] = 1;
	sensors_set_power(true);
	k_sleep(K_SECONDS(13));
	zassert_true(get().obstructed);
	zassert_true(get().out_of_range);
}

ZTEST(pm, test_interval_change_restarts)
{
	sensors_set_power(true);
	k_sleep(K_SECONDS(60));
	zassert_equal(notified, 1);
	pm_set_interval(30);
	k_sleep(K_SECONDS(13));
	zassert_equal(notified, 2, "a new period starts with a reading");
	k_sleep(K_SECONDS(60));
	zassert_equal(notified, 4);
}

ZTEST(pm, test_off_then_measure_now)
{
	pm_set_interval(0);
	sensors_set_power(true);
	k_sleep(K_SECONDS(30));
	zassert_true(pm_sensor_ok(), "still detected while off");
	zassert_false(get().warming_up);
	zassert_equal(chip.starts, 0);

	pm_now();
	k_sleep(K_SECONDS(5));
	zassert_true(get().warming_up);
	k_sleep(K_SECONDS(8));
	zassert_equal(notified, 1);
	k_sleep(K_SECONDS(7200));
	zassert_equal(notified, 1, "one shot only");
	zassert_false(chip.measuring);
}

ZTEST(pm, test_measure_now)
{
	sensors_set_power(true);
	k_sleep(K_SECONDS(5));
	pm_now(); /* already measuring: must not start over */
	k_sleep(K_SECONDS(8));
	zassert_equal(notified, 1);
	zassert_equal(chip.starts, 1);

	k_sleep(K_SECONDS(60));
	pm_now();
	k_sleep(K_SECONDS(13));
	zassert_equal(notified, 2);
}

ZTEST(pm, test_switch_off_while_measuring)
{
	sensors_set_power(true);
	k_sleep(K_SECONDS(5));
	pm_set_interval(0);
	k_sleep(K_SECONDS(2));
	zassert_false(chip.measuring);
	zassert_false(get().warming_up);
	k_sleep(K_SECONDS(60));
	zassert_equal(notified, 0);
}

ZTEST(pm, test_missing_sensor_then_plugged_in)
{
	chip.absent = true;
	sensors_set_power(true);
	k_sleep(K_SECONDS(60));
	zassert_false(pm_sensor_ok());
	zassert_false(get().warming_up);
	zassert_false(get().valid);
	chip.absent = false;
	k_sleep(K_SECONDS(25));
	zassert_true(pm_sensor_ok());
	zassert_equal(notified, 1);
}

ZTEST(pm, test_sensor_lost_and_back)
{
	sensors_set_power(true);
	k_sleep(K_SECONDS(20));
	chip.absent = true;
	k_sleep(K_SECONDS(10));
	zassert_false(pm_sensor_ok());
	zassert_true(get().valid, "the last reading stays, with its age");
	chip.absent = false;
	k_sleep(K_SECONDS(30));
	zassert_true(pm_sensor_ok());
	zassert_equal(notified, 2);
}

ZTEST(pm, test_rail_cycle)
{
	sensors_set_power(true);
	k_sleep(K_SECONDS(20));
	zassert_true(get().valid);
	sensors_set_power(false);
	k_sleep(K_SECONDS(3));
	zassert_false(pm_sensor_ok());

	sensors_set_power(true);
	k_sleep(K_SECONDS(3));
	zassert_true(pm_sensor_ok());
	zassert_false(get().valid, "old readings go with the rail");
	k_sleep(K_SECONDS(10));
	zassert_equal(notified, 2);

	/* off and straight on again, mid-measurement */
	k_sleep(K_SECONDS(292));
	sensors_set_power(false);
	sensors_set_power(true);
	k_sleep(K_SECONDS(14));
	zassert_equal(notified, 3);
}

/* ---- BLE bytes ------------------------------------------------------------ */

ZTEST(pm, test_tenths)
{
	zassert_equal(pm_tenths(0.0f), 0);
	zassert_equal(pm_tenths(-3.0f), 0);
	zassert_equal(pm_tenths(NAN), 0);
	zassert_equal(pm_tenths(8.74f), 87);
	zassert_equal(pm_tenths(8.76f), 88);
	zassert_equal(pm_tenths(1000.0f), 10000);
	zassert_equal(pm_tenths(1e9f), 65535);
	zassert_equal(pm_tenths(INFINITY), 65535);
}

ZTEST(pm, test_pack)
{
	const struct aqm_pm pm = {.valid = true, .obstructed = true, .seq = 0x0102,
				  .uptime_ms = 100000, .pm1 = 52, .pm2_5 = 87, .pm10 = 300};
	const uint8_t want[20] = {1, 0x27, 0x02, 0x01, 0x64, 0xC0, 0xD0, 0x6A, 52, 0,
				  87, 0, 0x2C, 0x01, 20, 0, 0x2C, 0x01, 0, 0};
	uint8_t out[20];

	pm_pack(out, &pm, 300, true, 120500, true, 1792065536LL * 1000);
	zassert_mem_equal(out, want, 20);

	const struct aqm_pm warming = {.warming_up = true, .pm2_5 = 5};
	const uint8_t want2[20] = {1, 0x10, 0, 0, 7, [16] = 30};

	pm_pack(out, &warming, 30, true, 7000, false, 0);
	zassert_mem_equal(out, want2, 20);
}

ZTEST(pm, test_interval_limits)
{
	zassert_true(pm_interval_valid(0));
	zassert_false(pm_interval_valid(29));
	zassert_true(pm_interval_valid(30));
	zassert_true(pm_interval_valid(3600));
	zassert_false(pm_interval_valid(3601));
	zassert_false(pm_interval_valid(65536 + 30));
}
