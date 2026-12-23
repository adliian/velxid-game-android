cmake_minimum_required(VERSION 3.22.1)
project(velx_rdp LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED FREERDP_PREBUILT_DIR OR "${FREERDP_PREBUILT_DIR}" STREQUAL "")
    set(FREERDP_PREBUILT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../prebuilt")
endif()

set(ABI_PREBUILT_DIR "${FREERDP_PREBUILT_DIR}/${ANDROID_ABI}")
set(ABI_INCLUDE_DIR "${ABI_PREBUILT_DIR}/include")
set(ABI_LIB_DIR "${ABI_PREBUILT_DIR}/lib")

if(NOT EXISTS "${ABI_LIB_DIR}/libfreerdp3.a")
    message(FATAL_ERROR
        "Prebuilt static FreeRDP 3 libraries not found for ABI '${ANDROID_ABI}' at '${ABI_LIB_DIR}'. "
        "Run scripts/build_freerdp_android.sh first or pass -DFREERDP_PREBUILT_DIR=...")
endif()

# Locate required static archives
find_library(FREERDP_CLIENT_LIB NAMES freerdp-client3 PATHS "${ABI_LIB_DIR}" NO_DEFAULT_PATH REQUIRED)
find_library(FREERDP_CORE_LIB   NAMES freerdp3        PATHS "${ABI_LIB_DIR}" NO_DEFAULT_PATH REQUIRED)
find_library(WINPR_LIB          NAMES winpr3          PATHS "${ABI_LIB_DIR}" NO_DEFAULT_PATH REQUIRED)
find_library(OPENSSL_SSL_LIB    NAMES ssl             PATHS "${ABI_LIB_DIR}" NO_DEFAULT_PATH REQUIRED)
find_library(OPENSSL_CRYPTO_LIB NAMES crypto          PATHS "${ABI_LIB_DIR}" NO_DEFAULT_PATH REQUIRED)

# Optional static libraries installed alongside FreeRDP 3 (e.g., winpr-tools3, zlib if static)
find_library(WINPR_TOOLS_LIB NAMES winpr-tools3 PATHS "${ABI_LIB_DIR}" NO_DEFAULT_PATH)

# Collect any additional FreeRDP 3 static plugin/channel archives if generated separately
file(GLOB EXTRA_FREERDP_ARCHIVES
    "${ABI_LIB_DIR}/freerdp3/*.a"
)

# Android system libraries (ANativeWindow + AMediaCodec NDK + logging + zlib)
find_library(ANDROID_LIB  android  REQUIRED)
find_library(MEDIANDK_LIB mediandk REQUIRED)
find_library(LOG_LIB      log      REQUIRED)
find_library(ZLIB_LIB     z        REQUIRED)

add_library(velx_rdp SHARED
    velx_rdp_engine.cpp
    velx_jni_bridge.cpp
)

target_include_directories(velx_rdp PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${ABI_INCLUDE_DIR}"
    "${ABI_INCLUDE_DIR}/freerdp3"
    "${ABI_INCLUDE_DIR}/winpr3"
)

target_compile_definitions(velx_rdp PRIVATE
    VELX_ANDROID_BUILD=1
)

target_compile_options(velx_rdp PRIVATE
    -O3
    -ffast-math
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

set(VELX_STATIC_LIBS
    "${FREERDP_CLIENT_LIB}"
    "${FREERDP_CORE_LIB}"
    "${WINPR_LIB}"
    "${OPENSSL_SSL_LIB}"
    "${OPENSSL_CRYPTO_LIB}"
)

if(WINPR_TOOLS_LIB)
    list(APPEND VELX_STATIC_LIBS "${WINPR_TOOLS_LIB}")
endif()

if(EXTRA_FREERDP_ARCHIVES)
    list(APPEND VELX_STATIC_LIBS ${EXTRA_FREERDP_ARCHIVES})
endif()

# Wrap static archives in --start-group / --end-group to resolve circular dependencies cleanly.
# NOTE: Do NOT define JNI_OnLoad in our C++ sources; libwinpr3.a already exports JNI_OnLoad.
target_link_libraries(velx_rdp
    PRIVATE
    -Wl,--start-group
    ${VELX_STATIC_LIBS}
    -Wl,--end-group
    "${ANDROID_LIB}"
    "${MEDIANDK_LIB}"
    "${LOG_LIB}"
    "${ZLIB_LIB}"
    m
    dl
)

target_link_options(velx_rdp PRIVATE
    -Wl,-z,max-page-size=16384
)
