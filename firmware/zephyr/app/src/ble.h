/*
 * AQM Bluetooth LE: advertising, Device Information + Battery services and
 * the custom AQM service (protocol in aqm_ble_protocol.h)
 *
 * BLE is only active while the device is ON: it advertises (100 ms for the
 * first 30 s, then every second) and accepts one connection. In standby and
 * System OFF it is silent.
 */

#ifndef AQM_BLE_H_
#define AQM_BLE_H_

#include <stdbool.h>
#include <zephyr/shell/shell.h>

/* Main thread, once at boot. Starts the stack in the background. */
void ble_init(void);

/* Main thread: true while ON. False stops advertising and disconnects. */
void ble_set_active(bool active);

/* Before System OFF: like ble_set_active(false), then waits (max 300 ms)
 * for a connection to close cleanly so the phone sees a disconnect instead
 * of a 4 s supervision timeout.
 */
void ble_shutdown(void);

/* Measurement notify period, 1..3600 s (also settable over BLE: Config) */
void ble_set_meas_interval(uint16_t seconds);
uint16_t ble_get_meas_interval(void);

void ble_print_status(const struct shell *sh);

#endif /* AQM_BLE_H_ */
