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
        URL https://github.com/zlib-ng/zlib-ng/archive/refs/tags/2.3.3.tar.gz
        URL_HASH SHA256=f9c65aa9c852eb8255b636fd9f07ce1c406f061ec19a2e7d508b318ca0c907d1
    )

    # Google Brotli, static encoder/decoder.
    set(BROTLI_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(BROTLI_BUILD_FOR_PACKAGE OFF CACHE BOOL "" FORCE)
    set(BROTLI_DISABLE_TESTS ON CACHE BOOL "" FORCE)
    FetchContent_Declare(brotli
        URL https://github.com/google/brotli/archive/refs/tags/v1.2.1.tar.gz
        URL_HASH SHA256=98d35d11a78dc453aebb7d10c3748f3f73ff78c8267c0dc697b8631f67bf7e8f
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
        URL https://github.com/facebook/zstd/archive/refs/tags/v1.6.0.tar.gz
        URL_HASH SHA256=289bb207935e5b4f241239f9832e665fa6b9636c3f87f479e125371e13842b8e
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
