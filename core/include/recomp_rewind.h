#ifndef RECOMP_REWIND_H
#define RECOMP_REWIND_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "gbrt.h"
#include "recomp_snapshot.h"

#ifdef __cplusplus
extern "C" {
#endif

#define RECOMP_REWIND_THUMB_WIDTH     80u
#define RECOMP_REWIND_THUMB_HEIGHT    72u
#define RECOMP_REWIND_THUMB_PIXELS    (RECOMP_REWIND_THUMB_WIDTH * RECOMP_REWIND_THUMB_HEIGHT)
#define RECOMP_REWIND_THUMB_BYTES     (RECOMP_REWIND_THUMB_PIXELS * sizeof(uint16_t))

#define RECOMP_REWIND_DEFAULT_SLOTS       120u
#define RECOMP_REWIND_DEFAULT_MAX_BYTES   (16u * 1024u * 1024u) /* 16 MiB compressed state cap */
#define RECOMP_REWIND_DEFAULT_CADENCE     30u                    /* 30 frames (~0.5 s) */

typedef struct RecompRewindEntry {
    uint64_t frame_number;        /* Monotonic guest frame counter */
    uint64_t elapsed_ms;          /* Timestamp label for filmstrip UI */
    uint8_t* state_blob;          /* Compressed RecompStateHeader + payload */
    uint32_t state_size;
    uint16_t thumb_rgb565[RECOMP_REWIND_THUMB_PIXELS];
} RecompRewindEntry;

typedef struct RecompRewindRing {
    RecompRewindEntry* entries;   /* Circular array of size max_slots */
    uint32_t max_slots;
    uint32_t head;                /* Index of oldest valid entry */
    uint32_t count;               /* Number of valid entries [0..max_slots] */
    size_t total_state_bytes;     /* Exact sum of state_size across valid entries */
    size_t max_state_bytes;       /* Hard byte budget for compressed state blobs */
    uint32_t capture_cadence;     /* Frames between automatic captures (e.g. 15, 30, 60) */
} RecompRewindRing;

/* Initialize a rewind ring with pre-allocated entry + thumbnail slab.
 * Pass 0 for max_slots / max_state_bytes / capture_cadence to use defaults. */
bool recomp_rewind_init(
    RecompRewindRing* ring,
    uint32_t max_slots,
    size_t max_state_bytes,
    uint32_t capture_cadence);

/* Free all state blobs and the entry slab. Safe to call on zeroed/already-freed ring. */
void recomp_rewind_free(RecompRewindRing* ring);

/* Clear all stored entries while keeping the allocated entry slab and configuration. */
void recomp_rewind_clear(RecompRewindRing* ring);

/* Update automatic capture cadence (clamped to >= 1). */
void recomp_rewind_set_cadence(RecompRewindRing* ring, uint32_t capture_cadence);

/* 2x2 box-filter downsample from 160x144 RGBA8888 to 80x72 RGB565. */
void recomp_rewind_downsample_rgba_to_rgb565(
    const uint8_t* src_rgba_160x144,
    uint16_t* dst_rgb565_80x72);

/* Push a pre-serialized snapshot blob and optional 80x72 RGB565 thumbnail.
 * Evicts oldest entries as needed to satisfy max_slots and max_state_bytes.
 * Rejects oversized blobs (state_size > max_state_bytes) without modifying existing entries.
 * Copies state_blob internally. */
bool recomp_rewind_push_raw(
    RecompRewindRing* ring,
    uint64_t frame_number,
    uint64_t elapsed_ms,
    const uint8_t* state_blob,
    uint32_t state_size,
    const uint16_t* thumb_rgb565);

/* Capture a compressed snapshot directly from ctx + 160x144 RGBA framebuffer and push it. */
bool recomp_rewind_capture(
    RecompRewindRing* ring,
    const GBContext* ctx,
    uint64_t frame_number,
    uint64_t elapsed_ms,
    const uint8_t* frame_rgba_160x144,
    char* err_buf,
    size_t err_buf_size);

/* For a loader-verified, immutable ROM, reuse its SHA-256 on capture.
 * NULL hashes the ROM normally. Restore always validates the current bytes. */
bool recomp_rewind_capture_verified(
    RecompRewindRing* ring,
    const GBContext* ctx,
    const uint8_t verified_sha256[32],
    uint64_t frame_number,
    uint64_t elapsed_ms,
    const uint8_t* frame_rgba_160x144,
    char* err_buf,
    size_t err_buf_size);

/* Number of valid entries currently in the ring. */
uint32_t recomp_rewind_count(const RecompRewindRing* ring);

/* Access an entry by logical index from oldest (0) to newest (count - 1).
 * Returns NULL if out of range. */
const RecompRewindEntry* recomp_rewind_get(const RecompRewindRing* ring, uint32_t index_from_oldest);

/* Validate and restore the entry at index_from_oldest into ctx.
 * On success, truncates all forward entries strictly newer than index_from_oldest
 * so resuming from an earlier point cleanly discards abandoned future history.
 * On failure, neither ctx nor the ring is modified. */
RecompSnapshotStatus recomp_rewind_restore_and_truncate(
    RecompRewindRing* ring,
    GBContext* ctx,
    uint32_t index_from_oldest,
    char* err_buf,
    size_t err_buf_size);

#ifdef __cplusplus
}
#endif

#endif /* RECOMP_REWIND_H */
