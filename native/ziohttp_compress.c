#include "ziohttp_compress.h"

#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <brotli/decode.h>
#include <brotli/encode.h>
#include <zlib.h>
#include <zstd.h>

#if defined(_MSC_VER) && !defined(__clang__)
#  define ZCC_THREAD_LOCAL __declspec(thread)
#else
#  define ZCC_THREAD_LOCAL _Thread_local
#endif

#define ZCC_DEFLATE_WINDOW_BITS (-15)
#define ZCC_DEFLATE_MEM_LEVEL 8
#define ZCC_DEFLATE_MIN_LEVEL 0
#define ZCC_DEFLATE_MAX_LEVEL 9
#define ZCC_BROTLI_MIN_QUALITY 0
#define ZCC_BROTLI_MAX_QUALITY 11
#define ZCC_BROTLI_MIN_LGWIN 10
#define ZCC_BROTLI_MAX_LGWIN 24
#define ZCC_BROTLI_MODE_GENERIC 0
#define ZCC_BROTLI_MODE_TEXT 1
#define ZCC_BROTLI_MODE_FONT 2
#define ZCC_ZSTD_MIN_LEVEL 1
#define ZCC_ZSTD_MAX_LEVEL 22
#define ZCC_ZSTD_DEFAULT_LEVEL (-1)
#define ZCC_ZSTD_MIN_WINDOW_LOG 10
#define ZCC_ZSTD_MAX_WINDOW_LOG 31

typedef struct zcc_handle {
    int codec;
    int mode;
    int level;
    int p1;
    int p2;
    int initialized;
    int finish_requested;
    int finished;
    int failed;
    int failure_code;
    union {
        z_stream z;
        struct {
            BrotliEncoderState* enc;
            BrotliDecoderState* dec;
        } br;
        struct {
            ZSTD_CCtx* cctx;
            ZSTD_DCtx* dctx;
        } zs;
    } u;
} zcc_handle;

static ZCC_THREAD_LOCAL int zcc_tls_error = ZCC_OK;

static int zcc_set_last_error(int code)
{
    zcc_tls_error = code;
    return code;
}

static int zcc_zlib_error(int zret, int decoding)
{
    if (zret == Z_MEM_ERROR) {
        return ZCC_ERR_ALLOC;
    }
    if (decoding && (zret == Z_DATA_ERROR || zret == Z_NEED_DICT)) {
        return ZCC_ERR_CORRUPT_DATA;
    }
    return ZCC_ERR_CODEC;
}

static int zcc_brotli_decode_error(BrotliDecoderErrorCode code)
{
    switch (code) {
    case BROTLI_DECODER_ERROR_ALLOC_CONTEXT_MODES:
    case BROTLI_DECODER_ERROR_ALLOC_TREE_GROUPS:
    case BROTLI_DECODER_ERROR_ALLOC_CONTEXT_MAP:
    case BROTLI_DECODER_ERROR_ALLOC_RING_BUFFER_1:
    case BROTLI_DECODER_ERROR_ALLOC_RING_BUFFER_2:
    case BROTLI_DECODER_ERROR_ALLOC_BLOCK_TYPE_TREES:
        return ZCC_ERR_ALLOC;
    case BROTLI_DECODER_ERROR_INVALID_ARGUMENTS:
    case BROTLI_DECODER_ERROR_UNREACHABLE:
        return ZCC_ERR_INTERNAL;
    default:
        return ZCC_ERR_CORRUPT_DATA;
    }
}

static void zcc_cleanup_codec(zcc_handle* h)
{
    switch (h->codec) {
    case ZCC_CODEC_DEFLATE_RAW:
        if (h->u.z.state != NULL) {
            if (h->mode == ZCC_MODE_ENCODE) {
                (void)deflateEnd(&h->u.z);
            } else {
                (void)inflateEnd(&h->u.z);
            }
        }
        break;
    case ZCC_CODEC_BROTLI:
        if (h->u.br.enc != NULL) {
            BrotliEncoderDestroyInstance(h->u.br.enc);
        }
        if (h->u.br.dec != NULL) {
            BrotliDecoderDestroyInstance(h->u.br.dec);
        }
        break;
    case ZCC_CODEC_ZSTD:
        if (h->u.zs.cctx != NULL) {
            (void)ZSTD_freeCCtx(h->u.zs.cctx);
        }
        if (h->u.zs.dctx != NULL) {
            (void)ZSTD_freeDCtx(h->u.zs.dctx);
        }
        break;
    default:
        break;
    }

    memset(&h->u, 0, sizeof(h->u));
    h->initialized = 0;
}

static int zcc_init_zstd_encoder(zcc_handle* h)
{
    ZSTD_CCtx* cctx = h->u.zs.cctx;
    int zlevel = (h->level == ZCC_ZSTD_DEFAULT_LEVEL)
                     ? ZSTD_CLEVEL_DEFAULT
                     : h->level;
    size_t zr;

    zr = ZSTD_CCtx_setParameter(cctx, ZSTD_c_compressionLevel, zlevel);
    if (ZSTD_isError(zr)) {
        return ZCC_ERR_CODEC_INIT;
    }
    zr = ZSTD_CCtx_setParameter(cctx, ZSTD_c_checksumFlag, 0);
    if (ZSTD_isError(zr)) {
        return ZCC_ERR_CODEC_INIT;
    }
    zr = ZSTD_CCtx_setParameter(cctx, ZSTD_c_nbWorkers, 0);
    if (ZSTD_isError(zr)) {
        return ZCC_ERR_CODEC_INIT;
    }
    zr = ZSTD_CCtx_setParameter(cctx, ZSTD_c_contentSizeFlag, 0);
    if (ZSTD_isError(zr)) {
        return ZCC_ERR_CODEC_INIT;
    }
    if (h->p1 != 0) {
        zr = ZSTD_CCtx_setParameter(cctx, ZSTD_c_windowLog, h->p1);
        if (ZSTD_isError(zr)) {
            return ZCC_ERR_CODEC_INIT;
        }
    }
    return ZCC_OK;
}

static int zcc_init_codec(zcc_handle* h)
{
    switch (h->codec) {
    case ZCC_CODEC_DEFLATE_RAW:
        memset(&h->u.z, 0, sizeof(h->u.z));
        if (h->mode == ZCC_MODE_ENCODE) {
            int zr = deflateInit2(&h->u.z, h->level, Z_DEFLATED,
                                  ZCC_DEFLATE_WINDOW_BITS,
                                  ZCC_DEFLATE_MEM_LEVEL, Z_DEFAULT_STRATEGY);
            if (zr != Z_OK) {
                return zcc_zlib_error(zr, 0);
            }
        } else {
            int zr = inflateInit2(&h->u.z, ZCC_DEFLATE_WINDOW_BITS);
            if (zr != Z_OK) {
                return zcc_zlib_error(zr, 0);
            }
        }
        break;

    case ZCC_CODEC_BROTLI:
        if (h->mode == ZCC_MODE_ENCODE) {
            h->u.br.enc = BrotliEncoderCreateInstance(NULL, NULL, NULL);
            if (h->u.br.enc == NULL) {
                return ZCC_ERR_ALLOC;
            }
            if (!BrotliEncoderSetParameter(h->u.br.enc, BROTLI_PARAM_QUALITY,
                                           (uint32_t)h->level) ||
                !BrotliEncoderSetParameter(h->u.br.enc, BROTLI_PARAM_LGWIN,
                                           (uint32_t)h->p1) ||
                !BrotliEncoderSetParameter(h->u.br.enc, BROTLI_PARAM_MODE,
                                           (uint32_t)h->p2)) {
                return ZCC_ERR_CODEC_INIT;
            }
        } else {
            h->u.br.dec = BrotliDecoderCreateInstance(NULL, NULL, NULL);
            if (h->u.br.dec == NULL) {
                return ZCC_ERR_ALLOC;
            }
        }
        break;

    case ZCC_CODEC_ZSTD:
        if (h->mode == ZCC_MODE_ENCODE) {
            h->u.zs.cctx = ZSTD_createCCtx();
            if (h->u.zs.cctx == NULL) {
                return ZCC_ERR_ALLOC;
            }
            {
                int err = zcc_init_zstd_encoder(h);
                if (err != ZCC_OK) {
                    return err;
                }
            }
        } else {
            h->u.zs.dctx = ZSTD_createDCtx();
            if (h->u.zs.dctx == NULL) {
                return ZCC_ERR_ALLOC;
            }
            if (h->p1 != 0) {
                size_t zr = ZSTD_DCtx_setParameter(
                    h->u.zs.dctx, ZSTD_d_windowLogMax, h->p1);
                if (ZSTD_isError(zr)) {
                    return ZCC_ERR_CODEC_INIT;
                }
            }
        }
        break;

    default:
        return ZCC_ERR_INVALID_CODEC;
    }

    h->initialized = 1;
    return ZCC_OK;
}

static int zcc_create_error(int* err, int code)
{
    zcc_set_last_error(code);
    if (err != NULL) {
        *err = code;
    }
    return code;
}

static int zcc_validate_create(int codec, int mode, int level, int p1, int p2)
{
    switch (codec) {
    case ZCC_CODEC_DEFLATE_RAW:
        if (mode == ZCC_MODE_ENCODE &&
            (level < ZCC_DEFLATE_MIN_LEVEL || level > ZCC_DEFLATE_MAX_LEVEL)) {
            return ZCC_ERR_INVALID_LEVEL;
        }
        break;

    case ZCC_CODEC_BROTLI:
        if (mode == ZCC_MODE_ENCODE) {
            if (level < ZCC_BROTLI_MIN_QUALITY ||
                level > ZCC_BROTLI_MAX_QUALITY) {
                return ZCC_ERR_INVALID_LEVEL;
            }
            if (p1 < ZCC_BROTLI_MIN_LGWIN || p1 > ZCC_BROTLI_MAX_LGWIN) {
                return ZCC_ERR_INVALID_PARAM;
            }
            if (p2 < ZCC_BROTLI_MODE_GENERIC || p2 > ZCC_BROTLI_MODE_FONT) {
                return ZCC_ERR_INVALID_PARAM;
            }
        }
        break;

    case ZCC_CODEC_ZSTD:
        if (mode == ZCC_MODE_ENCODE) {
            if (!(level == ZCC_ZSTD_DEFAULT_LEVEL ||
                  (level >= ZCC_ZSTD_MIN_LEVEL &&
                   level <= ZCC_ZSTD_MAX_LEVEL))) {
                return ZCC_ERR_INVALID_LEVEL;
            }
            if (p1 != 0 &&
                (p1 < ZCC_ZSTD_MIN_WINDOW_LOG ||
                 p1 > ZCC_ZSTD_MAX_WINDOW_LOG)) {
                return ZCC_ERR_INVALID_PARAM;
            }
        } else {
            if (p1 != 0 &&
                (p1 < ZCC_ZSTD_MIN_WINDOW_LOG ||
                 p1 > ZCC_ZSTD_MAX_WINDOW_LOG)) {
                return ZCC_ERR_INVALID_PARAM;
            }
        }
        break;

    default:
        return ZCC_ERR_INVALID_CODEC;
    }
    return ZCC_OK;
}

static int zcc_step_fail(zcc_handle* h, zcc_result* res, int code)
{
    h->failed = 1;
    h->failure_code = code;
    res->error = code;
    zcc_set_last_error(code);
    return ZCC_FLAG_ERROR;
}

static int zcc_finish_step(zcc_handle* h, zcc_result* res, size_t out_cap)
{
    res->error = 0;
    if (h->finished) {
        return ZCC_FLAG_FINISHED;
    }
    if (res->produced == out_cap) {
        return ZCC_FLAG_OUTPUT_FULL;
    }
    return ZCC_FLAG_NEEDS_INPUT;
}

static int zcc_step_deflate_encode(zcc_handle* h, const unsigned char* in,
                                   size_t in_len, unsigned char* out,
                                   size_t out_cap, zcc_result* res)
{
    z_stream* s = &h->u.z;
    size_t in_pos = 0;
    size_t out_pos = 0;
    int flush = h->finish_requested ? Z_FINISH : Z_NO_FLUSH;

    for (;;) {
        size_t in_left = in_len - in_pos;
        size_t out_left = out_cap - out_pos;
        uInt in_chunk =
            (uInt)(in_left > (size_t)UINT_MAX ? (size_t)UINT_MAX : in_left);
        uInt out_chunk =
            (uInt)(out_left > (size_t)UINT_MAX ? (size_t)UINT_MAX : out_left);
        size_t used;
        size_t made;
        int zret;

        s->next_in = (Bytef*)(in + in_pos);
        s->avail_in = in_chunk;
        s->next_out = out + out_pos;
        s->avail_out = out_chunk;

        zret = deflate(s, flush);
        used = (size_t)in_chunk - (size_t)s->avail_in;
        made = (size_t)out_chunk - (size_t)s->avail_out;
        in_pos += used;
        out_pos += made;

        if (zret == Z_STREAM_END) {
            h->finished = 1;
            break;
        }
        if (zret != Z_OK && zret != Z_BUF_ERROR) {
            res->consumed = in_pos;
            res->produced = out_pos;
            return zcc_step_fail(h, res, zcc_zlib_error(zret, 0));
        }
        if (out_pos == out_cap) {
            break;
        }
        if (in_pos == in_len) {
            if (!h->finish_requested) {
                break;
            }
            if (zret == Z_BUF_ERROR || (used == 0 && made == 0)) {
                res->consumed = in_pos;
                res->produced = out_pos;
                return zcc_step_fail(h, res, ZCC_ERR_CODEC);
            }
            continue;
        }
        if (zret == Z_BUF_ERROR || (used == 0 && made == 0)) {
            res->consumed = in_pos;
            res->produced = out_pos;
            return zcc_step_fail(h, res, ZCC_ERR_CODEC);
        }
    }

    res->consumed = in_pos;
    res->produced = out_pos;
    return zcc_finish_step(h, res, out_cap);
}

static int zcc_step_deflate_decode(zcc_handle* h, const unsigned char* in,
                                   size_t in_len, unsigned char* out,
                                   size_t out_cap, zcc_result* res)
{
    z_stream* s = &h->u.z;
    size_t in_pos = 0;
    size_t out_pos = 0;

    for (;;) {
        size_t in_left = in_len - in_pos;
        size_t out_left = out_cap - out_pos;
        uInt in_chunk =
            (uInt)(in_left > (size_t)UINT_MAX ? (size_t)UINT_MAX : in_left);
        uInt out_chunk =
            (uInt)(out_left > (size_t)UINT_MAX ? (size_t)UINT_MAX : out_left);
        size_t used;
        size_t made;
        int zret;

        s->next_in = (Bytef*)(in + in_pos);
        s->avail_in = in_chunk;
        s->next_out = out + out_pos;
        s->avail_out = out_chunk;

        zret = inflate(s, Z_NO_FLUSH);
        used = (size_t)in_chunk - (size_t)s->avail_in;
        made = (size_t)out_chunk - (size_t)s->avail_out;
        in_pos += used;
        out_pos += made;

        if (zret == Z_STREAM_END) {
            h->finished = 1;
            break;
        }
        if (zret != Z_OK && zret != Z_BUF_ERROR) {
            res->consumed = in_pos;
            res->produced = out_pos;
            return zcc_step_fail(h, res, zcc_zlib_error(zret, 1));
        }
        if (out_pos == out_cap) {
            break;
        }
        if (in_pos == in_len) {
            if (h->finish_requested) {
                res->consumed = in_pos;
                res->produced = out_pos;
                return zcc_step_fail(h, res, ZCC_ERR_TRUNCATED);
            }
            break;
        }
        if (zret == Z_BUF_ERROR || (used == 0 && made == 0)) {
            res->consumed = in_pos;
            res->produced = out_pos;
            return zcc_step_fail(h, res, ZCC_ERR_CORRUPT_DATA);
        }
    }

    res->consumed = in_pos;
    res->produced = out_pos;
    return zcc_finish_step(h, res, out_cap);
}

static int zcc_step_brotli_encode(zcc_handle* h, const unsigned char* in,
                                  size_t in_len, unsigned char* out,
                                  size_t out_cap, zcc_result* res)
{
    const uint8_t* next_in = in;
    uint8_t* next_out = out;
    size_t avail_in = in_len;
    size_t avail_out = out_cap;
    BrotliEncoderOperation op = h->finish_requested
                                    ? BROTLI_OPERATION_FINISH
                                    : BROTLI_OPERATION_PROCESS;

    for (;;) {
        size_t prev_in = avail_in;
        size_t prev_out = avail_out;

        if (!BrotliEncoderCompressStream(h->u.br.enc, op, &avail_in, &next_in,
                                         &avail_out, &next_out, NULL)) {
            res->consumed = in_len - avail_in;
            res->produced = out_cap - avail_out;
            return zcc_step_fail(h, res, ZCC_ERR_CODEC);
        }

        if (BrotliEncoderIsFinished(h->u.br.enc)) {
            h->finished = 1;
            break;
        }
        if (avail_out == 0) {
            break;
        }
        if (!h->finish_requested && avail_in == 0) {
            break;
        }
        if (avail_in == prev_in && avail_out == prev_out) {
            res->consumed = in_len - avail_in;
            res->produced = out_cap - avail_out;
            return zcc_step_fail(h, res, ZCC_ERR_CODEC);
        }
    }

    res->consumed = in_len - avail_in;
    res->produced = out_cap - avail_out;
    return zcc_finish_step(h, res, out_cap);
}

static int zcc_step_brotli_decode(zcc_handle* h, const unsigned char* in,
                                  size_t in_len, unsigned char* out,
                                  size_t out_cap, zcc_result* res)
{
    const uint8_t* next_in = in;
    uint8_t* next_out = out;
    size_t avail_in = in_len;
    size_t avail_out = out_cap;

    for (;;) {
        size_t prev_in = avail_in;
        size_t prev_out = avail_out;
        BrotliDecoderResult br = BrotliDecoderDecompressStream(
            h->u.br.dec, &avail_in, &next_in, &avail_out, &next_out, NULL);

        if (br == BROTLI_DECODER_RESULT_ERROR) {
            int code = zcc_brotli_decode_error(
                BrotliDecoderGetErrorCode(h->u.br.dec));
            res->consumed = in_len - avail_in;
            res->produced = out_cap - avail_out;
            return zcc_step_fail(h, res, code);
        }
        if (br == BROTLI_DECODER_RESULT_SUCCESS) {
            h->finished = 1;
            break;
        }
        if (br == BROTLI_DECODER_RESULT_NEEDS_MORE_OUTPUT) {
            if (avail_out == 0) {
                break;
            }
            if (avail_in == prev_in && avail_out == prev_out) {
                res->consumed = in_len - avail_in;
                res->produced = out_cap - avail_out;
                return zcc_step_fail(h, res, ZCC_ERR_INTERNAL);
            }
            continue;
        }

        /* BROTLI_DECODER_RESULT_NEEDS_MORE_INPUT */
        if (avail_in != 0) {
            if (avail_in == prev_in && avail_out == prev_out) {
                res->consumed = in_len - avail_in;
                res->produced = out_cap - avail_out;
                return zcc_step_fail(h, res, ZCC_ERR_INTERNAL);
            }
            continue;
        }
        if (h->finish_requested) {
            res->consumed = in_len - avail_in;
            res->produced = out_cap - avail_out;
            return zcc_step_fail(h, res, ZCC_ERR_TRUNCATED);
        }
        break;
    }

    res->consumed = in_len - avail_in;
    res->produced = out_cap - avail_out;
    return zcc_finish_step(h, res, out_cap);
}

static int zcc_step_zstd_encode(zcc_handle* h, const unsigned char* in,
                                size_t in_len, unsigned char* out,
                                size_t out_cap, zcc_result* res)
{
    size_t in_pos = 0;
    size_t out_pos = 0;
    ZSTD_EndDirective directive =
        h->finish_requested ? ZSTD_e_end : ZSTD_e_continue;

    for (;;) {
        ZSTD_inBuffer zin;
        ZSTD_outBuffer zout;
        size_t zr;

        zin.src = in + in_pos;
        zin.size = in_len - in_pos;
        zin.pos = 0;
        zout.dst = out + out_pos;
        zout.size = out_cap - out_pos;
        zout.pos = 0;

        zr = ZSTD_compressStream2(h->u.zs.cctx, &zout, &zin, directive);
        in_pos += zin.pos;
        out_pos += zout.pos;

        if (ZSTD_isError(zr)) {
            res->consumed = in_pos;
            res->produced = out_pos;
            return zcc_step_fail(h, res, ZCC_ERR_CODEC);
        }

        if (h->finish_requested) {
            if (zr == 0) {
                h->finished = 1;
                break;
            }
            if (out_pos == out_cap) {
                break;
            }
            if (zin.pos == 0 && zout.pos == 0) {
                res->consumed = in_pos;
                res->produced = out_pos;
                return zcc_step_fail(h, res, ZCC_ERR_CODEC);
            }
        } else {
            if (in_pos == in_len) {
                break;
            }
            if (out_pos == out_cap) {
                break;
            }
            if (zin.pos == 0 && zout.pos == 0) {
                res->consumed = in_pos;
                res->produced = out_pos;
                return zcc_step_fail(h, res, ZCC_ERR_CODEC);
            }
        }
    }

    res->consumed = in_pos;
    res->produced = out_pos;
    return zcc_finish_step(h, res, out_cap);
}

static int zcc_step_zstd_decode(zcc_handle* h, const unsigned char* in,
                                size_t in_len, unsigned char* out,
                                size_t out_cap, zcc_result* res)
{
    size_t in_pos = 0;
    size_t out_pos = 0;

    for (;;) {
        ZSTD_inBuffer zin;
        ZSTD_outBuffer zout;
        size_t zr;

        zin.src = in + in_pos;
        zin.size = in_len - in_pos;
        zin.pos = 0;
        zout.dst = out + out_pos;
        zout.size = out_cap - out_pos;
        zout.pos = 0;

        zr = ZSTD_decompressStream(h->u.zs.dctx, &zout, &zin);
        in_pos += zin.pos;
        out_pos += zout.pos;

        if (ZSTD_isError(zr)) {
            res->consumed = in_pos;
            res->produced = out_pos;
            return zcc_step_fail(h, res, ZCC_ERR_CORRUPT_DATA);
        }
        if (zr == 0) {
            h->finished = 1;
            break;
        }
        if (out_pos == out_cap) {
            break;
        }
        if (in_pos == in_len) {
            if (h->finish_requested) {
                res->consumed = in_pos;
                res->produced = out_pos;
                return zcc_step_fail(h, res, ZCC_ERR_TRUNCATED);
            }
            break;
        }
        if (zin.pos == 0 && zout.pos == 0) {
            res->consumed = in_pos;
            res->produced = out_pos;
            return zcc_step_fail(h, res, ZCC_ERR_CORRUPT_DATA);
        }
    }

    res->consumed = in_pos;
    res->produced = out_pos;
    return zcc_finish_step(h, res, out_cap);
}

ZCC_API void* zcc_create(int codec, int mode, int level, int p1, int p2,
                         int* err)
{
    zcc_handle* h;
    int code;

    if (err != NULL) {
        *err = ZCC_OK;
    }
    if (codec < ZCC_CODEC_DEFLATE_RAW || codec > ZCC_CODEC_ZSTD) {
        (void)zcc_create_error(err, ZCC_ERR_INVALID_CODEC);
        return NULL;
    }
    if (mode != ZCC_MODE_ENCODE && mode != ZCC_MODE_DECODE) {
        (void)zcc_create_error(err, ZCC_ERR_INVALID_MODE);
        return NULL;
    }
    code = zcc_validate_create(codec, mode, level, p1, p2);
    if (code != ZCC_OK) {
        (void)zcc_create_error(err, code);
        return NULL;
    }

    h = (zcc_handle*)calloc(1, sizeof(*h));
    if (h == NULL) {
        (void)zcc_create_error(err, ZCC_ERR_ALLOC);
        return NULL;
    }
    h->codec = codec;
    h->mode = mode;
    h->level = level;
    h->p1 = p1;
    h->p2 = p2;

    code = zcc_init_codec(h);
    if (code != ZCC_OK) {
        zcc_cleanup_codec(h);
        free(h);
        (void)zcc_create_error(err, code);
        return NULL;
    }

    zcc_set_last_error(ZCC_OK);
    return h;
}

ZCC_API int zcc_reset(void* handle)
{
    zcc_handle* h = (zcc_handle*)handle;
    int err = ZCC_OK;

    if (h == NULL) {
        return zcc_set_last_error(ZCC_ERR_INVALID_HANDLE);
    }

    switch (h->codec) {
    case ZCC_CODEC_DEFLATE_RAW: {
        int zr = (h->mode == ZCC_MODE_ENCODE)
                     ? deflateReset(&h->u.z)
                     : inflateReset(&h->u.z);
        if (zr != Z_OK) {
            err = zcc_zlib_error(zr, h->mode == ZCC_MODE_DECODE);
        }
        break;
    }
    case ZCC_CODEC_BROTLI:
        zcc_cleanup_codec(h);
        err = zcc_init_codec(h);
        break;
    case ZCC_CODEC_ZSTD: {
        size_t zr = (h->mode == ZCC_MODE_ENCODE)
                        ? ZSTD_CCtx_reset(h->u.zs.cctx,
                                          ZSTD_reset_session_only)
                        : ZSTD_DCtx_reset(h->u.zs.dctx,
                                          ZSTD_reset_session_only);
        if (ZSTD_isError(zr)) {
            err = ZCC_ERR_CODEC;
        }
        break;
    }
    default:
        err = ZCC_ERR_INVALID_CODEC;
        break;
    }

    h->finish_requested = 0;
    h->finished = 0;
    if (err != ZCC_OK) {
        h->failed = 1;
        h->failure_code = err;
        return zcc_set_last_error(err);
    }

    h->failed = 0;
    h->failure_code = 0;
    zcc_set_last_error(ZCC_OK);
    return ZCC_OK;
}

ZCC_API void zcc_destroy(void* handle)
{
    zcc_handle* h = (zcc_handle*)handle;
    if (h == NULL) {
        return;
    }
    zcc_cleanup_codec(h);
    free(h);
}

ZCC_API int zcc_last_error(void)
{
    return zcc_tls_error;
}

ZCC_API const char* zcc_error_string(int code)
{
    switch (code) {
    case ZCC_OK:
        return "ok";
    case ZCC_ERR_INVALID_HANDLE:
        return "invalid handle";
    case ZCC_ERR_INVALID_CODEC:
        return "invalid codec";
    case ZCC_ERR_INVALID_MODE:
        return "invalid mode";
    case ZCC_ERR_INVALID_LEVEL:
        return "invalid compression level";
    case ZCC_ERR_INVALID_PARAM:
        return "invalid codec parameter";
    case ZCC_ERR_INVALID_OP:
        return "invalid operation";
    case ZCC_ERR_INVALID_ARGUMENT:
        return "invalid argument";
    case ZCC_ERR_ALLOC:
        return "allocation failed";
    case ZCC_ERR_CODEC_INIT:
        return "codec initialization failed";
    case ZCC_ERR_CORRUPT_DATA:
        return "corrupt compressed data";
    case ZCC_ERR_TRUNCATED:
        return "truncated compressed data";
    case ZCC_ERR_CODEC:
        return "codec error";
    case ZCC_ERR_INTERNAL:
        return "internal error";
    default:
        return "unknown error";
    }
}

ZCC_API int zcc_step(void* handle, const unsigned char* in, size_t in_len,
                     unsigned char* out, size_t out_cap, int op,
                     zcc_result* res)
{
    static const unsigned char empty_in = 0;
    static unsigned char dummy_out = 0;
    zcc_handle* h = (zcc_handle*)handle;
    const unsigned char* in_ptr;
    unsigned char* out_ptr;
    int flags;

    if (res == NULL) {
        (void)zcc_set_last_error(ZCC_ERR_INVALID_ARGUMENT);
        return ZCC_FLAG_ERROR;
    }
    res->consumed = 0;
    res->produced = 0;
    res->error = 0;

    if (h == NULL) {
        res->error = zcc_set_last_error(ZCC_ERR_INVALID_HANDLE);
        return ZCC_FLAG_ERROR;
    }
    if (op != 0 && op != 1) {
        res->error = zcc_set_last_error(ZCC_ERR_INVALID_OP);
        return ZCC_FLAG_ERROR;
    }
    if (in == NULL && in_len != 0) {
        res->error = zcc_set_last_error(ZCC_ERR_INVALID_ARGUMENT);
        return ZCC_FLAG_ERROR;
    }
    if (out == NULL && out_cap != 0) {
        res->error = zcc_set_last_error(ZCC_ERR_INVALID_ARGUMENT);
        return ZCC_FLAG_ERROR;
    }
    if (h->failed) {
        res->error = zcc_set_last_error(h->failure_code != 0
                                            ? h->failure_code
                                            : ZCC_ERR_INTERNAL);
        return ZCC_FLAG_ERROR;
    }
    if (h->finished) {
        zcc_set_last_error(ZCC_OK);
        return ZCC_FLAG_FINISHED;
    }
    if (!h->initialized) {
        res->error = zcc_set_last_error(ZCC_ERR_CODEC_INIT);
        return ZCC_FLAG_ERROR;
    }

    if (op == 1) {
        h->finish_requested = 1;
    }
    in_ptr = (in_len != 0) ? in : &empty_in;
    out_ptr = (out_cap != 0) ? out : &dummy_out;

    switch (h->codec) {
    case ZCC_CODEC_DEFLATE_RAW:
        if (h->mode == ZCC_MODE_ENCODE) {
            flags = zcc_step_deflate_encode(h, in_ptr, in_len, out_ptr,
                                            out_cap, res);
        } else {
            flags = zcc_step_deflate_decode(h, in_ptr, in_len, out_ptr,
                                            out_cap, res);
        }
        break;
    case ZCC_CODEC_BROTLI:
        if (h->mode == ZCC_MODE_ENCODE) {
            flags = zcc_step_brotli_encode(h, in_ptr, in_len, out_ptr,
                                           out_cap, res);
        } else {
            flags = zcc_step_brotli_decode(h, in_ptr, in_len, out_ptr,
                                           out_cap, res);
        }
        break;
    case ZCC_CODEC_ZSTD:
        if (h->mode == ZCC_MODE_ENCODE) {
            flags = zcc_step_zstd_encode(h, in_ptr, in_len, out_ptr,
                                         out_cap, res);
        } else {
            flags = zcc_step_zstd_decode(h, in_ptr, in_len, out_ptr,
                                         out_cap, res);
        }
        break;
    default:
        flags = zcc_step_fail(h, res, ZCC_ERR_INVALID_CODEC);
        break;
    }

    if (flags != ZCC_FLAG_ERROR) {
        zcc_set_last_error(ZCC_OK);
    }
    return flags;
}
