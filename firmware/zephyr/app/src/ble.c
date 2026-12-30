/*
 * AQM Bluetooth LE (see ble.h; byte layouts in aqm_ble_protocol.h)
 *
 * Threads: the GATT callbacks and connection callbacks run in the Bluetooth
 * host's threads, advertising is managed from the system work queue, and
 * notifications go out from the aqm_ble_tx work queue, kicked by the sampler
 * thread (sensors.c) through on_sample() after every sample.
 */

#include <stdio.h>
#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/byteorder.h>
#include <zephyr/logging/log.h>
#include <zephyr/bluetooth/bluetooth.h>
#include <zephyr/bluetooth/conn.h>
#include <zephyr/bluetooth/gatt.h>
#include <zephyr/bluetooth/uuid.h>
#include <zephyr/bluetooth/hci.h>
#include <zephyr/bluetooth/services/bas.h>

#include "aqm.h"
#include "aqm_ble_protocol.h"
#include "ble.h"
#include "pm.h"
#include "pm_proto.h"
#include "sensors.h"

LOG_MODULE_REGISTER(aqm_ble, LOG_LEVEL_INF);

#define ADV_FAST_MS        30000 /* 100-150 ms interval for the first 30 s */
#define SHUTDOWN_WAIT_MS   300

enum adv_mode { ADV_OFF, ADV_FAST, ADV_SLOW };

static atomic_t bt_ready;
static atomic_t want_active;
static atomic_t adv_mode;           /* enum adv_mode */
static atomic_t fast_until_ms;      /* k_uptime_get_32() based */
static atomic_t notify_on;
static atomic_t notify_restart;     /* CCC just enabled: send the next sample at once */
static atomic_t meas_interval_s = ATOMIC_INIT(AQM_CFG_MEAS_INTERVAL_DEF);

static K_MUTEX_DEFINE(conn_lock);
static struct bt_conn *cur_conn;    /* referenced while connected */
static K_SEM_DEFINE(disconnected_sem, 0, 1);

static char dev_name[CONFIG_BT_DEVICE_NAME_MAX + 1] = CONFIG_BT_DEVICE_NAME;

/* Unix time = uptime + offset, once a client has set it (control point) */
static struct k_spinlock time_lock;
static bool time_synced;
static int64_t unix_offset_ms;

static void adv_work_handler(struct k_work *work);
static K_WORK_DELAYABLE_DEFINE(adv_work, adv_work_handler);

/* ---- helpers ------------------------------------------------------------ */

static uint32_t timestamp_s(int64_t uptime_ms, bool *synced)
{
	k_spinlock_key_t key = k_spin_lock(&time_lock);
	bool s = time_synced;
	int64_t off = unix_offset_ms;

	k_spin_unlock(&time_lock, key);
	*synced = s;
	return (uint32_t)((uptime_ms + (s ? off : 0)) / 1000);
}

static bool is_time_synced(void)
{
	bool s;

	(void)timestamp_s(0, &s);
	return s;
}

static void pack_meas(uint8_t out[AQM_MEAS_LEN], const struct aqm_sample *s, bool have,
		      bool co2_new)
{
	uint8_t flags = 0;
	bool synced;

	memset(out, 0, AQM_MEAS_LEN);
	out[0] = AQM_PROTO_VERSION;
	sys_put_le32(timestamp_s(have ? s->uptime_ms : k_uptime_get(), &synced), &out[4]);
	if (have) {
		flags = s->valid & (AQM_MEAS_F_TRH_VALID | AQM_MEAS_F_VOC_RAW_VALID |
				    AQM_MEAS_F_VOC_INDEX_VALID | AQM_MEAS_F_CO2_VALID |
				    AQM_MEAS_F_BATT_VALID);
		if (co2_new && (s->valid & AQM_MEAS_F_CO2_VALID)) {
			flags |= AQM_MEAS_F_CO2_NEW;
		}
		sys_put_le16((uint16_t)s->seq, &out[2]);
		sys_put_le16((uint16_t)s->temp_centi, &out[8]);
		sys_put_le16(s->rh_centi, &out[10]);
		sys_put_le16(s->voc_index, &out[12]);
		sys_put_le16(s->voc_raw, &out[14]);
		sys_put_le16(s->co2_ppm, &out[16]);
		sys_put_le16(s->batt_mv, &out[18]);
	}
	if (synced) {
		flags |= AQM_MEAS_F_TIME_SYNCED;
	}
	if (aqm_vbus_present()) {
		flags |= AQM_MEAS_F_USB_POWER;
	}
	out[1] = flags;
}

#if defined(CONFIG_AQM_BMV080)
static void pack_pm(uint8_t out[AQM_PM_LEN], bool is_new)
{
	struct aqm_pm pm;
	k_spinlock_key_t key = k_spin_lock(&time_lock);
	bool synced = time_synced;
	int64_t off = unix_offset_ms;

	k_spin_unlock(&time_lock, key);
	pm_get(&pm);
	pm_pack(out, &pm, pm_get_interval(), is_new, k_uptime_get(), synced, off);
}
#endif

static void pack_status(uint8_t out[AQM_STATUS_LEN])
{
	struct aqm_sample s;
	bool have = sensors_get_latest(&s);
	int64_t now = k_uptime_get();
	uint8_t flags = 0;
	uint16_t co2_age = 0xFFFF;

	if (aqm_vbus_present()) {
		flags |= AQM_STATUS_F_USB_POWER;
	}
	if (is_time_synced()) {
		flags |= AQM_STATUS_F_TIME_SYNCED;
	}
	if (sensors_powered()) {
		flags |= AQM_STATUS_F_RAIL_ON;
	}
	if (have && (s.valid & AQM_MEAS_F_CO2_VALID)) {
		int64_t age = (now - s.co2_uptime_ms) / 1000;

		co2_age = age > 0xFFFE ? 0xFFFE : (uint16_t)age;
	}

	out[0] = AQM_PROTO_VERSION;
	out[1] = have ? s.sensors_ok : 0;
	if (IS_ENABLED(CONFIG_AQM_BMV080) && pm_sensor_ok()) {
		out[1] |= AQM_SENSOR_BMV080;
	}
	out[2] = (have && (s.valid & AQM_MEAS_F_BATT_VALID)) ? s.batt_pct : 0xFF;
	out[3] = flags;
	sys_put_le32((uint32_t)(now / 1000), &out[4]);
	sys_put_le32(aqm_reset_reason(), &out[8]);
	sys_put_le16(sensors_i2c_errors(), &out[12]);
	sys_put_le16(co2_age, &out[14]);
}

/* With the BMV080: Config v2, which adds the particle interval */
#define CFG_LEN     (IS_ENABLED(CONFIG_AQM_BMV080) ? AQM_CFG_LEN_V2 : AQM_CFG_LEN)
#define CFG_VERSION (IS_ENABLED(CONFIG_AQM_BMV080) ? AQM_CFG_VERSION_2 : AQM_PROTO_VERSION)

static void pack_cfg(uint8_t out[CFG_LEN])
{
	out[0] = CFG_VERSION;
	out[1] = 0;
	sys_put_le16((uint16_t)atomic_get(&meas_interval_s), &out[2]);
	sys_put_le16(sensors_get_co2_interval(), &out[4]);
	if (IS_ENABLED(CONFIG_AQM_BMV080)) {
		sys_put_le16(pm_get_interval(), &out[6]);
	}
}

/* ---- GATT ---------------------------------------------------------------- */

static struct bt_uuid_128 svc_uuid = BT_UUID_INIT_128(AQM_UUID_SVC_VAL);
static struct bt_uuid_128 meas_uuid = BT_UUID_INIT_128(AQM_UUID_MEAS_VAL);
static struct bt_uuid_128 status_uuid = BT_UUID_INIT_128(AQM_UUID_STATUS_VAL);
static struct bt_uuid_128 cfg_uuid = BT_UUID_INIT_128(AQM_UUID_CONFIG_VAL);
static struct bt_uuid_128 ctrl_uuid = BT_UUID_INIT_128(AQM_UUID_CONTROL_VAL);

static ssize_t read_meas(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
			 uint16_t len, uint16_t offset)
{
	struct aqm_sample s;
	uint8_t pkt[AQM_MEAS_LEN];
	bool have = sensors_get_latest(&s);

	pack_meas(pkt, &s, have, have && (s.valid & AQM_MEAS_F_CO2_NEW));
	return bt_gatt_attr_read(conn, attr, buf, len, offset, pkt, sizeof(pkt));
}

static void meas_ccc_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	bool on = value == BT_GATT_CCC_NOTIFY;

	atomic_set(&notify_on, on);
	if (on) {
		atomic_set(&notify_restart, 1);
	}
	LOG_INF("measurement notifications %s", on ? "on" : "off");
}

static ssize_t read_status(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
			   uint16_t len, uint16_t offset)
{
	uint8_t pkt[AQM_STATUS_LEN];

	pack_status(pkt);
	return bt_gatt_attr_read(conn, attr, buf, len, offset, pkt, sizeof(pkt));
}

static ssize_t read_cfg(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
			uint16_t len, uint16_t offset)
{
	uint8_t pkt[CFG_LEN];

	pack_cfg(pkt);
	return bt_gatt_attr_read(conn, attr, buf, len, offset, pkt, sizeof(pkt));
}

static ssize_t write_cfg(struct bt_conn *conn, const struct bt_gatt_attr *attr, const void *buf,
			 uint16_t len, uint16_t offset, uint8_t flags)
{
	ARG_UNUSED(conn);
	ARG_UNUSED(attr);
	ARG_UNUSED(flags);
	const uint8_t *p = buf;

	if (offset != 0) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_OFFSET);
	}
	/* v1 writes stay welcome: they leave the particle interval alone */
	bool v2 = IS_ENABLED(CONFIG_AQM_BMV080) && len == AQM_CFG_LEN_V2;

	if (len != AQM_CFG_LEN && !v2) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
	}

	uint16_t meas = sys_get_le16(&p[2]);
	uint16_t co2 = sys_get_le16(&p[4]);
	uint16_t pm = v2 ? sys_get_le16(&p[6]) : 0;

	if (p[0] != (v2 ? AQM_CFG_VERSION_2 : AQM_PROTO_VERSION) ||
	    (v2 && !pm_interval_valid(pm)) ||
	    meas < AQM_CFG_MEAS_INTERVAL_MIN || meas > AQM_CFG_MEAS_INTERVAL_MAX ||
	    (co2 != 0 && (co2 < AQM_CFG_CO2_INTERVAL_MIN || co2 > AQM_CFG_CO2_INTERVAL_MAX))) {
		return BT_GATT_ERR(BT_ATT_ERR_VALUE_NOT_ALLOWED);
	}
	atomic_set(&meas_interval_s, meas);
	sensors_set_co2_interval(co2);
	LOG_INF("config: measurement every %u s, CO2 every %u s%s", meas, co2,
		co2 ? "" : " (off)");
	if (v2) {
		pm_set_interval(pm);
		LOG_INF("config: particles every %u s%s", pm, pm ? "" : " (off)");
	}
	return len;
}

static ssize_t write_ctrl(struct bt_conn *conn, const struct bt_gatt_attr *attr, const void *buf,
			  uint16_t len, uint16_t offset, uint8_t flags)
{
	ARG_UNUSED(conn);
	ARG_UNUSED(attr);
	ARG_UNUSED(flags);
	const uint8_t *p = buf;

	if (offset != 0) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_OFFSET);
	}
	if (len < 1) {
		return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
	}

	switch (p[0]) {
	case AQM_CP_SET_TIME: {
		if (len != 5) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		uint32_t unix_s = sys_get_le32(&p[1]);
		k_spinlock_key_t key = k_spin_lock(&time_lock);

		unix_offset_ms = (int64_t)unix_s * 1000 - k_uptime_get();
		time_synced = true;
		k_spin_unlock(&time_lock, key);
		LOG_INF("time set: %u", unix_s);
		break;
	}
	case AQM_CP_CO2_NOW:
		if (len != 1) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		sensors_co2_now();
		LOG_INF("CO2 measurement requested");
		break;
#if defined(CONFIG_AQM_BMV080)
	case AQM_CP_PM_NOW:
		if (len != 1) {
			return BT_GATT_ERR(BT_ATT_ERR_INVALID_ATTRIBUTE_LEN);
		}
		pm_now();
		LOG_INF("particle measurement requested");
		break;
#endif
	default:
		return BT_GATT_ERR(AQM_ATT_ERR_UNKNOWN_OPCODE);
	}
	return len;
}

#if defined(CONFIG_AQM_BMV080)
static struct bt_uuid_128 pm_uuid = BT_UUID_INIT_128(AQM_UUID_PM_VAL);
static atomic_t pm_notify_on;

static ssize_t read_pm(struct bt_conn *conn, const struct bt_gatt_attr *attr, void *buf,
		       uint16_t len, uint16_t offset)
{
	uint8_t pkt[AQM_PM_LEN];

	pack_pm(pkt, false);
	return bt_gatt_attr_read(conn, attr, buf, len, offset, pkt, sizeof(pkt));
}

static void pm_ccc_changed(const struct bt_gatt_attr *attr, uint16_t value)
{
	ARG_UNUSED(attr);
	atomic_set(&pm_notify_on, value == BT_GATT_CCC_NOTIFY);
	LOG_INF("particle notifications %s", value == BT_GATT_CCC_NOTIFY ? "on" : "off");
}

/* Last in the service, so the older characteristics keep their handles */
#define PM_CHARACTERISTIC                                                                          \
	BT_GATT_CHARACTERISTIC(&pm_uuid.uuid, BT_GATT_CHRC_READ | BT_GATT_CHRC_NOTIFY,             \
			       BT_GATT_PERM_READ, read_pm, NULL, NULL),                            \
	BT_GATT_CCC(pm_ccc_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),                       \
	BT_GATT_CUD("Particles", BT_GATT_PERM_READ),
#else
#define PM_CHARACTERISTIC
#endif

/* Attribute order matters: MEAS_VALUE_ATTR is the measurement value */
BT_GATT_SERVICE_DEFINE(aqm_svc,
	BT_GATT_PRIMARY_SERVICE(&svc_uuid),
	BT_GATT_CHARACTERISTIC(&meas_uuid.uuid, BT_GATT_CHRC_READ | BT_GATT_CHRC_NOTIFY,
			       BT_GATT_PERM_READ, read_meas, NULL, NULL),
	BT_GATT_CCC(meas_ccc_changed, BT_GATT_PERM_READ | BT_GATT_PERM_WRITE),
	BT_GATT_CUD("Measurement", BT_GATT_PERM_READ),
	BT_GATT_CHARACTERISTIC(&status_uuid.uuid, BT_GATT_CHRC_READ, BT_GATT_PERM_READ,
			       read_status, NULL, NULL),
	BT_GATT_CUD("Status", BT_GATT_PERM_READ),
	BT_GATT_CHARACTERISTIC(&cfg_uuid.uuid, BT_GATT_CHRC_READ | BT_GATT_CHRC_WRITE,
			       BT_GATT_PERM_READ | BT_GATT_PERM_WRITE, read_cfg, write_cfg, NULL),
	BT_GATT_CUD("Config", BT_GATT_PERM_READ),
	BT_GATT_CHARACTERISTIC(&ctrl_uuid.uuid, BT_GATT_CHRC_WRITE, BT_GATT_PERM_WRITE,
			       NULL, write_ctrl, NULL),
	BT_GATT_CUD("Control point", BT_GATT_PERM_READ),
	PM_CHARACTERISTIC
);
#define MEAS_VALUE_ATTR (&aqm_svc.attrs[2])

/* Notifications go out from a small work queue of their own, so a slow or
 * stalled link can never hold up the sampler (the VOC algorithm needs its
 * samples exactly 1 s apart) or the system work queue (advertising).
 */
#define TX_WQ_STACK_SIZE (IS_ENABLED(CONFIG_FPU) ? 1536 : 1024) /* bigger frames with FPU */
#define TX_WQ_PRIORITY   K_PRIO_PREEMPT(6)
K_THREAD_STACK_DEFINE(tx_wq_stack, TX_WQ_STACK_SIZE);
static struct k_work_q tx_wq;

static void tx_work_handler(struct k_work *work)
{
	static int64_t last_notify_ms;
	static int64_t last_notified_co2_ms = -1;
	static int last_bas = -1;
	struct aqm_sample s;

	ARG_UNUSED(work);
	if (!sensors_get_latest(&s)) {
		return;
	}
	if ((s.valid & AQM_MEAS_F_BATT_VALID) && s.batt_pct != last_bas) {
		(void)bt_bas_set_battery_level(s.batt_pct);
		last_bas = s.batt_pct;
	}
	if (!atomic_get(&notify_on)) {
		return;
	}
	if (atomic_clear(&notify_restart)) {
		last_notify_ms = 0;
		last_notified_co2_ms = -1;
	}

	int64_t period_ms = (int64_t)atomic_get(&meas_interval_s) * 1000;

	/* -500 ms: samples are 1 s apart, so "1 s" must not become 2 */
	if (last_notify_ms != 0 && s.uptime_ms - last_notify_ms < period_ms - 500) {
		return;
	}

	bool co2_new = (s.valid & AQM_MEAS_F_CO2_VALID) &&
		       s.co2_uptime_ms != last_notified_co2_ms;
	uint8_t pkt[AQM_MEAS_LEN];

	pack_meas(pkt, &s, true, co2_new);
	int err = bt_gatt_notify(NULL, MEAS_VALUE_ATTR, pkt, sizeof(pkt));

	if (err == 0) {
		last_notify_ms = s.uptime_ms;
		if (co2_new) {
			last_notified_co2_ms = s.co2_uptime_ms;
		}
	} else {
		LOG_DBG("notify failed (%d)", err);
	}
}

static K_WORK_DEFINE(tx_work, tx_work_handler);

#if defined(CONFIG_AQM_BMV080)
static void pm_tx_handler(struct k_work *work)
{
	uint8_t pkt[AQM_PM_LEN];

	ARG_UNUSED(work);
	if (!atomic_get(&pm_notify_on)) {
		return;
	}
	pack_pm(pkt, true);
	int err = bt_gatt_notify_uuid(NULL, &pm_uuid.uuid, aqm_svc.attrs, pkt, sizeof(pkt));

	if (err) {
		LOG_DBG("particle notify failed (%d)", err);
	}
}

static K_WORK_DEFINE(pm_tx_work, pm_tx_handler);

/* Particle thread, after every reading: never blocks */
static void on_pm(void)
{
	if (atomic_get(&bt_ready)) {
		(void)k_work_submit_to_queue(&tx_wq, &pm_tx_work);
	}
}
#endif

/* Sampler thread, once per second: never blocks */
static void on_sample(const struct aqm_sample *s)
{
	ARG_UNUSED(s);
	if (atomic_get(&bt_ready)) {
		(void)k_work_submit_to_queue(&tx_wq, &tx_work);
	}
}

/* ---- advertising + connections ----------------------------------------- */

static const struct bt_data ad[] = {
	BT_DATA_BYTES(BT_DATA_FLAGS, (BT_LE_AD_GENERAL | BT_LE_AD_NO_BREDR)),
	BT_DATA_BYTES(BT_DATA_UUID128_ALL, AQM_UUID_SVC_VAL),
};

static struct bt_data sd[] = {
	{.type = BT_DATA_NAME_COMPLETE, .data_len = sizeof(CONFIG_BT_DEVICE_NAME) - 1,
	 .data = (const uint8_t *)dev_name},
};

static bool fast_window_open(void)
{
	return (int32_t)((uint32_t)atomic_get(&fast_until_ms) - k_uptime_get_32()) > 0;
}

static bool is_connected(void)
{
	k_mutex_lock(&conn_lock, K_FOREVER);
	bool c = cur_conn != NULL;

	k_mutex_unlock(&conn_lock);
	return c;
}

static void stop_advertising(void)
{
	if (atomic_set(&adv_mode, ADV_OFF) != ADV_OFF) {
		(void)bt_le_adv_stop();
		LOG_INF("advertising stopped");
	}
}

static void adv_work_handler(struct k_work *work)
{
	ARG_UNUSED(work);

	if (!atomic_get(&bt_ready)) {
		return;
	}

	if (!atomic_get(&want_active)) {
		stop_advertising();
		k_mutex_lock(&conn_lock, K_FOREVER);
		if (cur_conn) {
			(void)bt_conn_disconnect(cur_conn, BT_HCI_ERR_REMOTE_USER_TERM_CONN);
		}
		k_mutex_unlock(&conn_lock);
		return;
	}

	if (is_connected()) {
		return; /* connectable advertising stopped by itself */
	}

	bool fast = fast_window_open();
	enum adv_mode want = fast ? ADV_FAST : ADV_SLOW;

	if (atomic_get(&adv_mode) != want) {
		stop_advertising();

		int err = bt_le_adv_start(
			fast ? BT_LE_ADV_PARAM(BT_LE_ADV_OPT_CONN, BT_GAP_ADV_FAST_INT_MIN_2,
					       BT_GAP_ADV_FAST_INT_MAX_2, NULL)
			     : BT_LE_ADV_PARAM(BT_LE_ADV_OPT_CONN, BT_GAP_ADV_SLOW_INT_MIN,
					       BT_GAP_ADV_SLOW_INT_MAX, NULL),
			ad, ARRAY_SIZE(ad), sd, ARRAY_SIZE(sd));

		if (err) {
			LOG_WRN("advertising failed (%d), retrying", err);
			k_work_reschedule(&adv_work, K_SECONDS(1));
			return;
		}
		atomic_set(&adv_mode, want);
		LOG_INF("advertising as %s (%s)", dev_name, fast ? "fast" : "every 1 s");
	}
	if (fast) {
		uint32_t left = (uint32_t)atomic_get(&fast_until_ms) - k_uptime_get_32();

		k_work_reschedule(&adv_work, K_MSEC(left + 1)); /* then switch to slow */
	}
}

static void open_fast_window(void)
{
	atomic_set(&fast_until_ms, (atomic_val_t)(k_uptime_get_32() + ADV_FAST_MS));
}

static void connected(struct bt_conn *conn, uint8_t err)
{
	if (err) {
		LOG_WRN("connection failed (0x%02x)", err);
		atomic_set(&adv_mode, ADV_OFF);
		k_work_reschedule(&adv_work, K_NO_WAIT);
		return;
	}

	char addr[BT_ADDR_LE_STR_LEN];

	bt_addr_le_to_str(bt_conn_get_dst(conn), addr, sizeof(addr));
	k_mutex_lock(&conn_lock, K_FOREVER);
	if (cur_conn == NULL) {
		cur_conn = bt_conn_ref(conn);
	}
	k_mutex_unlock(&conn_lock);
	atomic_set(&adv_mode, ADV_OFF); /* the advertiser stops on connection */
	k_sem_reset(&disconnected_sem);
	LOG_INF("connected: %s", addr);

	if (!atomic_get(&want_active)) {
		k_work_reschedule(&adv_work, K_NO_WAIT); /* turned off meanwhile: drop it */
	}
}

static void disconnected(struct bt_conn *conn, uint8_t reason)
{
	LOG_INF("disconnected (reason 0x%02x)", reason);
	k_mutex_lock(&conn_lock, K_FOREVER);
	if (cur_conn == conn) {
		bt_conn_unref(cur_conn);
		cur_conn = NULL;
	}
	k_mutex_unlock(&conn_lock);
	atomic_set(&notify_on, 0);
#if defined(CONFIG_AQM_BMV080)
	atomic_set(&pm_notify_on, 0);
#endif
	open_fast_window(); /* fast advertising again, so the phone reconnects quickly */
	k_sem_give(&disconnected_sem);
}

/* A connection object is free again: after a disconnect, but also every time
 * a connectable advertiser is stopped (e.g. fast -> slow). Only restart.
 */
static void recycled(void)
{
	k_work_reschedule(&adv_work, K_NO_WAIT);
}

static void le_param_updated(struct bt_conn *conn, uint16_t interval, uint16_t latency,
			     uint16_t timeout)
{
	ARG_UNUSED(conn);
	LOG_INF("connection: interval %u.%02u ms, latency %u, timeout %u ms",
		interval * 125 / 100, (interval * 125) % 100, latency, timeout * 10);
}

BT_CONN_CB_DEFINE(aqm_conn_cb) = {
	.connected = connected,
	.disconnected = disconnected,
	.recycled = recycled,
	.le_param_updated = le_param_updated,
};

static void mtu_updated(struct bt_conn *conn, uint16_t tx, uint16_t rx)
{
	ARG_UNUSED(conn);
	LOG_INF("ATT MTU %u/%u", tx, rx);
}

static struct bt_gatt_cb gatt_cb = {
	.att_mtu_updated = mtu_updated,
};

static void bt_ready_cb(int err)
{
	if (err) {
		LOG_ERR("Bluetooth init failed (%d)", err);
		return;
	}

	bt_addr_le_t addrs[CONFIG_BT_ID_MAX];
	size_t count = ARRAY_SIZE(addrs);

	bt_id_get(addrs, &count);
	if (count > 0) {
		/* the last 4 hex digits of the address, as nRF Connect shows it */
		snprintf(dev_name, sizeof(dev_name), "%s-%02X%02X", CONFIG_BT_DEVICE_NAME,
			 addrs[0].a.val[1], addrs[0].a.val[0]);
	}
	(void)bt_set_name(dev_name);
	sd[0].data_len = (uint8_t)strlen(dev_name);

	/* Zephyr's BAS starts at 100 %; nothing is known yet */
	(void)bt_bas_set_battery_level(0);

	atomic_set(&bt_ready, 1);
	LOG_INF("Bluetooth ready: %s", dev_name);
	k_work_reschedule(&adv_work, K_NO_WAIT);
}

/* ---- API ---------------------------------------------------------------- */

void ble_init(void)
{
	k_work_queue_start(&tx_wq, tx_wq_stack, K_THREAD_STACK_SIZEOF(tx_wq_stack),
			   TX_WQ_PRIORITY, &(struct k_work_queue_config){.name = "aqm_ble_tx"});
	bt_gatt_cb_register(&gatt_cb);
	sensors_set_listener(on_sample);
#if defined(CONFIG_AQM_BMV080)
	pm_set_listener(on_pm);
#endif

	int err = bt_enable(bt_ready_cb);

	if (err) {
		LOG_ERR("bt_enable failed (%d)", err);
	}
}

void ble_set_active(bool active)
{
	atomic_set(&want_active, active);
	if (active) {
		open_fast_window();
	}
	k_work_reschedule(&adv_work, K_NO_WAIT);
}

void ble_shutdown(void)
{
	struct k_work_sync sync;

	atomic_set(&want_active, 0);
	(void)k_work_cancel_delayable_sync(&adv_work, &sync);
	if (!atomic_get(&bt_ready)) {
		return;
	}
	stop_advertising();

	k_mutex_lock(&conn_lock, K_FOREVER);
	bool was_connected = cur_conn != NULL;

	if (was_connected) {
		k_sem_reset(&disconnected_sem);
		(void)bt_conn_disconnect(cur_conn, BT_HCI_ERR_REMOTE_USER_TERM_CONN);
	}
	k_mutex_unlock(&conn_lock);

	if (was_connected) {
		(void)k_sem_take(&disconnected_sem, K_MSEC(SHUTDOWN_WAIT_MS));
	}
}

void ble_set_meas_interval(uint16_t seconds)
{
	atomic_set(&meas_interval_s, seconds);
}

uint16_t ble_get_meas_interval(void)
{
	return (uint16_t)atomic_get(&meas_interval_s);
}

void ble_print_status(const struct shell *sh)
{
	static const char *const modes[] = {"off", "fast (100 ms)", "slow (1 s)"};

	if (!atomic_get(&bt_ready)) {
		shell_print(sh, "bluetooth:    not ready");
		return;
	}

	bt_addr_le_t addrs[CONFIG_BT_ID_MAX];
	size_t count = ARRAY_SIZE(addrs);
	char addr[BT_ADDR_LE_STR_LEN] = "?";

	bt_id_get(addrs, &count);
	if (count > 0) {
		bt_addr_le_to_str(&addrs[0], addr, sizeof(addr));
	}
	shell_print(sh, "bluetooth:    %s  %s", dev_name, addr);
	shell_print(sh, "advertising:  %s", modes[atomic_get(&adv_mode)]);

	k_mutex_lock(&conn_lock, K_FOREVER);
	if (cur_conn) {
		bt_addr_le_to_str(bt_conn_get_dst(cur_conn), addr, sizeof(addr));
		shell_print(sh, "connected:    %s, notifications %s", addr,
			    atomic_get(&notify_on) ? "on" : "off");
	} else {
		shell_print(sh, "connected:    no");
	}
	k_mutex_unlock(&conn_lock);
	shell_print(sh, "time synced:  %s", is_time_synced() ? "yes" : "no");
}
