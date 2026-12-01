# AQM air-quality keychain

zephyr_library()
zephyr_library_sources(board.c)

# Safety net for every app built for this board: the ADM840BOOT bootloader
# only boots an app at 0x26000, and it accepts UF2 writes from 0x1000 up, so
# a mislinked image would overwrite the SoftDevice. Fail the build and delete
# the .uf2 unless the image sits at 0x26000-0xEA000.
if(CONFIG_BUILD_OUTPUT_UF2)
  set_property(GLOBAL APPEND PROPERTY extra_post_build_commands
    COMMAND ${PYTHON_EXECUTABLE} ${CMAKE_CURRENT_LIST_DIR}/check_aqm_image.py
            ${CMAKE_BINARY_DIR}/zephyr/${KERNEL_ELF_NAME}
            ${CMAKE_BINARY_DIR}/zephyr/${KERNEL_UF2_NAME}
  )
endif()
