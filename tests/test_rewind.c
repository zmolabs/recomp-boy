#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "gbrt.h"
#include "recomp_rewind.h"
#include "recomp_gbrt_bridge.h"

#define CHECK(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)
#undef assert
#define assert CHECK

static GBContext* create_test_context(void) {
    static uint8_t rom[32768];
    memset(rom, 0, sizeof(rom));
    rom[0x0147] = 0x00; /* ROM ONLY */
    rom[0x0148] = 0x00; /* 32 KiB */
    rom[0x0149] = 0x00; /* No RAM */
    memcpy(rom + 0x0134, "REWINDTEST", 10);

    GBConfig cfg = {0};
    cfg.enable_audio = true;
    GBContext* ctx = gb_context_create(&cfg);
    assert(ctx != NULL);
    assert(gb_context_load_rom(ctx, rom, sizeof(rom)));
    gb_context_reset(ctx, true);
    return ctx;
}

static void test_empty_and_single_entry(void) {
    GBContext* ctx = create_test_context();
    RecompRewindRing ring;
    assert(recomp_rewind_init(&ring, 8, 1024 * 1024, 30));
    assert(recomp_rewind_count(&ring) == 0);
    assert(recomp_rewind_get(&ring, 0) == NULL);

    char err[128] = {0};
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 0, err, sizeof(err)) ==
           RECOMP_SNAPSHOT_ERR_INVALID_ARG);

    /* Capture 1 entry and verify boundary access & restore */
    ctx->a = 0x42;
    ctx->wram[0x10] = 0xAB;
    assert(recomp_rewind_capture(&ring, ctx, 30, 500, NULL, err, sizeof(err)));
    assert(recomp_rewind_count(&ring) == 1);
    assert(recomp_rewind_get(&ring, 0) != NULL);
    assert(recomp_rewind_get(&ring, 1) == NULL);
    assert(recomp_rewind_get(&ring, 0)->frame_number == 30);
    assert(recomp_rewind_get(&ring, 0)->elapsed_ms == 500);

    ctx->a = 0x00;
    ctx->wram[0x10] = 0x00;
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 0, err, sizeof(err)) ==
           RECOMP_SNAPSHOT_OK);
    assert(ctx->a == 0x42);
    assert(ctx->wram[0x10] == 0xAB);
    assert(recomp_rewind_count(&ring) == 1);

    recomp_rewind_free(&ring);
    gb_context_destroy(ctx);
}

static void test_verified_capture(void) {
    GBContext* ctx = create_test_context();
    RecompRewindRing ring;
    assert(recomp_rewind_init(&ring, 4, 0, 30));
    uint8_t hash[32];
    recomp_sha256(ctx->rom, ctx->rom_size, hash);
    assert(recomp_rewind_capture(&ring, ctx, 30, 500, NULL, NULL, 0));
    assert(recomp_rewind_capture_verified(&ring, ctx, hash, 60, 1000, NULL, NULL, 0));
    const RecompRewindEntry* first = recomp_rewind_get(&ring, 0);
    const RecompRewindEntry* second = recomp_rewind_get(&ring, 1);
    assert(first && second && first->state_size == second->state_size);
    assert(memcmp(first->state_blob, second->state_blob, first->state_size) == 0);

    /* A stale identity must never authorize restore against another ROM. */
    hash[0] ^= 1;
    assert(recomp_rewind_capture_verified(&ring, ctx, hash, 90, 1500, NULL, NULL, 0));
    ctx->a = 0x5a;
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 2, NULL, 0) ==
           RECOMP_SNAPSHOT_ERR_ROM_MISMATCH);
    assert(ctx->a == 0x5a && recomp_rewind_count(&ring) == 3);
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 1, NULL, 0) == RECOMP_SNAPSHOT_OK);
    assert(recomp_rewind_count(&ring) == 2);
    recomp_rewind_free(&ring);
    gb_context_destroy(ctx);
}

static void test_slot_wraparound_fifo(void) {
    RecompRewindRing ring;
    assert(recomp_rewind_init(&ring, 4, 4096, 30));

    uint8_t dummy[16];
    for (uint32_t i = 0; i < 10; ++i) {
        memset(dummy, (int)i, sizeof(dummy));
        assert(recomp_rewind_push_raw(&ring, (uint64_t)(i + 1) * 30u, (uint64_t)(i + 1) * 500u,
                                      dummy, sizeof(dummy), NULL));
    }

    assert(recomp_rewind_count(&ring) == 4);
    assert(ring.total_state_bytes == 4u * sizeof(dummy));
    for (uint32_t i = 0; i < 4; ++i) {
        const RecompRewindEntry* e = recomp_rewind_get(&ring, i);
        assert(e != NULL);
        assert(e->frame_number == (uint64_t)(i + 7) * 30u);
        assert(e->elapsed_ms == (uint64_t)(i + 7) * 500u);
        assert(e->state_blob[0] == (uint8_t)(i + 6));
    }

    recomp_rewind_free(&ring);
}

static void test_byte_budget_and_oversized_rejection(void) {
    RecompRewindRing ring;
    /* 10 slots, but strict 100-byte budget */
    assert(recomp_rewind_init(&ring, 10, 100, 30));

    uint8_t b30[30];
    uint8_t b40[40];
    uint8_t b101[101];
    memset(b30, 0x11, sizeof(b30));
    memset(b40, 0x22, sizeof(b40));
    memset(b101, 0xFF, sizeof(b101));

    assert(recomp_rewind_push_raw(&ring, 1, 10, b30, 30, NULL));
    assert(recomp_rewind_push_raw(&ring, 2, 20, b30, 30, NULL));
    assert(recomp_rewind_push_raw(&ring, 3, 30, b30, 30, NULL));
    assert(recomp_rewind_count(&ring) == 3);
    assert(ring.total_state_bytes == 90);

    /* Adding 40 bytes (90 + 40 = 130 > 100) must evict frame 1 (30 B -> 60 + 40 = 100) */
    assert(recomp_rewind_push_raw(&ring, 4, 40, b40, 40, NULL));
    assert(recomp_rewind_count(&ring) == 3);
    assert(ring.total_state_bytes == 100);
    assert(recomp_rewind_get(&ring, 0)->frame_number == 2);
    assert(recomp_rewind_get(&ring, 1)->frame_number == 3);
    assert(recomp_rewind_get(&ring, 2)->frame_number == 4);

    /* Oversized single snapshot (> 100 bytes) must be rejected without modifying ring */
    assert(!recomp_rewind_push_raw(&ring, 5, 50, b101, 101, NULL));
    assert(recomp_rewind_count(&ring) == 3);
    assert(ring.total_state_bytes == 100);
    assert(recomp_rewind_get(&ring, 0)->frame_number == 2);
    assert(recomp_rewind_get(&ring, 2)->frame_number == 4);

    recomp_rewind_free(&ring);
}

static void test_resume_middle_truncates_forward_history(void) {
    GBContext* ctx = create_test_context();
    RecompRewindRing ring;
    assert(recomp_rewind_init(&ring, 8, 4 * 1024 * 1024, 30));

    char err[128] = {0};
    for (uint32_t i = 0; i < 6; ++i) {
        ctx->a = (uint8_t)(0x10 + i);
        ctx->wram[0] = (uint8_t)(0xA0 + i);
        assert(recomp_rewind_capture(&ring, ctx, (uint64_t)(i + 1) * 30u,
                                     (uint64_t)(i + 1) * 500u, NULL, err, sizeof(err)));
    }
    assert(recomp_rewind_count(&ring) == 6);
    size_t bytes_before = ring.total_state_bytes;
    assert(bytes_before > 0);

    /* Resume from middle slot k = 2 (frame 90, a = 0x12, wram[0] = 0xA2) */
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 2, err, sizeof(err)) ==
           RECOMP_SNAPSHOT_OK);
    assert(ctx->a == 0x12);
    assert(ctx->wram[0] == 0xA2);
    assert(recomp_rewind_count(&ring) == 3);
    assert(ring.total_state_bytes < bytes_before);
    assert(recomp_rewind_get(&ring, 2)->frame_number == 90);
    assert(recomp_rewind_get(&ring, 3) == NULL);

    /* Subsequent captures append cleanly after k = 2 */
    ctx->a = 0x77;
    ctx->wram[0] = 0x99;
    assert(recomp_rewind_capture(&ring, ctx, 120, 2000, NULL, err, sizeof(err)));
    assert(recomp_rewind_count(&ring) == 4);
    assert(recomp_rewind_get(&ring, 3)->frame_number == 120);

    /* Verify exact byte accounting */
    size_t sum = 0;
    for (uint32_t i = 0; i < recomp_rewind_count(&ring); ++i) {
        sum += recomp_rewind_get(&ring, i)->state_size;
    }
    assert(sum == ring.total_state_bytes);

    recomp_rewind_free(&ring);
    gb_context_destroy(ctx);
}

static void test_failed_restore_preserves_wrapped_history(void) {
    GBContext* ctx = create_test_context();
    RecompRewindRing ring;
    assert(recomp_rewind_init(&ring, 3, 1024 * 1024, 30));
    char err[128] = {0};
    for (uint32_t i = 1; i <= 4; ++i) {
        ctx->a = (uint8_t)i;
        ctx->wram[0] = (uint8_t)(10 + i);
        assert(recomp_rewind_capture(&ring, ctx, i * 30, i * 500, NULL, err, sizeof(err)));
    }

    /* Frames 60, 90, 120 remain. Damage the middle entry's magic. */
    ctx->a = 99;
    ctx->wram[0] = 88;
    size_t bytes = ring.total_state_bytes;
    const RecompRewindEntry* middle = recomp_rewind_get(&ring, 1);
    assert(middle && middle->state_size > 0);
    middle->state_blob[0] ^= 1;
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 1, err, sizeof(err)) ==
           RECOMP_SNAPSHOT_ERR_BAD_MAGIC);
    assert(ctx->a == 99 && ctx->wram[0] == 88);
    assert(recomp_rewind_count(&ring) == 3 && ring.total_state_bytes == bytes);
    for (uint32_t i = 0; i < 3; ++i) {
        const RecompRewindEntry* entry = recomp_rewind_get(&ring, i);
        assert(entry && entry->frame_number == (i + 2) * 30);
    }
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 2, err, sizeof(err)) ==
           RECOMP_SNAPSHOT_OK);
    assert(ctx->a == 4 && ctx->wram[0] == 14);
    recomp_rewind_free(&ring);
    gb_context_destroy(ctx);
}

static void test_clear_resets_timeline_and_preserves_cadence(void) {
    GBContext* ctx = create_test_context();
    RecompRewindRing ring;
    assert(recomp_rewind_init(&ring, 3, 1024 * 1024, 15));

    char err[128] = {0};
    for (uint32_t i = 1; i <= 4; ++i) {
        ctx->a = (uint8_t)(0x20 + i);
        ctx->wram[0] = (uint8_t)(0x30 + i);
        assert(recomp_rewind_capture(&ring, ctx, i * 15u, i * 250u, NULL, err, sizeof(err)));
    }
    assert(recomp_rewind_count(&ring) == 3);
    assert(ring.head != 0);
    assert(ring.total_state_bytes > 0);

    recomp_rewind_clear(&ring);
    assert(ring.entries != NULL);
    assert(ring.max_slots == 3);
    assert(ring.max_state_bytes == 1024 * 1024);
    assert(ring.capture_cadence == 15);
    assert(ring.head == 0);
    assert(recomp_rewind_count(&ring) == 0);
    assert(ring.total_state_bytes == 0);
    assert(recomp_rewind_get(&ring, 0) == NULL);

    /* First new capture after reset starts a fresh timeline. */
    ctx->a = 0x55;
    ctx->wram[0] = 0x66;
    assert(recomp_rewind_capture(&ring, ctx, 15u, 250u, NULL, err, sizeof(err)));
    assert(recomp_rewind_count(&ring) == 1);
    const RecompRewindEntry* first = recomp_rewind_get(&ring, 0);
    assert(first != NULL);
    assert(first->frame_number == 15u);
    assert(first->elapsed_ms == 250u);
    assert(ring.total_state_bytes == first->state_size);

    ctx->a = 0x00;
    ctx->wram[0] = 0x00;
    assert(recomp_rewind_restore_and_truncate(&ring, ctx, 0, err, sizeof(err)) ==
           RECOMP_SNAPSHOT_OK);
    assert(ctx->a == 0x55 && ctx->wram[0] == 0x66);
    assert(recomp_rewind_count(&ring) == 1);

    recomp_rewind_free(&ring);
    gb_context_destroy(ctx);
}

static void test_thumbnail_downsampler(void) {
    uint8_t* rgba = (uint8_t*)calloc(160u * 144u * 4u, 1u);
    uint16_t thumb[RECOMP_REWIND_THUMB_PIXELS];
    assert(rgba != NULL);

    /* 1. Solid red (255, 0, 0) -> RGB565 0xF800 */
    for (size_t i = 0; i < 160u * 144u; ++i) {
        rgba[i * 4 + 0] = 255;
        rgba[i * 4 + 1] = 0;
        rgba[i * 4 + 2] = 0;
        rgba[i * 4 + 3] = 255;
    }
    recomp_rewind_downsample_rgba_to_rgb565(rgba, thumb);
    for (size_t i = 0; i < RECOMP_REWIND_THUMB_PIXELS; ++i) {
        assert(thumb[i] == 0xF800u);
    }

    /* 2. 1x1 black/white checkerboard -> 2x2 box average = (128, 128, 128) */
    for (uint32_t y = 0; y < 144u; ++y) {
        for (uint32_t x = 0; x < 160u; ++x) {
            uint8_t v = ((x + y) & 1u) ? 255u : 0u;
            size_t idx = ((size_t)y * 160u + x) * 4u;
            rgba[idx + 0] = v;
            rgba[idx + 1] = v;
            rgba[idx + 2] = v;
            rgba[idx + 3] = 255u;
        }
    }
    recomp_rewind_downsample_rgba_to_rgb565(rgba, thumb);
    /* (255 + 0 + 0 + 255 + 2) >> 2 = 128 -> R=16 (0x8000), G=32 (0x0400), B=16 (0x0010) => 0x8410 */
    for (size_t i = 0; i < RECOMP_REWIND_THUMB_PIXELS; ++i) {
        assert(thumb[i] == 0x8410u);
    }

    free(rgba);
}

int main(void) {
    test_empty_and_single_entry();
    test_verified_capture();
    test_slot_wraparound_fifo();
    test_byte_budget_and_oversized_rejection();
    test_resume_middle_truncates_forward_history();
    test_failed_restore_preserves_wrapped_history();
    test_clear_resets_timeline_and_preserves_cadence();
    test_thumbnail_downsampler();
    printf("All rewind ring tests passed!\n");
    return 0;
}
