# Finds the headers and libraries of Bosch's BMV080 SDK. The SDK is never
# part of this repository: its licence doesn't allow passing it on.

zephyr_get(BMV080_SDK_DIR SYSBUILD GLOBAL) # also when west builds through sysbuild
if(NOT BMV080_SDK_DIR)
  message(FATAL_ERROR "CONFIG_AQM_BMV080 needs Bosch's BMV080 SDK: "
                      "add -DBMV080_SDK_DIR=<unpacked SDK folder>")
endif()
get_filename_component(BMV080_SDK_DIR "${BMV080_SDK_DIR}" ABSOLUTE BASE_DIR ${CMAKE_CURRENT_LIST_DIR})

if(CONFIG_FP_HARDABI)
  set(bmv080_arch arm_cortex_m4f)
else()
  set(bmv080_arch arm_cortex_m4)
endif()

# Searched for rather than fixed: folder names differ between SDK versions
file(GLOB_RECURSE bmv080_hdr "${BMV080_SDK_DIR}/bmv080.h" "${BMV080_SDK_DIR}/*/bmv080.h")
file(GLOB_RECURSE bmv080_libs "${BMV080_SDK_DIR}/*.a")
list(FILTER bmv080_libs INCLUDE REGEX "/${bmv080_arch}/.*gcc/release/lib_(bmv080|postProcessor)\\.a$")
list(SORT bmv080_libs) # lib_bmv080.a before lib_postProcessor.a, which it uses

list(LENGTH bmv080_hdr n_hdr)
list(LENGTH bmv080_libs n_libs)
if(n_hdr EQUAL 0 OR n_libs EQUAL 0)
  message(FATAL_ERROR "No bmv080.h and ${bmv080_arch} GCC release libraries under ${BMV080_SDK_DIR}")
endif()
list(GET bmv080_hdr 0 bmv080_hdr)
get_filename_component(bmv080_inc "${bmv080_hdr}" DIRECTORY)
message(STATUS "BMV080 SDK: ${bmv080_inc}; ${bmv080_libs}")

target_include_directories(app PRIVATE ${bmv080_inc})
target_link_libraries(app PUBLIC ${bmv080_libs})
