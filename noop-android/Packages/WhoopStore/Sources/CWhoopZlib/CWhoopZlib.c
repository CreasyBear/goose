#include "CWhoopZlib.h"
#include <zlib.h>

size_t whoop_zlib_compress_bound(size_t srcLen) {
    return (size_t)compressBound((uLong)srcLen);
}

int whoop_zlib_compress(const uint8_t *src, size_t srcLen, uint8_t *dst, size_t *dstLen, int level) {
    uLongf outLen = (uLongf)(*dstLen);
    int rc = compress2((Bytef *)dst, &outLen, (const Bytef *)src, (uLong)srcLen, level);
    *dstLen = (size_t)outLen;
    return rc;
}

int whoop_zlib_uncompress(const uint8_t *src, size_t srcLen, uint8_t *dst, size_t *dstLen) {
    uLongf outLen = (uLongf)(*dstLen);
    int rc = uncompress((Bytef *)dst, &outLen, (const Bytef *)src, (uLong)srcLen);
    *dstLen = (size_t)outLen;
    return rc;
}
