#include "ziohttp_compress.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define SMOKE_PAYLOAD 16384
#define SMOKE_BUF 65536

static int encode_stream(int codec, int level, int p1, int p2,
                         const unsigned char* in, size_t inlen,
                         unsigned char* out, size_t* outlen)
{
    int err = 0;
    void* h = zcc_create(codec, ZCC_MODE_ENCODE, level, p1, p2, &err);
    if (!h) {
        fprintf(stderr, "create encoder failed: %d\n", err);
        return 1;
    }
    size_t inpos = 0, outpos = 0;
    zcc_result res;
    int flags = ZCC_FLAG_NEEDS_INPUT;
    int draining = 0;
    while (!draining || flags == ZCC_FLAG_OUTPUT_FULL) {
        memset(&res, 0, sizeof(res));
        size_t left = inlen - inpos;
        flags = zcc_step(h, in + inpos, left, out + outpos, SMOKE_BUF - outpos, 0, &res);
        if (flags == ZCC_FLAG_ERROR) {
            zcc_destroy(h);
            fprintf(stderr, "encode step failed: %d\n", res.error);
            return 1;
        }
        inpos += res.consumed;
        outpos += res.produced;
        if (flags == ZCC_FLAG_OUTPUT_FULL) {
            continue;
        }
        if (inpos == inlen) {
            if (draining && flags == ZCC_FLAG_NEEDS_INPUT) {
                break;
            }
            draining = 1;
        }
    }
    int finished = 0;
    while (!finished) {
        memset(&res, 0, sizeof(res));
        flags = zcc_step(h, in + inpos, 0, out + outpos, SMOKE_BUF - outpos, 1, &res);
        if (flags == ZCC_FLAG_ERROR) {
            zcc_destroy(h);
            fprintf(stderr, "encode finish failed: %d\n", res.error);
            return 1;
        }
        outpos += res.produced;
        if (flags == ZCC_FLAG_FINISHED) finished = 1;
        else if (flags == ZCC_FLAG_OUTPUT_FULL) continue;
        else if (res.produced == 0 && res.consumed == 0) {
            zcc_destroy(h);
            fprintf(stderr, "encode finish stalled\n");
            return 1;
        }
    }
    zcc_destroy(h);
    *outlen = outpos;
    return 0;
}

static int decode_stream(int codec, int window_log_max,
                         const unsigned char* in, size_t inlen,
                         unsigned char* out, size_t* outlen)
{
    int err = 0;
    void* h = zcc_create(codec, ZCC_MODE_DECODE, 0, window_log_max, 0, &err);
    if (!h) {
        fprintf(stderr, "create decoder failed: %d\n", err);
        return 1;
    }
    size_t inpos = 0, outpos = 0;
    zcc_result res;
    int flags = ZCC_FLAG_NEEDS_INPUT;
    while (flags != ZCC_FLAG_FINISHED) {
        memset(&res, 0, sizeof(res));
        size_t left = inlen - inpos;
        flags = zcc_step(h, in + inpos, left, out + outpos, SMOKE_BUF - outpos, 0, &res);
        if (flags == ZCC_FLAG_ERROR) {
            zcc_destroy(h);
            fprintf(stderr, "decode step failed: %d\n", res.error);
            return 1;
        }
        inpos += res.consumed;
        outpos += res.produced;
        if (flags == ZCC_FLAG_NEEDS_INPUT && inpos == inlen) {
            zcc_destroy(h);
            fprintf(stderr, "decode truncated\n");
            return 1;
        }
        if (flags == ZCC_FLAG_OUTPUT_FULL) continue;
        if (flags == ZCC_FLAG_NEEDS_INPUT && res.consumed == 0 && res.produced == 0) {
            zcc_destroy(h);
            fprintf(stderr, "decode stalled\n");
            return 1;
        }
    }
    if (inpos != inlen) {
        zcc_destroy(h);
        fprintf(stderr, "decode trailing bytes\n");
        return 1;
    }
    zcc_destroy(h);
    *outlen = outpos;
    return 0;
}

int main(void)
{
    unsigned char payload[SMOKE_PAYLOAD];
    unsigned char compressed[SMOKE_BUF];
    unsigned char decompressed[SMOKE_BUF];
    for (size_t i = 0; i < SMOKE_PAYLOAD; i++) {
        payload[i] = (unsigned char)('a' + (i % 26));
    }

    struct { int codec; int level; int p1; int p2; } cases[3] = {
        { ZCC_CODEC_DEFLATE_RAW, 6, 0, 0 },
        { ZCC_CODEC_BROTLI, 4, 22, 0 },
        { ZCC_CODEC_ZSTD, 3, 0, 0 },
    };
    for (int i = 0; i < 3; i++) {
        size_t clen = 0, dlen = 0;
        if (encode_stream(cases[i].codec, cases[i].level, cases[i].p1, cases[i].p2,
                          payload, SMOKE_PAYLOAD, compressed, &clen) != 0) {
            return 1;
        }
        if (decode_stream(cases[i].codec, 25, compressed, clen, decompressed, &dlen) != 0) {
            return 1;
        }
        if (dlen != SMOKE_PAYLOAD || memcmp(payload, decompressed, SMOKE_PAYLOAD) != 0) {
            fprintf(stderr, "roundtrip mismatch for codec %d\n", cases[i].codec);
            return 1;
        }
    }
    printf("NATIVE_COMPRESSION_SMOKE_OK\n");
    return 0;
}
