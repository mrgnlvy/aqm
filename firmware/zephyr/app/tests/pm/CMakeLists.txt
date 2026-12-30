# BMV080 support without the sensor or Bosch's library: the real pm.c,
# pm_proto.c and sensors.c against a stand-in driver and an emulated I2C bus.
#   west build -b native_sim/native/64 app/tests/pm -d build-test -t run
cmake_minimum_required(VERSION 3.20.0)
find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(aqm_pm_test)

set(APP ${CMAKE_CURRENT_LIST_DIR}/../..)
target_include_directories(app PRIVATE ${APP}/src ../fake_bmv080_sdk)
target_sources(app PRIVATE
  src/test_pm.c
  ../fake_bmv080_sdk/bmv080_fake.c
  ${APP}/src/pm.c
  ${APP}/src/pm_proto.c
  ${APP}/src/sensors.c
  ${APP}/src/sensirion_conv.c
  ${APP}/src/gas_index/sensirion_gas_index_algorithm.c
)
