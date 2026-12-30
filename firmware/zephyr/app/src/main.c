/*
 * AQM - soft power switch + USB shell + sensor sampling + Bluetooth LE
 *
 *   ON      : blue LED on, sensors sampled every second,
 *             BLE advertising / connected (protocol: aqm_ble_protocol.h)
 *   ON      -> hold POWER_SW >= 1 s (LED goes out) and release -> off
 *   off     =  System OFF on battery; STANDBY while USB power is present
 *              (LED off, sensors + BLE off, USB shell still available)
 *   STANDBY -> USB unplugged                                -> System OFF
 *   off     -> hold 1 s -> ON. Bumps and USB plug-in don't turn it on.
 *   any     -> keep holding to 5 s                          -> UF2 bootloader
 *   any fatal error (fault, assert, stack overflow)         -> UF2 bootloader
 *
 * USB shell (any serial terminal on the AQM COM port):
 *   dfu            reboot into the UF2 bootloader (ADM840BOOT drive)
 *   aqm status     state, USB power, sensors, BLE, reset reason, firmware
 *   aqm read       latest sample: T, RH, VOC index, CO2, battery
 *   aqm config [meas_s co2_s [pm_s]]  show / set the BLE notify, CO2 and
 *                  particle periods
 *   aqm pm [now]   BMV080 details / start a particle reading now
 *   aqm ble        Bluetooth name, address, advertising, connection
 *   aqm battery    MAX17048: battery voltage and state of charge
 *   aqm pph on|off sensor rail + I2C pins (on automatically while ON)
 *   aqm off        same as the 1 s hold + release
 *   i2c scan i2c@40003000   Zephyr's I2C shell (only with the rail on)
 *   kernel ...     Zephyr's built-in kernel commands (threads, stacks, ...)
 *
 * System OFF wakes with a reset (bootloader, then this app) and RESETREAS
 * says why. STANDBY exists because a USB cable's VBUS is itself a wake
 * source; staying in System ON while it is present avoids wake loops and
 * keeps the shell reachable while charging.
 *
 * The 5 s hold and the fatal-error handler are the only ways back to the
 * ADM840BOOT drive without an SWD probe. Keep both in any firmware built
 * from this.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <zephyr/kernel.h>
#include <zephyr/drivers/gpio.h>
#include <zephyr/sys/poweroff.h>
#include <zephyr/fatal.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/shell/shell.h>
#include <zephyr/logging/log.h>
#include <zephyr/logging/log_ctrl.h>
#include <hal/nrf_power.h>
#include <app_version.h>

#include "aqm.h"
#include "aqm_ble_protocol.h"
#include "ble.h"
#include "pm.h"
#include "pm_proto.h"
#include "sensors.h"

LOG_MODULE_REGISTER(aqm, LOG_LEVEL_INF);

#define POWER_HOLD_MS       1000  /* hold to turn on / arm turn-off */
#define BOOTLOADER_HOLD_MS  5000  /* hold to reboot into the UF2 drive */
#define DEBOUNCE_MS         20
#define SETTLE_MS           20    /* C28 100 nF charging via ~13k pull-up */
#define RELEASE_CLEAN_MS    50    /* clean release needed before System OFF */
#define VBUS_POLL_MS        500   /* in STANDBY: watch for USB unplug */

/* Adafruit nRF52 bootloader: GPREGRET value that starts UF2 (drive) mode */
#define DFU_MAGIC_UF2_RESET 0x57

static const struct gpio_dt_spec led = GPIO_DT_SPEC_GET(DT_ALIAS(led0), gpios);
static const struct gpio_dt_spec btn = GPIO_DT_SPEC_GET(DT_ALIAS(sw0), gpios);

static struct gpio_callback btn_cb;

/* Work the main thread does for the others, because it can block */
#define EVT_POWER_OFF BIT(0) /* go to System OFF (if still on battery) */
#define EVT_SENSORS   BIT(1) /* sensors + BLE should follow the ON/STANDBY state */
static K_EVENT_DEFINE(main_evt);

/* The button runs on its own work queue, not the system one: drivers that
 * block the system work queue (the LFRC calibration's temperature read,
 * USB, later sensor or BLE work) must never be able to disable the 5 s
 * escape.
 */
#define BTN_WQ_STACK_SIZE 1536
#define BTN_WQ_PRIORITY   K_PRIO_COOP(2)
K_THREAD_STACK_DEFINE(btn_wq_stack, BTN_WQ_STACK_SIZE);
static struct k_work_q btn_wq;

enum aqm_state { ST_ON, ST_STANDBY };
static atomic_t state = ATOMIC_INIT(ST_ON);

/* Button state, owned by btn_wq (debounce + hold handlers) */
static bool pressed;          /* debounced level */
static bool wait_for_release; /* this hold must not arm power-off */
static int64_t press_start_ms;
static atomic_t armed;        /* held >= 1 s: release turns off */
static uint32_t boot_resetreas;

static bool vbus_present(void)
{
	return aqm_vbus_present();
}

uint32_t aqm_reset_reason(void)
{
	return boot_resetreas;
}

/* ---- bootloader escape ------------------------------------------------- */

static FUNC_NORETURN void enter_uf2_bootloader(void)
{
	(void)irq_lock();
	gpio_pin_set_dt(&led, 0);
	nrf_power_gpregret_set(NRF_POWER, 0, DFU_MAGIC_UF2_RESET);
	/* Not sys_reboot(): on this Zephyr version it ignores its argument,
	 * and we want nothing else between the GPREGRET write and the reset.
	 */
	NVIC_SystemReset();
	CODE_UNREACHABLE;
}

/* Replaces Zephyr's default (log + halt): a crash brings the drive back. */
void k_sys_fatal_error_handler(unsigned int reason, const struct arch_esf *esf)
{
	ARG_UNUSED(reason);
	ARG_UNUSED(esf);
	enter_uf2_bootloader();
}

/* ---- timers ------------------------------------------------------------ */

static void vbus_poll_handler(struct k_timer *timer)
{
	ARG_UNUSED(timer);
	if (atomic_get(&state) == ST_STANDBY && !vbus_present()) {
		k_event_post(&main_evt, EVT_POWER_OFF); /* unplugged -> System OFF */
	}
}

static K_TIMER_DEFINE(vbus_poll_timer, vbus_poll_handler, NULL);

/* ---- states ------------------------------------------------------------ */

static void enter_on(void)
{
	k_timer_stop(&vbus_poll_timer);
	atomic_set(&armed, 0);
	atomic_set(&state, ST_ON);
	gpio_pin_set_dt(&led, 1); /* on = ON */
	k_event_post(&main_evt, EVT_SENSORS);
	LOG_INF("on");
}

static void enter_standby(void)
{
	atomic_set(&armed, 0);
	atomic_set(&state, ST_STANDBY);
	gpio_pin_set_dt(&led, 0);
	k_timer_start(&vbus_poll_timer, K_MSEC(VBUS_POLL_MS), K_MSEC(VBUS_POLL_MS));
	k_event_post(&main_evt, EVT_SENSORS);
	LOG_INF("standby (USB power present; unplug to power off)");
}

/* "Turn off": System OFF on battery, STANDBY while USB power is present. */
static void request_off(void)
{
	if (vbus_present()) {
		enter_standby();
	} else {
		k_event_post(&main_evt, EVT_POWER_OFF); /* main thread does the blocking part */
	}
}

/* ---- button ------------------------------------------------------------ */

static void hold_handler(struct k_work *work);
static void debounce_handler(struct k_work *work);
static K_WORK_DELAYABLE_DEFINE(hold_work, hold_handler);
static K_WORK_DELAYABLE_DEFINE(debounce_work, debounce_handler);

static bool button_level(void)
{
	return gpio_pin_get_dt(&btn) > 0; /* active-low handled by devicetree */
}

static void hold_handler(struct k_work *work)
{
	ARG_UNUSED(work);

	if (!pressed) {
		return;
	}

	int64_t held = k_uptime_get() - press_start_ms;

	if (held >= BOOTLOADER_HOLD_MS) {
		enter_uf2_bootloader();
	}
	if (held >= POWER_HOLD_MS && !wait_for_release) {
		if (atomic_get(&state) == ST_STANDBY) {
			/* turning on: this same hold must not turn it off again */
			wait_for_release = true;
			enter_on();
		} else if (!atomic_get(&armed)) {
			atomic_set(&armed, 1);
			gpio_pin_set_dt(&led, 0); /* LED out = "let go now to turn off" */
		}
	}

	int64_t next = (held < POWER_HOLD_MS ? POWER_HOLD_MS : BOOTLOADER_HOLD_MS) - held;

	k_work_reschedule_for_queue(&btn_wq, &hold_work, K_MSEC(next));
}

static void debounce_handler(struct k_work *work)
{
	ARG_UNUSED(work);

	bool now = button_level();

	if (now == pressed) {
		return;
	}
	pressed = now;

	if (pressed) {
		press_start_ms = k_uptime_get() - DEBOUNCE_MS;
		k_work_reschedule_for_queue(&btn_wq, &hold_work,
					    K_MSEC(POWER_HOLD_MS - DEBOUNCE_MS));
		return;
	}

	/* released */
	k_work_cancel_delayable(&hold_work);
	if (atomic_get(&armed)) {
		request_off();
	}
	wait_for_release = false;
}

static void button_isr(const struct device *port, struct gpio_callback *cb, uint32_t pins)
{
	ARG_UNUSED(port);
	ARG_UNUSED(cb);
	ARG_UNUSED(pins);
	k_work_reschedule_for_queue(&btn_wq, &debounce_work, K_MSEC(DEBOUNCE_MS));
}

/* ---- sensors + BLE follow the state ------------------------------------ */

/* Main thread only. Sensors first on the way up (so the first BLE reads
 * have data soon), BLE first on the way down.
 */
static void apply_state(void)
{
	bool on = atomic_get(&state) == ST_ON;

	if (on) {
		sensors_set_power(true);
		ble_set_active(true);
	} else {
		ble_set_active(false);
		sensors_set_power(false);
	}
}

/* ---- System OFF -------------------------------------------------------- */

static FUNC_NORETURN void power_off(void)
{
	LOG_INF("System OFF");
	LOG_PANIC(); /* flush logs while USB (if any) is still up */

	k_timer_stop(&vbus_poll_timer);
	gpio_pin_interrupt_configure_dt(&btn, GPIO_INT_DISABLE);
	gpio_remove_callback(btn.port, &btn_cb);
	k_work_cancel_delayable(&debounce_work);
	k_work_cancel_delayable(&hold_work);
	gpio_pin_set_dt(&led, 0);

	ble_shutdown();             /* clean disconnect, if connected (<= 300 ms) */
	sensors_set_power(false);   /* SGP40 heater off; nothing leaks into the sensors */

	/* System OFF wakes at once if the button is already down, so wait for a
	 * clean release. A button held 5 s here still reaches the bootloader.
	 */
	int released_ms = 0;
	int held_ms = 0;

	while (released_ms < RELEASE_CLEAN_MS) {
		k_msleep(1);
		if (button_level()) {
			released_ms = 0;
			if (++held_ms >= BOOTLOADER_HOLD_MS) {
				enter_uf2_bootloader();
			}
		} else {
			released_ms++;
			held_ms = 0;
		}
	}

	/* Level interrupt on nRF = SENSE low on P0.31: the System OFF wake source */
	gpio_pin_interrupt_configure_dt(&btn, GPIO_INT_LEVEL_ACTIVE);
	sys_poweroff();
}

/* Woken from System OFF: only a deliberate 1 s hold turns it on. */
static bool power_on_hold_seen(void)
{
	int released_ms = 0;

	for (int t = 0; t < POWER_HOLD_MS; t++) {
		if (button_level()) {
			released_ms = 0;
		} else if (++released_ms >= DEBOUNCE_MS) {
			return false; /* bump, or a USB plug-in with no press */
		}
		k_msleep(1);
	}
	return true;
}

/* ---- shell ------------------------------------------------------------- */

static int cmd_dfu(const struct shell *sh, size_t argc, char **argv)
{
	ARG_UNUSED(argc);
	ARG_UNUSED(argv);
	shell_print(sh, "Rebooting into the UF2 bootloader (ADM840BOOT drive)...");
	k_msleep(100); /* let the line reach the terminal */
	enter_uf2_bootloader();
	return 0;
}

SHELL_CMD_REGISTER(dfu, NULL, "Reboot into the UF2 bootloader (ADM840BOOT drive)", cmd_dfu);

static const char *const sensor_names[] = {"SHT4x", "SGP40", "SCD41", "MAX17048"};

/* "-12.34" from hundredths */
static void fmt_centi(char *buf, size_t len, int32_t v)
{
	snprintf(buf, len, "%s%d.%02d", v < 0 ? "-" : "", (int)(abs(v) / 100), (int)(abs(v) % 100));
}

static int cmd_status(const struct shell *sh, size_t argc, char **argv)
{
	ARG_UNUSED(argc);
	ARG_UNUSED(argv);
	struct aqm_sample s;
	bool have = sensors_get_latest(&s);

	shell_print(sh, "firmware:     %s (BLE protocol v%d)", APP_VERSION_STRING,
		    AQM_PROTO_VERSION);
	shell_print(sh, "state:        %s",
		    atomic_get(&state) == ST_ON ? "on" : "standby (USB power)");
	shell_print(sh, "USB power:    %s", vbus_present() ? "present" : "absent");
	shell_print(sh, "sensor rail:  %s (PPH_VCC + I2C pins)", sensors_powered() ? "on" : "off");
	for (size_t i = 0; i < ARRAY_SIZE(sensor_names); i++) {
		shell_print(sh, "  %-12s %s", sensor_names[i],
			    !have ? "no data yet" : (s.sensors_ok & BIT(i)) ? "ok" : "error");
	}
	if (IS_ENABLED(CONFIG_AQM_BMV080)) {
		shell_print(sh, "  %-12s %s", "BMV080", pm_sensor_ok() ? "ok" : "error");
	} else {
		shell_print(sh, "  %-12s %s", "BMV080", "not supported by this build");
	}
	shell_print(sh, "I2C errors:   %u", sensors_i2c_errors());
	ble_print_status(sh);
	shell_print(sh, "reset reason: 0x%08x", boot_resetreas);
	shell_print(sh, "REGOUT0:      %u (5 = 3.3 V, 7 = default 1.8 V)",
		    (unsigned int)(NRF_UICR->REGOUT0 & UICR_REGOUT0_VOUT_Msk));
	shell_print(sh, "uptime:       %lld ms", k_uptime_get());
	return 0;
}

#if defined(CONFIG_AQM_BMV080)
static void print_particles(const struct shell *sh)
{
	struct aqm_pm pm;

	pm_get(&pm);
	if (pm.valid) {
		shell_print(sh, "PM1:          %u.%u ug/m3", pm.pm1 / 10, pm.pm1 % 10);
		shell_print(sh, "PM2.5:        %u.%u ug/m3 (%lld s ago, every %u s)%s%s",
			    pm.pm2_5 / 10, pm.pm2_5 % 10,
			    (k_uptime_get() - pm.uptime_ms) / 1000, pm_get_interval(),
			    pm.obstructed ? " OBSTRUCTED" : "",
			    pm.out_of_range ? " OUT OF RANGE" : "");
		shell_print(sh, "PM10:         %u.%u ug/m3", pm.pm10 / 10, pm.pm10 % 10);
	} else {
		shell_print(sh, "particles:    %s",
			    pm.warming_up ? "measuring, first reading takes ~12 s"
			    : !pm_sensor_ok() ? "- (BMV080 error)"
					      : "none (off)");
	}
}

static int cmd_pm(const struct shell *sh, size_t argc, char **argv)
{
	if (argc == 2) {
		if (strcmp(argv[1], "now") != 0) {
			shell_error(sh, "usage: aqm pm [now]");
			return -EINVAL;
		}
		pm_now();
		shell_print(sh, "particle reading requested (~12 s)");
		return 0;
	}
	print_particles(sh);
	pm_print_status(sh);
	return 0;
}
#endif

static int cmd_read(const struct shell *sh, size_t argc, char **argv)
{
	ARG_UNUSED(argc);
	ARG_UNUSED(argv);
	struct aqm_sample s;
	char a[16], b[16];

	if (!sensors_get_latest(&s)) {
		shell_print(sh, "no samples yet (sensors run while the device is on)");
		return 0;
	}
	int64_t now = k_uptime_get();

	shell_print(sh, "sample #%u, %lld ms ago%s", s.seq, now - s.uptime_ms,
		    sensors_powered() ? "" : " (sensors now off)");
	if (s.valid & AQM_MEAS_F_TRH_VALID) {
		fmt_centi(a, sizeof(a), s.temp_centi);
		fmt_centi(b, sizeof(b), s.rh_centi);
		shell_print(sh, "temperature:  %s degC", a);
		shell_print(sh, "humidity:     %s %%RH", b);
	} else {
		shell_print(sh, "temperature:  - (SHT4x error)");
	}
	if (s.valid & AQM_MEAS_F_VOC_RAW_VALID) {
		if (s.valid & AQM_MEAS_F_VOC_INDEX_VALID) {
			shell_print(sh, "VOC index:    %u (raw %u)", s.voc_index, s.voc_raw);
		} else {
			shell_print(sh, "VOC index:    learning, starts ~45 s after power-on (raw %u)",
				    s.voc_raw);
		}
	} else {
		shell_print(sh, "VOC index:    - (SGP40 error)");
	}
	if (s.valid & AQM_MEAS_F_CO2_VALID) {
		shell_print(sh, "CO2:          %u ppm (%lld s ago, every %u s)", s.co2_ppm,
			    (now - s.co2_uptime_ms) / 1000, sensors_get_co2_interval());
	} else {
		shell_print(sh, "CO2:          none yet (first reading ~13 s after power-on)");
	}
	if (s.valid & AQM_MEAS_F_BATT_VALID) {
		shell_print(sh, "battery:      %u.%03u V, %u %%", s.batt_mv / 1000, s.batt_mv % 1000,
			    s.batt_pct);
	} else {
		shell_print(sh, "battery:      none (gauge reads %u mV)", s.batt_mv);
	}
#if defined(CONFIG_AQM_BMV080)
	print_particles(sh);
#endif
	return 0;
}

static int cmd_config(const struct shell *sh, size_t argc, char **argv)
{
	if (argc == 3 || (IS_ENABLED(CONFIG_AQM_BMV080) && argc == 4)) {
		char *end1, *end2, *end3 = "";
		unsigned long meas = strtoul(argv[1], &end1, 10);
		unsigned long co2 = strtoul(argv[2], &end2, 10);
		unsigned long pm = argc == 4 ? strtoul(argv[3], &end3, 10) : 0;

		if (*end1 || *end2 || *end3 ||
		    (IS_ENABLED(CONFIG_AQM_BMV080) && !pm_interval_valid(pm)) || meas < AQM_CFG_MEAS_INTERVAL_MIN ||
		    meas > AQM_CFG_MEAS_INTERVAL_MAX ||
		    (co2 != 0 && (co2 < AQM_CFG_CO2_INTERVAL_MIN || co2 > AQM_CFG_CO2_INTERVAL_MAX))) {
			shell_error(sh, "usage: aqm config <meas_s 1..3600> <co2_s 0|10..3600>"
				" [<pm_s 0|30..3600>, BMV080 builds]");
			return -EINVAL;
		}
		ble_set_meas_interval((uint16_t)meas);
		sensors_set_co2_interval((uint16_t)co2);
		if (IS_ENABLED(CONFIG_AQM_BMV080) && argc == 4) {
			pm_set_interval((uint16_t)pm);
		}
	} else if (argc != 1) {
		shell_error(sh, "usage: aqm config [<meas_s> <co2_s>]");
		return -EINVAL;
	}
	shell_print(sh, "BLE measurement notify: every %u s", ble_get_meas_interval());
	if (sensors_get_co2_interval()) {
		shell_print(sh, "CO2 single shot:        every %u s", sensors_get_co2_interval());
	} else {
		shell_print(sh, "CO2 single shot:        off");
	}
	if (IS_ENABLED(CONFIG_AQM_BMV080)) {
		shell_print(sh, "particles (BMV080):     %s%u s", pm_get_interval() ? "every " : "off, ",
			    pm_get_interval());
	}
	return 0;
}

static int cmd_ble(const struct shell *sh, size_t argc, char **argv)
{
	ARG_UNUSED(argc);
	ARG_UNUSED(argv);
	ble_print_status(sh);
	return 0;
}

static int cmd_pph(const struct shell *sh, size_t argc, char **argv)
{
	ARG_UNUSED(argc);

	if (strcmp(argv[1], "on") == 0) {
		sensors_set_power(true);
	} else if (strcmp(argv[1], "off") == 0) {
		sensors_set_power(false);
	} else {
		shell_error(sh, "usage: aqm pph on|off");
		return -EINVAL;
	}
	shell_print(sh, "sensor rail %s", sensors_powered() ? "on" : "off");
	return 0;
}

static int cmd_battery(const struct shell *sh, size_t argc, char **argv)
{
	ARG_UNUSED(argc);
	ARG_UNUSED(argv);
	struct aqm_sample s;

	if (!sensors_get_latest(&s) || !(s.sensors_ok & AQM_SENSOR_MAX17048)) {
		shell_error(sh, "MAX17048 not read yet (sensors run while the device is on)");
		return -ENODEV;
	}
	shell_print(sh, "battery: %u.%03u V, %u %%%s", s.batt_mv / 1000, s.batt_mv % 1000,
		    s.batt_pct, (s.valid & AQM_MEAS_F_BATT_VALID) ? "" : " (no battery)");
	return 0;
}

static int cmd_off(const struct shell *sh, size_t argc, char **argv)
{
	ARG_UNUSED(argc);
	ARG_UNUSED(argv);
	if (vbus_present()) {
		shell_print(sh, "USB power present: going to standby (unplug to power off)");
	} else {
		shell_print(sh, "Powering off");
	}
	request_off();
	return 0;
}

SHELL_STATIC_SUBCMD_SET_CREATE(aqm_cmds,
	SHELL_CMD(status, NULL, "Firmware, state, USB power, sensors, BLE, reset reason",
		  cmd_status),
	SHELL_CMD(read, NULL, "Latest sample: T, RH, VOC index, CO2, battery", cmd_read),
	SHELL_CMD_ARG(config, NULL, "[<meas_s> <co2_s> [<pm_s>]] BLE notify, CO2 and particle periods",
		      cmd_config, 1, 3),
#if defined(CONFIG_AQM_BMV080)
	SHELL_CMD_ARG(pm, NULL, "[now] BMV080 details / start a particle reading", cmd_pm, 1, 1),
#endif
	SHELL_CMD(ble, NULL, "Bluetooth name, address, advertising, connection", cmd_ble),
	SHELL_CMD(battery, NULL, "MAX17048 battery voltage and state of charge", cmd_battery),
	SHELL_CMD_ARG(pph, NULL, "Sensor rail + I2C pins: on|off", cmd_pph, 2, 0),
	SHELL_CMD(off, NULL, "Turn off (System OFF, or standby while on USB power)", cmd_off),
	SHELL_SUBCMD_SET_END);

SHELL_CMD_REGISTER(aqm, &aqm_cmds, "AQM board commands", NULL);

/* ---- main -------------------------------------------------------------- */

int main(void)
{
	/* Read, then clear: the bootloader leaves RESETREAS to the app. */
	boot_resetreas = nrf_power_resetreas_get(NRF_POWER);
	nrf_power_resetreas_clear(NRF_POWER, boot_resetreas);
	bool woke_from_off = (boot_resetreas &
			      (NRF_POWER_RESETREAS_OFF_MASK | NRF_POWER_RESETREAS_VBUS_MASK)) != 0;

	if (!gpio_is_ready_dt(&led) || !gpio_is_ready_dt(&btn)) {
		k_panic(); /* -> fatal handler -> bootloader */
	}
	sensors_set_power(false); /* I2C pins parked until the rail is switched on */
	gpio_pin_configure_dt(&led, GPIO_OUTPUT_INACTIVE);
	gpio_pin_configure_dt(&btn, GPIO_INPUT);
	k_msleep(SETTLE_MS);

	bool start_on = true;

	if (woke_from_off && !power_on_hold_seen()) {
		if (!vbus_present()) {
			power_off(); /* bump on battery: straight back to sleep */
		}
		start_on = false; /* USB power: wait in standby instead */
	}

	k_work_queue_start(&btn_wq, btn_wq_stack, K_THREAD_STACK_SIZEOF(btn_wq_stack),
			   BTN_WQ_PRIORITY, &(struct k_work_queue_config){.name = "aqm_btn"});

	/* Hand the button to the interrupt-driven handlers. A hold that is
	 * still going (the power-on hold) can't arm power-off on its release,
	 * but still counts toward the 5 s bootloader hold.
	 */
	pressed = button_level();
	wait_for_release = pressed;
	if (pressed) {
		press_start_ms = 0; /* counts from boot */
		k_work_reschedule_for_queue(&btn_wq, &hold_work, K_NO_WAIT);
	}

	gpio_init_callback(&btn_cb, button_isr, BIT(btn.pin));
	gpio_add_callback(btn.port, &btn_cb);
	gpio_pin_interrupt_configure_dt(&btn, GPIO_INT_EDGE_BOTH);
	k_work_reschedule_for_queue(&btn_wq, &debounce_work, K_MSEC(DEBOUNCE_MS)); /* resync */

	LOG_INF("AQM %s boot, reset reason 0x%08x", APP_VERSION_STRING, boot_resetreas);
	ble_init(); /* starts in the background; advertises only while ON */
	if (start_on) {
		enter_on();
	} else {
		enter_standby();
	}

	for (;;) {
		uint32_t ev = k_event_wait_safe(&main_evt, EVT_POWER_OFF | EVT_SENSORS, false,
						K_FOREVER);

		if (ev & EVT_POWER_OFF) {
			if (vbus_present()) {
				enter_standby(); /* USB came back in the meantime */
			} else {
				power_off();
			}
		}
		if (ev & EVT_SENSORS) {
			apply_state();
		}
	}
}
