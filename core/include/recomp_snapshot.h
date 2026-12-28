#ifndef RECOMP_SNAPSHOT_H
#define RECOMP_SNAPSHOT_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "gbrt.h"

#ifdef __cplusplus
extern "C" {
#endif

#define RECOMP_STATE_MAGIC               "RBSTATE\0"
#define RECOMP_STATE_VERSION             1u
#define RECOMP_STATE_ENDIAN              0x01020304u
#define RECOMP_STATE_RUNTIME_ABI_VERSION 1u
#define RECOMP_STATE_CODEC_ZLIB          1u

typedef enum RecompSnapshotStatus {
    RECOMP_SNAPSHOT_OK                    =  0,
    RECOMP_SNAPSHOT_ERR_INVALID_ARG       = -1,
    RECOMP_SNAPSHOT_ERR_OOM               = -2,
    RECOMP_SNAPSHOT_ERR_TRUNCATED         = -3,
    RECOMP_SNAPSHOT_ERR_TRAILING_DATA     = -4,
    RECOMP_SNAPSHOT_ERR_BAD_MAGIC         = -5,
    RECOMP_SNAPSHOT_ERR_BAD_ENDIAN        = -6,
    RECOMP_SNAPSHOT_ERR_BAD_HEADER_SIZE   = -7,
    RECOMP_SNAPSHOT_ERR_FORMAT_VERSION    = -8,
    RECOMP_SNAPSHOT_ERR_RUNTIME_ABI       = -9,
    RECOMP_SNAPSHOT_ERR_BUILD_FLAGS       = -10,
    RECOMP_SNAPSHOT_ERR_UNSUPPORTED_CODEC = -11,
    RECOMP_SNAPSHOT_ERR_ROM_MISMATCH      = -12,
    RECOMP_SNAPSHOT_ERR_ROM_SIZE_MISMATCH = -13,
    RECOMP_SNAPSHOT_ERR_HARDWARE_MODE     = -14,
    RECOMP_SNAPSHOT_ERR_CGB_COMPAT_MODE   = -15,
    RECOMP_SNAPSHOT_ERR_BIOS_MISMATCH     = -16,
    RECOMP_SNAPSHOT_ERR_SECTION_SIZE      = -17,
    RECOMP_SNAPSHOT_ERR_DECOMPRESS        = -18,
    RECOMP_SNAPSHOT_ERR_CRC_MISMATCH      = -19,
    RECOMP_SNAPSHOT_ERR_INVALID_STATE     = -20,
    RECOMP_SNAPSHOT_ERR_APU_FAILED        = -21,
} RecompSnapshotStatus;

typedef struct RecompStateHeader {
    uint8_t  magic[8];             /* "RBSTATE\0" */
    uint32_t format_version;       /* RECOMP_STATE_VERSION */
    uint32_t endian_marker;        /* 0x01020304u */
    uint32_t header_size;          /* sizeof(RecompStateHeader) */
    uint32_t runtime_abi_version;  /* RECOMP_STATE_RUNTIME_ABI_VERSION */
    uint32_t gbrt_build_flags;     /* Must match RECOMP_GBRT_BUILD_FLAGS */
    uint32_t compression_codec;    /* 1 = zlib (deflate/Z_BEST_SPEED) */

    /* Cartridge & Hardware Compatibility Keys (ALL validated before load) */
    uint8_t  rom_sha256[32];       /* Exact SHA-256 of loaded ROM */
    uint64_t rom_size;
    uint8_t  hardware_mode;        /* GBModel: DMG / CGB / SGB */
    uint8_t  cgb_compat_mode;      /* 0 or 1 */
    uint8_t  bios_enabled;         /* 0 or 1 */
    uint8_t  bios_active;          /* 1 if boot ROM still mapped */
    uint8_t  bios_sha256[32];      /* Zeroes if bios_enabled == 0 */

    /* Section Byte Sizes (uncompressed payload concatenation order) */
    uint32_t core_state_size;
    uint32_t eram_size;
    uint32_t wram_size;            /* 32,768 B (8 banks) */
    uint32_t vram_size;            /* 16,384 B (2 banks) */
    uint32_t oam_size;             /* 160 B */
    uint32_t hram_size;            /* 127 B */
    uint32_t io_size;              /* 129 B */
    uint32_t ppu_size;             /* sizeof(GBPPU) */
    uint32_t apu_size;             /* gb_audio_state_size() */

    uint32_t uncompressed_size;    /* Sum of all sections above */
    uint32_t compressed_size;      /* Payload length following header */
    uint32_t payload_crc32;        /* CRC32 over uncompressed payload */
} RecompStateHeader;

/* Capture a compressed, CRC32-verified snapshot of ctx into a heap-allocated buffer.
 * Caller must free *out_buf with recomp_snapshot_free(). */
RecompSnapshotStatus recomp_snapshot_capture(
    const GBContext* ctx,
    uint8_t** out_buf,
    size_t* out_size,
    char* err_buf,
    size_t err_buf_size);

/* Validate and atomically restore a snapshot into ctx.
 * On any error, ctx is left 100% unmodified and a specific error code is returned. */
RecompSnapshotStatus recomp_snapshot_restore(
    GBContext* ctx,
    const uint8_t* data,
    size_t size,
    char* err_buf,
    size_t err_buf_size);

void recomp_snapshot_free(uint8_t* buf);

const char* recomp_snapshot_status_string(RecompSnapshotStatus status);

uint32_t recomp_crc32(const uint8_t* data, size_t len);

#ifdef __cplusplus
}
#endif

#endif /* RECOMP_SNAPSHOT_H */
