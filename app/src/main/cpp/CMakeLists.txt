cmake_minimum_required(VERSION 3.28)
project(kuangjia)
set(CMAKE_CXX_STANDARD 23)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(DOBBY_DEBUG OFF CACHE BOOL "" FORCE)
set(DOBBY_GENERATE_SHARED OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_TEST OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(Plugin.SymbolResolver OFF CACHE BOOL "" FORCE)
get_filename_component(ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
add_subdirectory(${ROOT}/third_party/lsplant/lsplant/src/main/jni ${CMAKE_CURRENT_BINARY_DIR}/lsplant)
target_compile_definitions(lsplant_static PRIVATE __android_log_print=kuangjia_art_log)
add_subdirectory(${ROOT}/third_party/dobby ${CMAKE_CURRENT_BINARY_DIR}/dobby)
set(XZ_ROOT ${ROOT}/third_party/xz-embedded)
add_library(xz_embedded STATIC
    ${XZ_ROOT}/linux/lib/xz/xz_crc32.c
    ${XZ_ROOT}/linux/lib/xz/xz_crc64.c
    ${XZ_ROOT}/linux/lib/xz/xz_sha256.c
    ${XZ_ROOT}/linux/lib/xz/xz_dec_lzma2.c
    ${XZ_ROOT}/linux/lib/xz/xz_dec_stream.c)
target_include_directories(xz_embedded PUBLIC ${XZ_ROOT}/linux/include/linux PRIVATE ${XZ_ROOT}/userspace)
target_compile_definitions(xz_embedded PUBLIC XZ_USE_CRC64 XZ_USE_SHA256 PRIVATE XZ_DEC_DYNALLOC)
add_library(kuangjia SHARED bridge.cpp ArtElfImage.cpp)
set_target_properties(kuangjia PROPERTIES CXX_SCAN_FOR_MODULES ON)
target_include_directories(kuangjia PRIVATE ${ROOT}/third_party/dobby/include)
target_link_libraries(kuangjia PRIVATE lsplant_static dobby xz_embedded log dl)
target_link_options(kuangjia PRIVATE -Wl,-z,max-page-size=16384)
