/*
 * AQM sensors: sensor rail + I2C bus, and the sampler thread (see sensors.h)
 *
 * The sensors are driven directly over I2C here rather than through Zephyr's
 * sensor drivers, so that the bus lock is held only for each short transfer
 * (never across a measurement wait), the SGP40 can run Sensirion's low-power
 * sequence with exact T/RH compensation, and the 5 s SCD41 single shot runs
 * in the background of the 1 s loop.
 */

#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/drivers/i2c.h>
#include <zephyr/drivers/regulator.h>
#include <zephyr/pm/device.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/logging/log.h>

#include "aqm_ble_protocol.h"
#include "pm.h"
#include "sensors.h"
#include "sensirion_conv.h"
#include "gas_index/sensirion_gas_index_algorithm.h"

LOG_MODULE_REGISTER(aqm_sensors, LOG_LEVEL_INF);

#define SAMPLE_PERIOD_MS 1000 /* also the gas index algorithm's sampling interval */
#define RAIL_POWER_UP_MS 50   /* SCD41 needs 30 ms after power-up */

#define SHT4X_CMD_MEASURE_HIGH 0xFD
#define SHT4X_MEASURE_MS       10    /* high repeatability: 8.3 ms max */

#define SGP40_CMD_MEASURE_RAW  0x260F
#define SGP40_CMD_HEATER_OFF   0x3615
#define SGP40_MEASURE_MS       30
#define SGP40_PREHEAT_MS       170   /* Sensirion low-power mode: heater on 170 ms early */

#define SCD41_CMD_SINGLE_SHOT  0x219D
#define SCD41_CMD_READ_MEAS    0xEC05
#define SCD41_CMD_WAKE_UP      0x36F6
#define SCD41_SINGLE_SHOT_MS   5000
#define SCD41_READ_MARGIN_MS   100   /* read a little after the 5 s maximum (else NACK) */
#define SCD41_READ_GRACE_MS    3000  /* keep trying to read this long after that */
#define SCD41_RETRY_MS         10000

#define MAX17048_REG_VCELL 0x02
#define MAX17048_REG_SOC   0x04
#define BATT_PERIOD_MS     10000
#define BATT_MIN_MV        2500  /* below this there is no cell (gauge can't run) */

#define FAILS_BEFORE_BACKOFF 3
#define BACKOFF_MS           10000

#define SAMPLER_STACK_SIZE 2560
#define SAMPLER_PRIORITY   7

enum { S_SHT4X, S_SGP40, S_SCD41, S_MAX17048, S_COUNT }; /* bit n = AQM_SENSOR_* */
static const char *const sensor_names[S_COUNT] = {"SHT4x", "SGP40", "SCD41", "MAX17048"};

static const struct device *const pph_vcc = DEVICE_DT_GET(DT_NODELABEL(pph_vcc));
static const struct device *const bus = DEVICE_DT_GET(DT_NODELABEL(i2c0));
static const struct i2c_dt_spec sht4x = I2C_DT_SPEC_GET(DT_NODELABEL(sht4x));
static const struct i2c_dt_spec sgp40 = I2C_DT_SPEC_GET(DT_NODELABEL(sgp40));
static const struct i2c_dt_spec scd41 = I2C_DT_SPEC_GET(DT_NODELABEL(scd41));
static const struct i2c_dt_spec max17048 = I2C_DT_SPEC_GET(DT_NODELABEL(max17048));

/* ---- rail + bus -------------------------------------------------------- */

static K_MUTEX_DEFINE(bus_lock);  /* held for one transfer, or a rail change */
static atomic_t rail_on;          /* written under bus_lock */
static atomic_t rail_gen;         /* +1 per rail-on; a sampling session is tied to one */
static K_SEM_DEFINE(rail_sem, 0, 1);
static atomic_t i2c_errors;

static int write_cmd16_locked(const struct i2c_dt_spec *dev, uint16_t cmd)
{
	uint8_t b[2] = {cmd >> 8, cmd & 0xFF};

	return i2c_write_dt(dev, b, sizeof(b));
}

void sensors_set_power(bool on)
{
	k_mutex_lock(&bus_lock, K_FOREVER);

	if (on && !atomic_get(&rail_on)) {
		if (device_is_ready(pph_vcc) && !regulator_is_enabled(pph_vcc)) {
			(void)regulator_enable(pph_vcc);
		}
		k_msleep(RAIL_POWER_UP_MS);
		(void)pm_device_action_run(bus, PM_DEVICE_ACTION_RESUME);
		atomic_inc(&rail_gen);
		atomic_set(&rail_on, 1);
		LOG_INF("sensor rail on");
		k_sem_give(&rail_sem);
		if (IS_ENABLED(CONFIG_AQM_BMV080)) {
			pm_rail_on();
		}
	} else if (!on) {
		bool was_on = atomic_get(&rail_on);

		if (was_on) {
			/* The SGP40 runs from VDD_NRF and keeps heating (~3 mA) until
			 * told otherwise; once the rail is off the bus is dead.
			 */
			(void)write_cmd16_locked(&sgp40, SGP40_CMD_HEATER_OFF);
		}
		atomic_set(&rail_on, 0);
		/* I2C pins to their sleep state (inputs, no pulls) first, so the
		 * pull-ups never feed the unpowered sensors.
		 */
		(void)pm_device_action_run(bus, PM_DEVICE_ACTION_SUSPEND);
		if (device_is_ready(pph_vcc) && regulator_is_enabled(pph_vcc)) {
			(void)regulator_disable(pph_vcc);
		}
		if (was_on) {
			LOG_INF("sensor rail off");
		}
	}

	k_mutex_unlock(&bus_lock);
}

bool sensors_powered(void)
{
	return atomic_get(&rail_on);
}

static bool alive(uint32_t gen)
{
	return atomic_get(&rail_on) && (uint32_t)atomic_get(&rail_gen) == gen;
}

/* One I2C transfer, only if the rail is still on for this session.
 * -ENODEV: the rail went off (not the sensor's fault).
 */
static int xfer(uint32_t gen, const struct i2c_dt_spec *dev, const uint8_t *tx, size_t tx_len,
		uint8_t *rx, size_t rx_len)
{
	int err;

	k_mutex_lock(&bus_lock, K_FOREVER);
	if (!alive(gen)) {
		err = -ENODEV;
	} else if (rx_len == 0) {
		err = i2c_write_dt(dev, tx, tx_len);
	} else if (tx_len == 0) {
		err = i2c_read_dt(dev, rx, rx_len);
	} else {
		err = i2c_write_read_dt(dev, tx, tx_len, rx, rx_len);
	}
	k_mutex_unlock(&bus_lock);

	if (err != 0 && err != -ENODEV && atomic_get(&i2c_errors) < UINT16_MAX) {
		atomic_inc(&i2c_errors);
	}
	return err;
}

static int cmd16(uint32_t gen, const struct i2c_dt_spec *dev, uint16_t cmd)
{
	uint8_t b[2] = {cmd >> 8, cmd & 0xFF};

	return xfer(gen, dev, b, sizeof(b), NULL, 0);
}

/* ---- sensor primitives -------------------------------------------------- */

static int sht4x_measure(uint32_t gen, int16_t *t_centi, uint16_t *rh_centi)
{
	uint8_t cmd = SHT4X_CMD_MEASURE_HIGH;
	uint8_t rx[6];
	uint16_t w[2];
	int err = xfer(gen, &sht4x, &cmd, 1, NULL, 0);

	if (err) {
		return err;
	}
	k_msleep(SHT4X_MEASURE_MS);
	err = xfer(gen, &sht4x, NULL, 0, rx, sizeof(rx));
	if (err) {
		return err;
	}
	if (sensirion_unpack_words(rx, 2, w)) {
		return -EBADMSG;
	}
	*t_centi = sht4x_temp_centi(w[0]);
	*rh_centi = sht4x_rh_centi(w[1]);
	return 0;
}

static int sgp40_measure_once(uint32_t gen, const uint8_t comp[6], uint16_t *sraw)
{
	uint8_t tx[8] = {SGP40_CMD_MEASURE_RAW >> 8, SGP40_CMD_MEASURE_RAW & 0xFF};
	uint8_t rx[3];

	memcpy(&tx[2], comp, 6);
	int err = xfer(gen, &sgp40, tx, sizeof(tx), NULL, 0);

	if (err) {
		return err;
	}
	k_msleep(SGP40_MEASURE_MS);
	err = xfer(gen, &sgp40, NULL, 0, rx, sizeof(rx));
	if (err) {
		return err;
	}
	return sensirion_unpack_words(rx, 1, sraw) ? -EBADMSG : 0;
}

/* Sensirion's low-power mode (gas-index-algorithm README): a first, ignored
 * measurement switches the heater on, the real one follows 170 ms later,
 * then the heater goes off again. Heater on ~23 % of the time.
 */
static int sgp40_measure(uint32_t gen, int16_t t_centi, uint16_t rh_centi, uint16_t *sraw)
{
	uint8_t comp[6];
	uint16_t ignored;
	int64_t start = k_uptime_get();

	sensirion_pack_word(sgp40_rh_ticks(rh_centi), &comp[0]);
	sensirion_pack_word(sgp40_t_ticks(t_centi), &comp[3]);

	int err = sgp40_measure_once(gen, comp, &ignored);

	if (err == 0) {
		k_sleep(K_TIMEOUT_ABS_MS(start + SGP40_MEASURE_MS + SGP40_PREHEAT_MS));
		err = sgp40_measure_once(gen, comp, sraw);
	}
	(void)cmd16(gen, &sgp40, SGP40_CMD_HEATER_OFF);
	return err;
}

static int scd41_read(uint32_t gen, uint16_t w[3])
{
	uint8_t rx[9];
	int err = cmd16(gen, &scd41, SCD41_CMD_READ_MEAS);

	if (err) {
		return err;
	}
	k_msleep(1);
	err = xfer(gen, &scd41, NULL, 0, rx, sizeof(rx));
	if (err) {
		return err;
	}
	return sensirion_unpack_words(rx, 3, w) ? -EBADMSG : 0;
}

static int max17048_read_reg(uint32_t gen, uint8_t reg, uint16_t *val)
{
	uint8_t rx[2];
	int err = xfer(gen, &max17048, &reg, 1, rx, sizeof(rx));

	if (err == 0) {
		*val = (uint16_t)((rx[0] << 8) | rx[1]);
	}
	return err;
}

/* ---- sampler ------------------------------------------------------------ */

enum co2_state { CO2_IDLE, CO2_MEASURING };

static struct session {
	uint32_t gen;
	GasIndexAlgorithmParams voc;
	uint8_t ok;                  /* AQM_SENSOR_* bits */
	uint8_t fails[S_COUNT];      /* consecutive failures */
	int64_t skip_until[S_COUNT]; /* back-off after repeated failures */
	enum co2_state co2_state;
	bool co2_discard;            /* next reading is the first after power-up */
	bool co2_want_now;
	int64_t co2_started;
	int64_t co2_last_start;      /* last real (not discarded) shot */
	int64_t co2_retry_at;
	int64_t batt_next;
} ses;

static struct k_spinlock latest_lock;
static struct aqm_sample latest;
static bool have_latest;
static uint32_t seq;
static atomic_t co2_interval = ATOMIC_INIT(AQM_CFG_CO2_INTERVAL_DEF);
static atomic_t co2_now_req;
static sensors_listener_t listener;

static bool sensor_due(int i, int64_t now)
{
	return now >= ses.skip_until[i];
}

static void sensor_result(int i, int err, int64_t now)
{
	if (err == -ENODEV) {
		return; /* rail went off */
	}
	if (err == 0) {
		if (ses.fails[i] >= FAILS_BEFORE_BACKOFF) {
			LOG_INF("%s responding again", sensor_names[i]);
		}
		ses.fails[i] = 0;
		ses.ok |= BIT(i);
		return;
	}
	ses.ok &= ~BIT(i);
	if (ses.fails[i] < UINT8_MAX) {
		ses.fails[i]++;
	}
	if (ses.fails[i] == 1) {
		LOG_WRN("%s error %d", sensor_names[i], err);
	}
	if (ses.fails[i] >= FAILS_BEFORE_BACKOFF) {
		if (ses.fails[i] == FAILS_BEFORE_BACKOFF) {
			LOG_WRN("%s not responding; retrying every %d s", sensor_names[i],
				BACKOFF_MS / 1000);
		}
		ses.skip_until[i] = now + BACKOFF_MS;
	}
}

static void co2_step(struct aqm_sample *s, int64_t now)
{
	uint32_t interval_s = (uint32_t)atomic_get(&co2_interval);
	int err;

	if (atomic_clear(&co2_now_req)) {
		ses.co2_want_now = true;
	}

	if (ses.co2_state == CO2_IDLE) {
		bool scheduled = interval_s != 0 &&
				 now >= ses.co2_last_start + (int64_t)interval_s * 1000;

		if (!(scheduled || ses.co2_want_now) || now < ses.co2_retry_at ||
		    !sensor_due(S_SCD41, now)) {
			return;
		}
		err = cmd16(ses.gen, &scd41, SCD41_CMD_SINGLE_SHOT);
		if (err == -ENODEV) {
			return;
		}
		if (err) {
			sensor_result(S_SCD41, err, now);
			/* in case it was left in power-down: wake_up is never ACKed */
			(void)cmd16(ses.gen, &scd41, SCD41_CMD_WAKE_UP);
			ses.co2_retry_at = now + SCD41_RETRY_MS;
			return;
		}
		ses.co2_state = CO2_MEASURING;
		ses.co2_started = now;
		if (!ses.co2_discard) {
			ses.co2_last_start = now;
			ses.co2_want_now = false;
		}
		return;
	}

	/* CO2_MEASURING. The 1 s ticks keep their phase, so this reads 6 s
	 * after the shot started.
	 */
	int64_t ready_at = ses.co2_started + SCD41_SINGLE_SHOT_MS + SCD41_READ_MARGIN_MS;

	if (now < ready_at) {
		return;
	}

	uint16_t w[3];

	err = scd41_read(ses.gen, w);
	if (err == -ENODEV) {
		return;
	}
	if (err) {
		if (now < ready_at + SCD41_READ_GRACE_MS) {
			return; /* not ready yet: try again next second */
		}
		sensor_result(S_SCD41, err, now);
		ses.co2_state = CO2_IDLE;
		ses.co2_retry_at = now + SCD41_RETRY_MS;
		return;
	}
	sensor_result(S_SCD41, 0, now);
	ses.co2_state = CO2_IDLE;
	if (ses.co2_discard) {
		/* Sensirion: discard the first single shot after power-up; the
		 * real one starts on the next tick.
		 */
		ses.co2_discard = false;
		ses.co2_want_now = ses.co2_want_now || interval_s != 0;
		LOG_DBG("CO2 warm-up shot discarded (%u ppm)", w[0]);
		return;
	}
	s->co2_ppm = w[0];
	s->co2_uptime_ms = now;
	s->valid |= AQM_MEAS_F_CO2_VALID | AQM_MEAS_F_CO2_NEW;
}

static void battery_step(struct aqm_sample *s, int64_t now)
{
	uint16_t vcell, soc;
	int err;

	if (now < ses.batt_next || !sensor_due(S_MAX17048, now)) {
		return;
	}
	ses.batt_next = now + BATT_PERIOD_MS;

	err = max17048_read_reg(ses.gen, MAX17048_REG_VCELL, &vcell);
	if (err == 0) {
		err = max17048_read_reg(ses.gen, MAX17048_REG_SOC, &soc);
	}
	sensor_result(S_MAX17048, err, now);
	if (err == 0) {
		s->batt_mv = max17048_mv(vcell);
		s->batt_pct = max17048_pct(soc);
		if (s->batt_mv >= BATT_MIN_MV) {
			s->valid |= AQM_MEAS_F_BATT_VALID;
		} else {
			s->valid &= ~AQM_MEAS_F_BATT_VALID;
		}
	} else if (err != -ENODEV) {
		s->valid &= ~AQM_MEAS_F_BATT_VALID;
	}
}

static void tick(struct aqm_sample *s)
{
	int64_t now = k_uptime_get();
	int err;

	s->valid &= ~(AQM_MEAS_F_TRH_VALID | AQM_MEAS_F_VOC_RAW_VALID |
		      AQM_MEAS_F_VOC_INDEX_VALID | AQM_MEAS_F_CO2_NEW);

	if (sensor_due(S_SHT4X, now)) {
		int16_t t = 0;
		uint16_t rh = 0;

		err = sht4x_measure(ses.gen, &t, &rh);
		sensor_result(S_SHT4X, err, now);
		if (err == 0) {
			s->temp_centi = t;
			s->rh_centi = rh;
			s->valid |= AQM_MEAS_F_TRH_VALID;
		}
	}

	if (sensor_due(S_SGP40, now) && alive(ses.gen)) {
		bool trh = s->valid & AQM_MEAS_F_TRH_VALID;
		uint16_t sraw;

		/* without T/RH, Sensirion's defaults: 25 degC, 50 %RH */
		err = sgp40_measure(ses.gen, trh ? s->temp_centi : 2500, trh ? s->rh_centi : 5000,
				    &sraw);
		sensor_result(S_SGP40, err, now);
		if (err == 0) {
			int32_t index;

			GasIndexAlgorithm_process(&ses.voc, sraw, &index);
			s->voc_raw = sraw;
			s->voc_index = (uint16_t)index;
			s->valid |= AQM_MEAS_F_VOC_RAW_VALID;
			if (index > 0) {
				s->valid |= AQM_MEAS_F_VOC_INDEX_VALID;
			}
		}
	}

	if (alive(ses.gen)) {
		co2_step(s, k_uptime_get());
	}
	if (alive(ses.gen)) {
		battery_step(s, k_uptime_get());
	}
}

static void publish(struct aqm_sample *s)
{
	s->seq = ++seq;
	s->uptime_ms = k_uptime_get();
	s->sensors_ok = ses.ok;

	k_spinlock_key_t key = k_spin_lock(&latest_lock);

	latest = *s;
	have_latest = true;
	k_spin_unlock(&latest_lock, key);

	sensors_listener_t cb = listener;

	if (cb) {
		cb(s);
	}
}

static void run_session(uint32_t gen)
{
	struct aqm_sample s = {0};

	memset(&ses, 0, sizeof(ses));
	ses.gen = gen;
	ses.co2_discard = true;
	ses.co2_last_start = INT64_MIN / 2;
	GasIndexAlgorithm_init(&ses.voc, GasIndexAlgorithm_ALGORITHM_TYPE_VOC);
	LOG_INF("sampling started");

	int64_t next = k_uptime_get();

	while (alive(gen)) {
		tick(&s);
		if (!alive(gen)) {
			break;
		}
		publish(&s);

		next += SAMPLE_PERIOD_MS;
		int64_t now = k_uptime_get();

		if (next < now) {
			next = now; /* overran (sensor errors): don't try to catch up */
		}
		k_sleep(K_TIMEOUT_ABS_MS(next));
	}
	LOG_INF("sampling stopped");
}

static void sampler_thread(void *p1, void *p2, void *p3)
{
	ARG_UNUSED(p1);
	ARG_UNUSED(p2);
	ARG_UNUSED(p3);

	for (;;) {
		while (!atomic_get(&rail_on)) {
			k_sem_take(&rail_sem, K_FOREVER);
		}
		run_session((uint32_t)atomic_get(&rail_gen));
	}
}

K_THREAD_DEFINE(aqm_sampler, SAMPLER_STACK_SIZE, sampler_thread, NULL, NULL, NULL,
		SAMPLER_PRIORITY, 0, 0);

/* ---- bus access for pm.c -------------------------------------------------- */

bool sensors_session(uint32_t *session)
{
	k_mutex_lock(&bus_lock, K_FOREVER);
	bool on = atomic_get(&rail_on);

	*session = (uint32_t)atomic_get(&rail_gen);
	k_mutex_unlock(&bus_lock);
	return on;
}

bool sensors_session_alive(uint32_t session)
{
	return alive(session);
}

int sensors_bus_xfer(uint32_t session, const struct i2c_dt_spec *dev, const uint8_t *tx,
		     size_t tx_len, uint8_t *rx, size_t rx_len)
{
	return xfer(session, dev, tx, tx_len, rx, rx_len);
}

/* ---- API ---------------------------------------------------------------- */

bool sensors_get_latest(struct aqm_sample *out)
{
	k_spinlock_key_t key = k_spin_lock(&latest_lock);
	bool ok = have_latest;

	if (ok) {
		*out = latest;
	}
	k_spin_unlock(&latest_lock, key);
	return ok;
}

void sensors_set_listener(sensors_listener_t cb)
{
	listener = cb;
}

void sensors_set_co2_interval(uint16_t seconds)
{
	atomic_set(&co2_interval, seconds);
}

uint16_t sensors_get_co2_interval(void)
{
	return (uint16_t)atomic_get(&co2_interval);
}

void sensors_co2_now(void)
{
	atomic_set(&co2_now_req, 1);
}

uint16_t sensors_i2c_errors(void)
{
	return (uint16_t)atomic_get(&i2c_errors);
}
