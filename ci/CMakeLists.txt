cmake_minimum_required(VERSION 3.28)
project(fvlsplant LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_CXX_SCAN_FOR_MODULES ON)

if(NOT DEFINED CXX_PREFAB_DIR)
    message(FATAL_ERROR "需要 -DCXX_PREFAB_DIR=<解压后的 libcxx prefab 目录>")
endif()
if(NOT DEFINED LS_PLANT_SRC)
    message(FATAL_ERROR "需要 -DLS_PLANT_SRC=<LSPlant 源码根目录>")
endif()
if(NOT DEFINED SHADOWHOOK_SRC)
    message(FATAL_ERROR "需要 -DSHADOWHOOK_SRC=<android-inline-hook 源码根目录>")
endif()
if(NOT DEFINED XZ_EMBEDDED_SRC)
    message(FATAL_ERROR "需要 -DXZ_EMBEDDED_SRC=<xz-embedded 源码根目录>")
endif()
if(NOT DEFINED FV_GEN_DIR)
    message(FATAL_ERROR "需要 -DFV_GEN_DIR=<生成的 fv_dex_gen.h 所在目录>")
endif()

find_package(cxx REQUIRED CONFIG)

# --- LSPlant（standalone：静态 libc++，直接链进 liburldb.so）----------------
set(LSPLANT_STANDALONE ON CACHE BOOL "" FORCE)
set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
add_subdirectory("${LS_PLANT_SRC}/lsplant/src/main/jni" "${CMAKE_BINARY_DIR}/lsplant")

# --- ShadowHook 2.0.1（只编 arm64，静态库）----------------------------------
set(SH_ROOT "${SHADOWHOOK_SRC}/shadowhook/src/main/cpp")
file(GLOB SH_SOURCES
    "${SH_ROOT}/*.c"
    "${SH_ROOT}/arch/arm64/*.c"
    "${SH_ROOT}/arch/arm64/*.S"
    "${SH_ROOT}/common/*.c"
    "${SH_ROOT}/third_party/xdl/*.c")
add_library(shadowhook_static STATIC ${SH_SOURCES})
target_compile_features(shadowhook_static PRIVATE c_std_11)
target_include_directories(shadowhook_static PRIVATE
    "${SH_ROOT}"
    "${SH_ROOT}/include"
    "${SH_ROOT}/arch/arm64"
    "${SH_ROOT}/common"
    "${SH_ROOT}/third_party/xdl"
    "${SH_ROOT}/third_party/bsd"
    "${SH_ROOT}/third_party/lss")
target_include_directories(shadowhook_static PUBLIC "${SH_ROOT}/include")
target_link_libraries(shadowhook_static PUBLIC log)
set_target_properties(shadowhook_static PROPERTIES POSITION_INDEPENDENT_CODE ON)

# ShadowHook 初始化时 dlopen 一个极小的 so 来扫描当前 soinfo 布局（linker hook 校准）。
# 文件不用放到 app native lib 目录，而是和 liburldb.so 同目录，由 patch_shadowhook.py 改成绝对路径。
add_library(shadowhook_nothing SHARED "${SH_ROOT}/nothing/sh_nothing.c")
target_compile_options(shadowhook_nothing PRIVATE
    -Oz -fno-ident -fno-unwind-tables -fno-asynchronous-unwind-tables)
target_link_options(shadowhook_nothing PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,--strip-all
    -Wl,--as-needed
    -Wl,--hash-style=sysv
    -Wl,--build-id=none
    -nostdlib -nostartfiles -nodefaultlibs)

# --- xz-embedded（解压 libart.so 的 .gnu_debugdata，只保留 LZMA2 + CRC32/CRC64/SHA256）---
set(XZ_ROOT "${XZ_EMBEDDED_SRC}/linux/lib/xz")
add_library(xz_embedded STATIC
    "${XZ_ROOT}/xz_dec_stream.c"
    "${XZ_ROOT}/xz_dec_lzma2.c"
    "${XZ_ROOT}/xz_crc32.c"
    "${XZ_ROOT}/xz_crc64.c"
    "${XZ_ROOT}/xz_sha256.c")
target_compile_features(xz_embedded PRIVATE c_std_99)
target_compile_definitions(xz_embedded PUBLIC XZ_USE_CRC64 XZ_DEC_ANY_CHECK)
target_include_directories(xz_embedded PUBLIC
    "${XZ_EMBEDDED_SRC}/linux/include/linux"
    "${XZ_EMBEDDED_SRC}/userspace")
set_target_properties(xz_embedded PROPERTIES POSITION_INDEPENDENT_CODE ON)

# --- 最终产物 liburldb.so ---------------------------------------------------
add_library(urldb SHARED
    "${CMAKE_CURRENT_SOURCE_DIR}/../fvshim/fv_shim.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/../fvshim/fv_lsplant.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/../fvshim/fv_tramp.S")
target_compile_features(urldb PRIVATE cxx_std_23)
target_include_directories(urldb PRIVATE "${FV_GEN_DIR}")
target_compile_options(urldb PRIVATE
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -Wall -Wextra)
target_link_options(urldb PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/../fvshim/exports.map"
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,-z,relro
    -Wl,-z,now
    -Wl,--exclude-libs,ALL)
target_link_libraries(urldb PRIVATE
    lsplant_static
    shadowhook_static
    xz_embedded
    cxx::cxx
    log
    z
    dl)
