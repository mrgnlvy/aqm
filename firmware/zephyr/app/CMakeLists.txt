# AQM firmware: power switch, USB shell, sensors, Bluetooth LE
# (Zephyr / nRF Connect SDK v3.4.1)
#
# Build (nRF Connect SDK terminal, from firmware/zephyr):
#   west build -b aqm/nrf52840 app -- -DBOARD_ROOT=..
#   (BOARD_ROOT is relative to this app folder: it points at firmware/zephyr)
#   -> build/app/zephyr/zephyr.uf2
# Flash: type `dfu` in the USB shell, or hold POWER_SW 5 s, until the
# ADM840BOOT drive appears, then
#   west flash          (copies zephyr.uf2 to the drive)
# or drag zephyr.uf2 onto the drive.
#
# VS Code (nRF Connect extension): add this repo's firmware/zephyr folder to
# the "Board roots" setting, then pick board target aqm/nrf52840.
#
# The aqm board refuses to emit a .uf2 that isn't linked at 0x26000.

cmake_minimum_required(VERSION 3.20.0)

# Board root for --no-sysbuild builds; sysbuild needs -DBOARD_ROOT (above).
list(APPEND BOARD_ROOT ${CMAKE_CURRENT_LIST_DIR}/..)

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(aqm)

target_sources(app PRIVATE
  src/main.c
  src/sensors.c
  src/sensirion_conv.c
  src/ble.c
  # Sensirion gas index algorithm (VOC index), fixed-point version,
  # BSD-3-Clause, unmodified
  src/gas_index/sensirion_gas_index_algorithm.c
)

# BMV080 particle sensor: needs Bosch's SDK, which can't be redistributed.
# Get it from Bosch, unpack it anywhere outside this repository, and add
#   -DEXTRA_CONF_FILE=bmv080.conf -DBMV080_SDK_DIR=<folder with api/ in it>
# to the build command above (paths relative to app/ or absolute).
if(CONFIG_AQM_BMV080)
  include(${CMAKE_CURRENT_LIST_DIR}/bmv080.cmake)
  target_sources(app PRIVATE src/pm.c src/pm_proto.c)
endif()
