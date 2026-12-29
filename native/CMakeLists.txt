cmake_minimum_required(VERSION 3.20)

project(ziohttp_compress LANGUAGES C)

option(ZIOHTTP_USE_SYSTEM_LIBS
       "Use system zlib, Brotli and Zstd instead of FetchContent" OFF)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(ZIOHTTP_BUILD_SMOKE
       "Build standalone native codec smoke executable" OFF)

add_library(ziohttp_compress SHARED ziohttp_compress.c)
target_compile_definitions(ziohttp_compress PRIVATE ZCC_BUILD_SHARED)
target_include_directories(ziohttp_compress
    PUBLIC "$<BUILD_INTERFACE:${CMAKE_CURRENT_SOURCE_DIR}>")

set_target_properties(ziohttp_compress PROPERTIES
    C_STANDARD 11
    C_STANDARD_REQUIRED YES
    C_EXTENSIONS NO
    C_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES
    OUTPUT_NAME ziohttp_compress
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}"
    ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}"
)
if(WIN32)
    set_target_properties(ziohttp_compress PROPERTIES PREFIX "")
endif()

if(CMAKE_C_COMPILER_ID MATCHES "GNU|Clang|AppleClang")
    target_compile_options(ziohttp_compress PRIVATE
        -Wall
        -Wextra
        -Wpedantic
        -Wshadow
        -Wstrict-prototypes
        -Wmissing-prototypes
    )
endif()

if(ZIOHTTP_USE_SYSTEM_LIBS)
    find_package(ZLIB REQUIRED)
    find_package(PkgConfig REQUIRED)
    pkg_check_modules(ZCC_BROTLI_ENC REQUIRED IMPORTED_TARGET libbrotlienc)
    pkg_check_modules(ZCC_BROTLI_DEC REQUIRED IMPORTED_TARGET libbrotlidec)
    pkg_check_modules(ZCC_ZSTD REQUIRED IMPORTED_TARGET libzstd)

    target_link_libraries(ziohttp_compress PRIVATE
        ZLIB::ZLIB
        PkgConfig::ZCC_BROTLI_ENC
        PkgConfig::ZCC_BROTLI_DEC
        PkgConfig::ZCC_ZSTD
    )
else()
    include(FetchContent)

    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(BUILD_TESTING OFF CACHE BOOL "" FORCE)

    # zlib-ng, zlib-compatible API, static.
    set(ZLIB_COMPAT ON CACHE BOOL "" FORCE)
    set(WITH_GZFILEOP OFF CACHE BOOL "" FORCE)
    set(WITH_GTEST OFF CACHE BOOL "" FORCE)
    FetchContent_Declare(zlib_ng
        GIT_REPOSITORY https://github.com/zlib-ng/zlib-ng.git
        GIT_TAG 2.3.3
        GIT_SHALLOW TRUE
    )

    # Google Brotli, static encoder/decoder.
    set(BROTLI_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(BROTLI_BUILD_FOR_PACKAGE OFF CACHE BOOL "" FORCE)
    set(BROTLI_DISABLE_TESTS ON CACHE BOOL "" FORCE)
    FetchContent_Declare(brotli
        GIT_REPOSITORY https://github.com/google/brotli.git
        GIT_TAG v1.2.1
        GIT_SHALLOW TRUE
    )

    # Facebook Zstd, static, single-threaded library build.
    set(ZSTD_BUILD_STATIC ON CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_SHARED OFF CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_CONTRIB OFF CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_COMPRESSION ON CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_DECOMPRESSION ON CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_DICTBUILDER OFF CACHE BOOL "" FORCE)
    set(ZSTD_BUILD_DEPRECATED OFF CACHE BOOL "" FORCE)
    set(ZSTD_MULTITHREAD_SUPPORT OFF CACHE BOOL "" FORCE)
    set(ZSTD_LEGACY_SUPPORT OFF CACHE BOOL "" FORCE)
    FetchContent_Declare(zstd
        GIT_REPOSITORY https://github.com/facebook/zstd.git
        GIT_TAG v1.6.0
        GIT_SHALLOW TRUE
        SOURCE_SUBDIR build/cmake
    )

    FetchContent_MakeAvailable(zlib_ng brotli zstd)

    target_link_libraries(ziohttp_compress PRIVATE
        zlib-ng
        brotlienc
        brotlidec
        libzstd_static
    )
endif()

if(UNIX AND NOT APPLE)
    target_link_options(ziohttp_compress PRIVATE
        "-Wl,--exclude-libs,ALL"
        "-Wl,--no-undefined"
    )
endif()

if(ZIOHTTP_BUILD_SMOKE)
    add_executable(ziohttp_compress_smoke smoke.c)
    target_link_libraries(ziohttp_compress_smoke PRIVATE ziohttp_compress)
    set_target_properties(ziohttp_compress_smoke PROPERTIES
        C_STANDARD 11
        C_STANDARD_REQUIRED YES
        C_EXTENSIONS NO
        RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}"
    )
endif()
