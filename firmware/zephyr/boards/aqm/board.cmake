# AQM air-quality keychain
#
# `west flash` default runner: copy zephyr.uf2 onto the ADM840BOOT drive.
# Debug probes (SWD on TP_SWC / TP_SWD) are available as -r jlink / -r pyocd.

if(CONFIG_BUILD_OUTPUT_UF2)
  board_runner_args(uf2 "--board-id=ADM_B_NRF52840_1")
  include(${ZEPHYR_BASE}/boards/common/uf2.board.cmake)
endif()
board_runner_args(jlink "--device=nRF52840_xxAA" "--speed=4000")
board_runner_args(pyocd "--target=nrf52840" "--frequency=4000000")
include(${ZEPHYR_BASE}/boards/common/jlink.board.cmake)
include(${ZEPHYR_BASE}/boards/common/pyocd.board.cmake)
