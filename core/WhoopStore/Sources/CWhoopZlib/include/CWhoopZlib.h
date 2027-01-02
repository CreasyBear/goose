#ifndef CWHOOP_ZLIB_H
#define CWHOOP_ZLIB_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Upper bound on compressed size for `srcLen` input bytes (RFC 1950 zlib stream).
size_t whoop_zlib_compress_bound(size_t srcLen);

/// Compress `src[0..<srcLen]` into `dst[0..<*dstLen]` at zlib `level` (0..9, default 6).
/// On success returns 0 (`Z_OK`) and updates `*dstLen` to the compressed byte count.
int whoop_zlib_compress(const uint8_t *src, size_t srcLen, uint8_t *dst, size_t *dstLen, int level);

/// Decompress RFC 1950 zlib stream `src[0..<srcLen]` into `dst[0..<*dstLen]`.
/// On success returns 0 (`Z_OK`) and updates `*dstLen` to the decompressed byte count.
int whoop_zlib_uncompress(const uint8_t *src, size_t srcLen, uint8_t *dst, size_t *dstLen);

#ifdef __cplusplus
}
#endif

#endif
