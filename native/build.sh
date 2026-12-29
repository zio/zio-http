#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="${BUILD_DIR:-${SCRIPT_DIR}/build}"
BUILD_TYPE="${CMAKE_BUILD_TYPE:-Release}"
USE_SYSTEM_LIBS="${ZIOHTTP_USE_SYSTEM_LIBS:-OFF}"
BUILD_SMOKE="${ZIOHTTP_BUILD_SMOKE:-OFF}"
JOBS="${BUILD_JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || printf '2')}"

cmake -S "${SCRIPT_DIR}" -B "${BUILD_DIR}" \
    -DCMAKE_BUILD_TYPE="${BUILD_TYPE}" \
    -DZIOHTTP_USE_SYSTEM_LIBS="${USE_SYSTEM_LIBS}" \
    -DZIOHTTP_BUILD_SMOKE="${BUILD_SMOKE}" \
    "$@"

cmake --build "${BUILD_DIR}" -j "${JOBS}"
