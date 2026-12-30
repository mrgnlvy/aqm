/*
 * AQM BLE protocol, version 1
 *
 * This header is the source of truth for the Android app (and any other
 * client). All multi-byte fields are little-endian. Every characteristic
 * value is at most 20 bytes, so everything works at the default ATT MTU
 * (23) without an MTU exchange.
 *
 * Services
 *   Device Information (0x180A)  manufacturer, model, firmware, hardware rev
 *   Battery (0x180F)             battery level %, read + notify
 *   AQM (custom, 128-bit)        below
 *
 * AQM service      2df60001-74eb-4f6d-9f8f-0689bcfd88cb  (also in the advert)
 *   Measurement    2df60002-...  read, notify   20 bytes, see AQM_MEAS_*
 *   Status         2df60003-...  read           16 bytes, see AQM_STATUS_*
 *   Config         2df60004-...  read, write     6 bytes, see AQM_CFG_*
 *   Control point  2df60005-...  write           opcode + params, see AQM_CP_*
 *   Particles      2df60006-...  read, notify   20 bytes, see AQM_PM_*
 *                                (only in firmware with BMV080 support)
 *
 * Bump AQM_PROTO_VERSION whenever a layout changes; a client should check
 * byte 0 of Measurement / Status / Config before decoding the rest.
 */

#ifndef AQM_BLE_PROTOCOL_H_
#define AQM_BLE_PROTOCOL_H_

#include <zephyr/sys/util_macro.h>

#define AQM_PROTO_VERSION 1

/* 2df6xxxx-74eb-4f6d-9f8f-0689bcfd88cb */
#define AQM_UUID(n) BT_UUID_128_ENCODE(0x2df60000 | (n), 0x74eb, 0x4f6d, 0x9f8f, 0x0689bcfd88cb)
#define AQM_UUID_SVC_VAL     AQM_UUID(0x0001)
#define AQM_UUID_MEAS_VAL    AQM_UUID(0x0002)
#define AQM_UUID_STATUS_VAL  AQM_UUID(0x0003)
#define AQM_UUID_CONFIG_VAL  AQM_UUID(0x0004)
#define AQM_UUID_CONTROL_VAL AQM_UUID(0x0005)

/* ---- Measurement (read, notify), 20 bytes ------------------------------
 * Notified every meas_interval_s seconds (Config) while subscribed. Fields
 * whose valid flag is clear must be ignored.
 *
 *  off size type  field
 *   0   1   u8    version (= AQM_PROTO_VERSION)
 *   1   1   u8    flags, AQM_MEAS_F_*
 *   2   2   u16   sequence number (+1 per 1 s sample, wraps)
 *   4   4   u32   timestamp, s: Unix time if AQM_MEAS_F_TIME_SYNCED,
 *                 otherwise seconds since the device turned on
 *   8   2   i16   temperature, 0.01 degC        (SHT4x)
 *  10   2   u16   relative humidity, 0.01 %RH   (SHT4x)
 *  12   2   u16   VOC index 1..500, 0 = still learning (first 45 s)
 *  14   2   u16   VOC raw signal, ticks (SGP40 SRAW)
 *  16   2   u16   CO2, ppm (SCD41, last valid reading)
 *  18   2   u16   battery voltage, mV (MAX17048)
 */
#define AQM_MEAS_LEN 20

#define AQM_MEAS_F_TRH_VALID       BIT(0) /* temperature + humidity */
#define AQM_MEAS_F_VOC_RAW_VALID   BIT(1)
#define AQM_MEAS_F_VOC_INDEX_VALID BIT(2) /* algorithm past its 45 s blackout */
#define AQM_MEAS_F_CO2_VALID       BIT(3) /* a CO2 reading exists */
#define AQM_MEAS_F_CO2_NEW         BIT(4) /* CO2 changed since the previous sample */
#define AQM_MEAS_F_BATT_VALID      BIT(5)
#define AQM_MEAS_F_TIME_SYNCED     BIT(6) /* timestamp is Unix time */
#define AQM_MEAS_F_USB_POWER       BIT(7)

/* ---- Status (read), 16 bytes -------------------------------------------
 *  off size type  field
 *   0   1   u8    version
 *   1   1   u8    sensors OK bitmask, AQM_SENSOR_* (last access succeeded)
 *   2   1   u8    battery state of charge, %, 0xFF = unknown
 *   3   1   u8    flags: bit0 USB power, bit1 time synced, bit2 sensor rail on
 *   4   4   u32   uptime, s
 *   8   4   u32   reset reason (nRF RESETREAS at boot)
 *  12   2   u16   I2C error count since boot (saturates)
 *  14   2   u16   age of the CO2 reading, s (0xFFFF = none)
 */
#define AQM_STATUS_LEN 16

#define AQM_SENSOR_SHT4X    BIT(0)
#define AQM_SENSOR_SGP40    BIT(1)
#define AQM_SENSOR_SCD41    BIT(2)
#define AQM_SENSOR_MAX17048 BIT(3)

#define AQM_STATUS_F_USB_POWER   BIT(0)
#define AQM_STATUS_F_TIME_SYNCED BIT(1)
#define AQM_STATUS_F_RAIL_ON     BIT(2)

/* ---- Config (read, write), 6 bytes -------------------------------------
 * Write all 6 bytes. Out-of-range values are rejected with ATT error 0x13
 * (Value Not Allowed); a wrong length with 0x0D. Not stored: back to the
 * defaults at every power-on.
 *
 *  off size type  field
 *   0   1   u8    version (must equal AQM_PROTO_VERSION on write)
 *   1   1   u8    reserved, write 0
 *   2   2   u16   meas_interval_s  Measurement notify period, 1..3600
 *   4   2   u16   co2_interval_s   SCD41 single-shot period, 0 = off, 10..3600
 */
#define AQM_CFG_LEN 6

#define AQM_CFG_MEAS_INTERVAL_MIN 1
#define AQM_CFG_MEAS_INTERVAL_MAX 3600
#define AQM_CFG_MEAS_INTERVAL_DEF 1
#define AQM_CFG_CO2_INTERVAL_MIN  10
#define AQM_CFG_CO2_INTERVAL_MAX  3600
#define AQM_CFG_CO2_INTERVAL_DEF  300 /* Sensirion's single-shot design point */

/* ---- Control point (write with response) -------------------------------
 * byte 0 = opcode, then parameters. Errors: 0x80 unknown opcode,
 * 0x0D wrong length.
 */
#define AQM_CP_SET_TIME 0x01 /* + u32 Unix time, s (5 bytes total) */
#define AQM_CP_CO2_NOW  0x02 /* start a CO2 measurement now (1 byte) */

#define AQM_ATT_ERR_UNKNOWN_OPCODE 0x80

/* ---- BMV080 particle sensor --------------------------------------------
 * Only in firmware built with CONFIG_AQM_BMV080. Clients: look for the
 * Particles characteristic; without it this firmware has no particle support.
 *
 * Particles (read, notify), 20 bytes. Notified when a reading completes.
 *  off size type  field
 *   0   1   u8    version (= AQM_PROTO_VERSION)
 *   1   1   u8    flags, AQM_PM_F_*
 *   2   2   u16   sequence number (+1 per reading, wraps)
 *   4   4   u32   time the reading completed, s (like Measurement)
 *   8   2   u16   PM1, 0.1 ug/m3
 *  10   2   u16   PM2.5, 0.1 ug/m3
 *  12   2   u16   PM10, 0.1 ug/m3
 *  14   2   u16   age of the reading, s
 *  16   2   u16   period between readings, s (0 = off)
 *  18   2   u16   reserved
 *
 * Config v2 (version byte 2, 8 bytes) = v1 plus u16 pm_interval_s at offset
 * 6: 0 = off, else 30..3600. Reads return v2; 6-byte v1 writes still work
 * and leave the particle interval alone.
 */
#define AQM_UUID_PM_VAL      AQM_UUID(0x0006)
#define AQM_SENSOR_BMV080    BIT(4) /* Status, sensors OK */
#define AQM_CP_PM_NOW        0x03   /* start a particle reading now (1 byte) */

#define AQM_PM_LEN 20

#define AQM_PM_F_VALID        BIT(0) /* a reading exists */
#define AQM_PM_F_NEW          BIT(1) /* set in the notification of a new reading */
#define AQM_PM_F_OBSTRUCTED   BIT(2) /* something is in front of the optics */
#define AQM_PM_F_OUT_OF_RANGE BIT(3) /* PM2.5 outside 0..1000 ug/m3 */
#define AQM_PM_F_WARMING_UP   BIT(4) /* measuring, first reading still to come */
#define AQM_PM_F_TIME_SYNCED  BIT(5) /* timestamp is Unix time */

#define AQM_CFG_VERSION_2 2
#define AQM_CFG_LEN_V2    8

#define AQM_CFG_PM_INTERVAL_MIN 30
#define AQM_CFG_PM_INTERVAL_MAX 3600
#define AQM_CFG_PM_INTERVAL_DEF 300 /* ~2.3 mA average (68 mA for ~10 s) */

#endif /* AQM_BLE_PROTOCOL_H_ */
