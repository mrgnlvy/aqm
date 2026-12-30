/*
 * AQM particle sensor (see pm.h)
 *
 * Bosch's driver does all the work; this file gives it a bus, a clock and a
 * thread. Rules from the BMV080 datasheet (BST-BMV080-DS000):
 *   - open -> set parameters -> start -> serve_interrupt at least once per
 *     second -> stop. Parameters can only be set while stopped, so a new
 *     period means stop + start, and a start begins with a measurement.
 *   - reset reverts all parameters to their defaults.
 *   - duty-cycling mode can't be combined with the IRQ pin (which rev 1
 *     doesn't connect anyway), so the sensor is polled.
 *
 * The driver is opened once and kept open: when the rail goes off the sensor
 * simply loses power, and the next session starts with a driver reset.
 */

#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/logging/log.h>

#include "bmv080.h"
#include "bmv080_defs.h"

#include "aqm_ble_protocol.h"
#include "pm.h"
#include "pm_proto.h"
#include "sensors.h"

LOG_MODULE_REGISTER(aqm_pm, LOG_LEVEL_INF);

#define BMV080_ADDR          0x54   /* CSB and MISO tied to GND on rev 1 */
#define POLL_MS              500    /* Bosch: serve at least once per second */
#define IDLE_WAIT_MS         1000   /* nothing to serve: just notice a rail change */
#define MEASURE_MS           12000  /* 10 s integration + 1.2 s start-up, rounded up */
#define READING_GRACE_MS     20000  /* reading this late: something is wrong */
#define ONE_SHOT_PERIOD_S    3600   /* PM_NOW while off: stopped after one reading */
#define FAILS_BEFORE_RESTART 5
#define RETRY_MS             10000
#define TX_MAX_WORDS         256

static const struct i2c_dt_spec bmv080 = {
	.bus = DEVICE_DT_GET(DT_NODELABEL(i2c0)),
	.addr = BMV080_ADDR,
};

static atomic_t interval_s = ATOMIC_INIT(AQM_CFG_PM_INTERVAL_DEF);
static atomic_t now_req;
static atomic_t sensor_ok;
static K_SEM_DEFINE(kick, 0, 1); /* rail on, new interval or PM_NOW */
static pm_listener_t listener;

static struct k_spinlock state_lock;
static struct aqm_pm state;

/* For `aqm pm`: what the closed library asks of the bus, and how it fares */
static uint16_t max_rx_words;
static uint16_t max_tx_words;
static int last_bus_err;
static int last_sdk_err;
static uint32_t restarts;
static char sensor_id[13];
static uint16_t version[3]; /* of Bosch's driver */

/* ---- driver callbacks (particle thread) --------------------------------- */

static uint32_t session; /* rail session, see sensors.h */

/* On the wire: the header shifted left by one, then the payload words, all
 * most significant byte first.
 */
static int8_t bus_read(bmv080_sercom_handle_t handle, uint16_t header, uint16_t *payload,
		       uint16_t payload_length)
{
	ARG_UNUSED(handle);
	uint8_t hdr[2];

	sys_put_be16((uint16_t)(header << 1), hdr);
	max_rx_words = MAX(max_rx_words, payload_length);
	last_bus_err = sensors_bus_xfer(session, &bmv080, hdr, sizeof(hdr), (uint8_t *)payload,
					(size_t)payload_length * 2);
	if (last_bus_err) {
		return -1;
	}
	for (size_t i = 0; i < payload_length; i++) {
		payload[i] = sys_be16_to_cpu(payload[i]);
	}
	return 0;
}

static int8_t bus_write(bmv080_sercom_handle_t handle, uint16_t header, const uint16_t *payload,
			uint16_t payload_length)
{
	ARG_UNUSED(handle);
	static uint8_t tx[2 + TX_MAX_WORDS * 2]; /* one DMA transfer, in RAM */

	max_tx_words = MAX(max_tx_words, payload_length);
	if (payload_length > TX_MAX_WORDS) {
		last_bus_err = -EMSGSIZE;
		return -1;
	}
	sys_put_be16((uint16_t)(header << 1), tx);
	for (size_t i = 0; i < payload_length; i++) {
		sys_put_be16(payload[i], &tx[2 + i * 2]);
	}
	last_bus_err = sensors_bus_xfer(session, &bmv080, tx, 2 + (size_t)payload_length * 2,
					NULL, 0);
	return last_bus_err ? -1 : 0;
}

static int8_t delay_ms(uint32_t ms)
{
	k_msleep((int32_t)ms);
	return 0;
}

static uint32_t tick_ms(void)
{
	return k_uptime_get_32();
}

/* Called from inside bmv080_serve_interrupt() */
static void data_ready(bmv080_output_t out, void *param)
{
	bool *got = param;
	k_spinlock_key_t key = k_spin_lock(&state_lock);

	state.valid = true;
	state.warming_up = false;
	state.obstructed = out.is_obstructed;
	state.out_of_range = out.is_outside_measurement_range;
	state.seq++;
	state.uptime_ms = k_uptime_get();
	state.pm1 = pm_tenths(out.pm1_mass_concentration);
	state.pm2_5 = pm_tenths(out.pm2_5_mass_concentration);
	state.pm10 = pm_tenths(out.pm10_mass_concentration);
	k_spin_unlock(&state_lock, key);
	*got = true;
}

/* ---- particle thread ----------------------------------------------------- */

static bmv080_handle_t driver;

static struct {
	bool running;
	bool one_shot;       /* PM_NOW while the interval is 0 */
	uint16_t period_s;   /* what the sensor was started with */
	int64_t started_ms;  /* start of the current run */
	int64_t due_ms;      /* the next reading must be there by now + grace */
	int fails;
} run;

static void set_warming_up(bool on)
{
	k_spinlock_key_t key = k_spin_lock(&state_lock);

	state.warming_up = on && !state.valid;
	k_spin_unlock(&state_lock, key);
}

static bool sdk_ok(bmv080_status_code_t st, const char *what)
{
	if (st == E_BMV080_OK) {
		return true;
	}
	last_sdk_err = (int)st;
	if (sensors_session_alive(session)) {
		LOG_WRN("BMV080 %s failed: driver status %d, bus %d", what, (int)st, last_bus_err);
	}
	return false;
}

/* Sensor to a known state: awake on the bus, stopped, default parameters */
static bool bring_up(void)
{
	char hash[16]; /* Bosch's header says 12 in one place, 13 in another */
	int32_t ahead;

	last_bus_err = 0;
	(void)bmv080_get_driver_version(&version[0], &version[1], &version[2], hash, &ahead);
	if (driver == NULL &&
	    !sdk_ok(bmv080_open(&driver, (bmv080_sercom_handle_t)&bmv080, bus_read, bus_write,
				delay_ms), "open")) {
		if (driver != NULL && bmv080_close(&driver) == E_BMV080_OK) {
			driver = NULL;
		}
		return false;
	}
	if (!sdk_ok(bmv080_reset(driver), "reset") ||
	    !sdk_ok(bmv080_get_sensor_id(driver, sensor_id), "ID read")) {
		/* A fresh driver instance next time, if this one can be closed.
		 * If not, keep it: dropping it could leak the driver's memory.
		 */
		if (bmv080_close(&driver) == E_BMV080_OK) {
			driver = NULL;
		}
		return false;
	}
	return true;
}

static void stop(void)
{
	if (run.running) {
		(void)sdk_ok(bmv080_stop_measurement(driver), "stop");
		run.running = false;
	}
	set_warming_up(false);
}

static bool start(uint16_t period_s, bool one_shot)
{
	stop();
	if (!sdk_ok(bmv080_set_parameter(driver, "duty_cycling_period", &period_s), "set period") ||
	    !sdk_ok(bmv080_start_duty_cycling_measurement(driver, tick_ms,
							  E_BMV080_DUTY_CYCLING_MODE_0),
		    "start")) {
		return false;
	}
	run.running = true;
	run.one_shot = one_shot;
	run.period_s = period_s;
	run.started_ms = k_uptime_get();
	run.due_ms = run.started_ms + MEASURE_MS;
	run.fails = 0;
	set_warming_up(true);
	return true;
}

/* In the measuring part of the current period: a reading is on its way */
static bool measuring(void)
{
	return run.running &&
	       (k_uptime_get() - run.started_ms) % ((int64_t)run.period_s * 1000) < MEASURE_MS;
}

/* Start / stop / restart as asked. False: the sensor failed. */
static bool follow_settings(void)
{
	uint16_t want = (uint16_t)atomic_get(&interval_s);
	bool now = atomic_clear(&now_req);

	if (want == 0) {
		if (now && !measuring()) {
			return start(ONE_SHOT_PERIOD_S, true);
		}
		if (run.running && !run.one_shot) {
			if (now) {
				run.one_shot = true; /* let this one finish */
			} else {
				stop();
				LOG_INF("particle readings off");
			}
		}
		return true;
	}
	if (!run.running || run.one_shot || run.period_s != want || (now && !measuring())) {
		LOG_INF("particle reading every %u s", want);
		return start(want, false);
	}
	return true;
}

/* Dense particles or something in front of the optics: warnings, not faults.
 * The reading's own flags tell the user.
 */
static bool too_many_events(bmv080_status_code_t st)
{
	return st == E_BMV080_WARNING_FIFO_EVENTS_OVERFLOW ||
	       st == E_BMV080_WARNING_FIFO_SW_BUFFER_SIZE ||
	       st == E_BMV080_WARNING_FIFO_HW_BUFFER_SIZE;
}

/* False: the sensor failed */
static bool serve(void)
{
	bool got = false;
	bmv080_status_code_t st = bmv080_serve_interrupt(driver, data_ready, &got);

	if (got) {
		run.due_ms += (int64_t)run.period_s * 1000;
		if (run.one_shot) {
			stop();
		}
		pm_listener_t cb = listener;

		if (cb) {
			cb();
		}
	}
	if (st == E_BMV080_OK || too_many_events(st)) {
		run.fails = 0;
	} else {
		(void)sdk_ok(st, "serve");
		if (++run.fails >= FAILS_BEFORE_RESTART) {
			return false;
		}
	}
	if (run.running && k_uptime_get() > run.due_ms + READING_GRACE_MS) {
		LOG_WRN("BMV080: no reading in time");
		return false;
	}
	return true;
}

static void run_session(void)
{
	k_spinlock_key_t key = k_spin_lock(&state_lock);
	uint16_t seq = state.seq;

	memset(&state, 0, sizeof(state));
	state.seq = seq;
	k_spin_unlock(&state_lock, key);
	memset(&run, 0, sizeof(run));

	while (sensors_session_alive(session)) {
		bool ok = bring_up();

		if (ok) {
			LOG_INF("BMV080 %s ready", sensor_id);
			atomic_set(&sensor_ok, 1);
		}
		while (ok && sensors_session_alive(session)) {
			ok = follow_settings() && (!run.running || serve());
			if (ok) {
				(void)k_sem_take(&kick, K_MSEC(run.running ? POLL_MS
									  : IDLE_WAIT_MS));
			}
		}
		atomic_set(&sensor_ok, 0);
		run.running = false;
		set_warming_up(false);
		if (sensors_session_alive(session)) {
			restarts++;
			k_msleep(RETRY_MS);
		}
	}
}

static void pm_thread(void *p1, void *p2, void *p3)
{
	ARG_UNUSED(p1);
	ARG_UNUSED(p2);
	ARG_UNUSED(p3);

	for (;;) {
		while (!sensors_session(&session)) {
			(void)k_sem_take(&kick, K_FOREVER);
		}
		run_session();
	}
}

/* Below the sampler (7), so the library's number crunching never delays the
 * 1 s sample the VOC algorithm depends on.
 */
K_THREAD_DEFINE(aqm_pm, CONFIG_AQM_BMV080_STACK_SIZE, pm_thread, NULL, NULL, NULL, 9,
		IS_ENABLED(CONFIG_FPU) ? K_FP_REGS : 0, 0);

/* ---- API ----------------------------------------------------------------- */

void pm_get(struct aqm_pm *out)
{
	k_spinlock_key_t key = k_spin_lock(&state_lock);

	*out = state;
	k_spin_unlock(&state_lock, key);
}

bool pm_sensor_ok(void)
{
	return atomic_get(&sensor_ok);
}

void pm_set_listener(pm_listener_t cb)
{
	listener = cb;
}

void pm_set_interval(uint16_t seconds)
{
	if (atomic_set(&interval_s, seconds) != seconds) {
		k_sem_give(&kick);
	}
}

uint16_t pm_get_interval(void)
{
	return (uint16_t)atomic_get(&interval_s);
}

void pm_now(void)
{
	atomic_set(&now_req, 1);
	k_sem_give(&kick);
}

void pm_rail_on(void)
{
	k_sem_give(&kick);
}

void pm_print_status(const struct shell *sh)
{
	size_t unused = 0;

	(void)k_thread_stack_space_get(aqm_pm, &unused);
	shell_print(sh, "driver:       Bosch %u.%u.%u", version[0], version[1],
		    version[2]);
	shell_print(sh, "sensor:       %s%s%s", pm_sensor_ok() ? "ok" : "not responding",
		    sensor_id[0] ? ", ID " : "", sensor_id);
	shell_print(sh, "last errors:  driver %d, bus %d; %u restarts", last_sdk_err, last_bus_err,
		    restarts);
	shell_print(sh, "largest I2C:  read %u, write %u words", max_rx_words, max_tx_words);
	shell_print(sh, "stack:        %u of %u bytes never used", (unsigned int)unused,
		    CONFIG_AQM_BMV080_STACK_SIZE);
}
