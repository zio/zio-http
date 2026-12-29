#ifndef ZIOHTTP_COMPRESS_H
#define ZIOHTTP_COMPRESS_H

#include <stddef.h>

#if defined(_WIN32) || defined(__CYGWIN__)
#  if defined(ZCC_BUILD_SHARED)
#    define ZCC_API __declspec(dllexport)
#  else
#    define ZCC_API
#  endif
#elif defined(__GNUC__) || defined(__clang__)
#  define ZCC_API __attribute__((visibility("default")))
#else
#  define ZCC_API
#endif

#ifdef __cplusplus
extern "C" {
#endif

/* Codecs. */
enum {
    ZCC_CODEC_DEFLATE_RAW = 0,
    ZCC_CODEC_BROTLI = 1,
    ZCC_CODEC_ZSTD = 2
};

/* Directions. */
enum {
    ZCC_MODE_ENCODE = 0,
    ZCC_MODE_DECODE = 1
};

/* Return flags from zcc_step(). Exactly one flag is returned per call. */
enum {
    ZCC_FLAG_NEEDS_INPUT = 1,
    ZCC_FLAG_OUTPUT_FULL = 2,
    ZCC_FLAG_FINISHED = 4,
    ZCC_FLAG_ERROR = 8
};

/* Absolute (non-zero) error codes returned in zcc_result.error. */
enum {
    ZCC_OK = 0,
    ZCC_ERR_INVALID_HANDLE = 1,
    ZCC_ERR_INVALID_CODEC = 2,
    ZCC_ERR_INVALID_MODE = 3,
    ZCC_ERR_INVALID_LEVEL = 4,
    ZCC_ERR_INVALID_PARAM = 5,
    ZCC_ERR_INVALID_OP = 6,
    ZCC_ERR_INVALID_ARGUMENT = 7,
    ZCC_ERR_ALLOC = 8,
    ZCC_ERR_CODEC_INIT = 9,
    ZCC_ERR_CORRUPT_DATA = 10,
    ZCC_ERR_TRUNCATED = 11,
    ZCC_ERR_CODEC = 12,
    ZCC_ERR_INTERNAL = 13
};

typedef struct {
    size_t consumed;
    size_t produced;
    int error;
} zcc_result;

/*
 * Creates a streaming codec instance.
 *
 * DEFLATE raw: level 0..9 for encoding; decoding ignores level, p1 and p2.
 * Brotli:      encoding uses level=quality 0..11, p1=lgwin 10..24,
 *              p2=mode 0..2; decoding ignores level, p1 and p2.
 * Zstd:        encoding uses level -1 (default) or 1..22 and optional
 *              p1=windowLog (0 = automatic, otherwise 10..31); decoding
 *              uses p1=windowLogMax (0 = library default, otherwise 10..31).
 *
 * On failure returns NULL and stores an absolute error code in *err when
 * err is non-NULL.
 */
ZCC_API void* zcc_create(int codec, int mode, int level, int p1, int p2,
                         int* err);

/* Resets an instance to its initial state while keeping its parameters.
 * Returns 0 on success or a non-zero error code. */
ZCC_API int zcc_reset(void* h);

ZCC_API void zcc_destroy(void* h);

/* Thread-local error from the calling thread's most recent operation. */
ZCC_API int zcc_last_error(void);

/* Returns a static, non-NULL description for any error code. */
ZCC_API const char* zcc_error_string(int code);

/*
 * Advances the stream.
 *
 * op is 0=process or 1=finish. Once finish has been requested, subsequent
 * calls continue finishing until ZCC_FLAG_FINISHED or ZCC_FLAG_ERROR is
 * returned (including calls with in_len == 0 that drain pending output).
 *
 * res->consumed is the exact number of input bytes consumed by this call;
 * res->produced is the exact number of output bytes written by this call;
 * res->error is 0 on non-error returns and the absolute error code on
 * ZCC_FLAG_ERROR.
 *
 * Returns one of:
 *   ZCC_FLAG_NEEDS_INPUT - input was consumed and the stream is not finished.
 *   ZCC_FLAG_OUTPUT_FULL - out_cap was exhausted; call again with more output
 *                          space and any unconsumed input (or in_len == 0 if
 *                          all input was consumed).
 *   ZCC_FLAG_FINISHED    - the stream is complete.
 *   ZCC_FLAG_ERROR       - a fatal error occurred; reset before reuse.
 */
ZCC_API int zcc_step(void* h, const unsigned char* in, size_t in_len,
                     unsigned char* out, size_t out_cap, int op,
                     zcc_result* res);

#ifdef __cplusplus
}
#endif

#endif /* ZIOHTTP_COMPRESS_H */
