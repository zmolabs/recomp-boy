#include "recomp_rewind.h"
#include "recomp_snapshot_internal.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void set_err(char* buf, size_t size, const char* msg) {
    if (!buf || size == 0) return;
    snprintf(buf, size, "%s", msg ? msg : "");
}

static uint32_t ring_phys_index(const RecompRewindRing* ring, uint32_t index_from_oldest) {
    return (ring->head + index_from_oldest) % ring->max_slots;
}

static void evict_oldest_locked(RecompRewindRing* ring) {
    if (!ring || ring->count == 0) return;
    RecompRewindEntry* e = &ring->entries[ring->head];
    if (e->state_blob) {
        free(e->state_blob);
        e->state_blob = NULL;
    }
    if (ring->total_state_bytes >= e->state_size) {
        ring->total_state_bytes -= e->state_size;
    } else {
        ring->total_state_bytes = 0;
    }
    e->state_size = 0;
    e->frame_number = 0;
    e->elapsed_ms = 0;
    ring->head = (ring->head + 1u) % ring->max_slots;
    ring->count--;
}

bool recomp_rewind_init(
    RecompRewindRing* ring,
    uint32_t max_slots,
    size_t max_state_bytes,
    uint32_t capture_cadence) {
    if (!ring) return false;
    memset(ring, 0, sizeof(*ring));

    if (max_slots == 0) max_slots = RECOMP_REWIND_DEFAULT_SLOTS;
    if (max_state_bytes == 0) max_state_bytes = RECOMP_REWIND_DEFAULT_MAX_BYTES;
    if (capture_cadence == 0) capture_cadence = RECOMP_REWIND_DEFAULT_CADENCE;

    RecompRewindEntry* slab = (RecompRewindEntry*)calloc(max_slots, sizeof(RecompRewindEntry));
    if (!slab) return false;

    ring->entries = slab;
    ring->max_slots = max_slots;
    ring->head = 0;
    ring->count = 0;
    ring->total_state_bytes = 0;
    ring->max_state_bytes = max_state_bytes;
    ring->capture_cadence = capture_cadence;
    return true;
}

void recomp_rewind_clear(RecompRewindRing* ring) {
    if (!ring || !ring->entries) return;
    while (ring->count > 0) {
        evict_oldest_locked(ring);
    }
    ring->head = 0;
    ring->total_state_bytes = 0;
}

void recomp_rewind_free(RecompRewindRing* ring) {
    if (!ring) return;
    recomp_rewind_clear(ring);
    free(ring->entries);
    memset(ring, 0, sizeof(*ring));
}

void recomp_rewind_set_cadence(RecompRewindRing* ring, uint32_t capture_cadence) {
    if (!ring) return;
    ring->capture_cadence = capture_cadence > 0 ? capture_cadence : 1u;
}

void recomp_rewind_downsample_rgba_to_rgb565(
    const uint8_t* src_rgba_160x144,
    uint16_t* dst_rgb565_80x72) {
    if (!src_rgba_160x144 || !dst_rgb565_80x72) return;

    const uint32_t src_w = 160u;
    for (uint32_t y = 0; y < RECOMP_REWIND_THUMB_HEIGHT; ++y) {
        const uint32_t sy = y * 2u;
        const uint8_t* row0 = src_rgba_160x144 + (size_t)(sy * src_w) * 4u;
        const uint8_t* row1 = src_rgba_160x144 + (size_t)((sy + 1u) * src_w) * 4u;
        uint16_t* dst_row = dst_rgb565_80x72 + (size_t)(y * RECOMP_REWIND_THUMB_WIDTH);

        for (uint32_t x = 0; x < RECOMP_REWIND_THUMB_WIDTH; ++x) {
            const uint32_t sx = x * 2u;
            const uint8_t* p00 = row0 + (size_t)sx * 4u;
            const uint8_t* p01 = p00 + 4u;
            const uint8_t* p10 = row1 + (size_t)sx * 4u;
            const uint8_t* p11 = p10 + 4u;

            uint32_t r = ((uint32_t)p00[0] + p01[0] + p10[0] + p11[0] + 2u) >> 2;
            uint32_t g = ((uint32_t)p00[1] + p01[1] + p10[1] + p11[1] + 2u) >> 2;
            uint32_t b = ((uint32_t)p00[2] + p01[2] + p10[2] + p11[2] + 2u) >> 2;

            dst_row[x] = (uint16_t)(((r & 0xF8u) << 8) |
                                    ((g & 0xFCu) << 3) |
                                    ((b & 0xF8u) >> 3));
        }
    }
}

bool recomp_rewind_push_raw(
    RecompRewindRing* ring,
    uint64_t frame_number,
    uint64_t elapsed_ms,
    const uint8_t* state_blob,
    uint32_t state_size,
    const uint16_t* thumb_rgb565) {
    if (!ring || !ring->entries || ring->max_slots == 0 || !state_blob || state_size == 0) {
        return false;
    }

    /* Reject oversized single snapshot without disturbing existing ring entries. */
    if ((size_t)state_size > ring->max_state_bytes) {
        return false;
    }

    uint8_t* copy = (uint8_t*)malloc(state_size);
    if (!copy) return false;
    memcpy(copy, state_blob, state_size);

    /* Evict oldest entries to satisfy slot capacity and byte budget. */
    while (ring->count >= ring->max_slots) {
        evict_oldest_locked(ring);
    }
    while (ring->count > 0 && (ring->total_state_bytes + (size_t)state_size) > ring->max_state_bytes) {
        evict_oldest_locked(ring);
    }

    uint32_t phys = ring_phys_index(ring, ring->count);
    RecompRewindEntry* dst = &ring->entries[phys];
    dst->frame_number = frame_number;
    dst->elapsed_ms = elapsed_ms;
    dst->state_blob = copy;
    dst->state_size = state_size;
    if (thumb_rgb565) {
        memcpy(dst->thumb_rgb565, thumb_rgb565, RECOMP_REWIND_THUMB_BYTES);
    } else {
        memset(dst->thumb_rgb565, 0, RECOMP_REWIND_THUMB_BYTES);
    }

    ring->count++;
    ring->total_state_bytes += (size_t)state_size;
    return true;
}

bool recomp_rewind_capture(
    RecompRewindRing* ring,
    const GBContext* ctx,
    uint64_t frame_number,
    uint64_t elapsed_ms,
    const uint8_t* frame_rgba_160x144,
    char* err_buf,
    size_t err_buf_size) {
    return recomp_rewind_capture_verified(ring, ctx, NULL, frame_number, elapsed_ms,
                                          frame_rgba_160x144, err_buf, err_buf_size);
}

bool recomp_rewind_capture_verified(
    RecompRewindRing* ring,
    const GBContext* ctx,
    const uint8_t verified_sha256[32],
    uint64_t frame_number,
    uint64_t elapsed_ms,
    const uint8_t* frame_rgba_160x144,
    char* err_buf,
    size_t err_buf_size) {
    if (!ring || !ring->entries || !ctx) {
        set_err(err_buf, err_buf_size, "Invalid rewind capture arguments");
        return false;
    }

    uint8_t* blob = NULL;
    size_t blob_size = 0;
    RecompSnapshotStatus st = recomp_snapshot_capture_with_digest(
        ctx, verified_sha256, &blob, &blob_size, err_buf, err_buf_size);
    if (st != RECOMP_SNAPSHOT_OK) {
        return false;
    }
    if (blob_size > UINT32_MAX || blob_size > ring->max_state_bytes) {
        recomp_snapshot_free(blob);
        set_err(err_buf, err_buf_size, "Snapshot exceeds rewind byte budget");
        return false;
    }

    uint16_t thumb[RECOMP_REWIND_THUMB_PIXELS];
    if (frame_rgba_160x144) {
        recomp_rewind_downsample_rgba_to_rgb565(frame_rgba_160x144, thumb);
    } else {
        memset(thumb, 0, sizeof(thumb));
    }

    bool ok = recomp_rewind_push_raw(
        ring, frame_number, elapsed_ms, blob, (uint32_t)blob_size, thumb);
    recomp_snapshot_free(blob);
    if (!ok) {
        set_err(err_buf, err_buf_size, "Failed to insert rewind entry");
    }
    return ok;
}

uint32_t recomp_rewind_count(const RecompRewindRing* ring) {
    if (!ring || !ring->entries) return 0;
    return ring->count;
}

const RecompRewindEntry* recomp_rewind_get(const RecompRewindRing* ring, uint32_t index_from_oldest) {
    if (!ring || !ring->entries || index_from_oldest >= ring->count) return NULL;
    return &ring->entries[ring_phys_index(ring, index_from_oldest)];
}

RecompSnapshotStatus recomp_rewind_restore_and_truncate(
    RecompRewindRing* ring,
    GBContext* ctx,
    uint32_t index_from_oldest,
    char* err_buf,
    size_t err_buf_size) {
    if (!ring || !ring->entries || !ctx) {
        set_err(err_buf, err_buf_size, "Invalid rewind restore arguments");
        return RECOMP_SNAPSHOT_ERR_INVALID_ARG;
    }
    if (ring->count == 0 || index_from_oldest >= ring->count) {
        set_err(err_buf, err_buf_size, "Rewind slot index out of range");
        return RECOMP_SNAPSHOT_ERR_INVALID_ARG;
    }

    uint32_t target_phys = ring_phys_index(ring, index_from_oldest);
    RecompRewindEntry* target = &ring->entries[target_phys];
    if (!target->state_blob || target->state_size == 0) {
        set_err(err_buf, err_buf_size, "Rewind slot has empty snapshot");
        return RECOMP_SNAPSHOT_ERR_INVALID_STATE;
    }

    /* Validate and atomically restore BEFORE truncating forward history. */
    RecompSnapshotStatus st = recomp_snapshot_restore(
        ctx, target->state_blob, target->state_size, err_buf, err_buf_size);
    if (st != RECOMP_SNAPSHOT_OK) {
        return st;
    }

    /* Truncate all entries strictly newer than index_from_oldest. */
    for (uint32_t i = index_from_oldest + 1u; i < ring->count; ++i) {
        uint32_t phys = ring_phys_index(ring, i);
        RecompRewindEntry* e = &ring->entries[phys];
        if (e->state_blob) {
            free(e->state_blob);
            e->state_blob = NULL;
        }
        if (ring->total_state_bytes >= e->state_size) {
            ring->total_state_bytes -= e->state_size;
        } else {
            ring->total_state_bytes = 0;
        }
        e->state_size = 0;
        e->frame_number = 0;
        e->elapsed_ms = 0;
    }
    ring->count = index_from_oldest + 1u;
    return RECOMP_SNAPSHOT_OK;
}
