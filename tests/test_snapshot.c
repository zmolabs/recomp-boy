#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <zlib.h>

#define CHECK(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        return 1; \
    } \
} while (0)

#define CHECK_VOID(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)

#include "audio.h"
#include "gbrt.h"
#include "ppu.h"
#include "recomp_snapshot.h"
#undef assert
#define assert CHECK_VOID

static uint8_t* make_test_rom(size_t size, uint8_t seed) {
    uint8_t* rom = (uint8_t*)calloc(1, size);
    assert(rom != NULL);
    for (size_t i = 0; i < size; ++i) {
        rom[i] = (uint8_t)((i * 31u + seed) & 0xFFu);
    }
    /* Minimal valid GB header */
    rom[0x0147] = 0x03; /* MBC1 + RAM + BATTERY */
    rom[0x0148] = 0x00; /* 32 KiB */
    rom[0x0149] = 0x02; /* 8 KiB ERAM */
    return rom;
}

static void assert_sentinel_untouched(const GBContext* ctx) {
    assert(ctx->af == 0xDEADu);
    assert(ctx->bc == 0xBEEFu);
    assert(ctx->wram[42] == 0x5Au);
    assert(ctx->vram[17] == 0xA5u);
    assert(ctx->eram[9]  == 0x3Cu);
    assert(ctx->hram[5]  == 0xC3u);
}

static void set_sentinel(GBContext* ctx) {
    ctx->af = 0xDEADu;
    ctx->bc = 0xBEEFu;
    ctx->wram[42] = 0x5Au;
    ctx->vram[17] = 0xA5u;
    ctx->eram[9]  = 0x3Cu;
    ctx->hram[5]  = 0xC3u;
}

static void set_case_sentinel(GBContext* ctx, uint16_t af, uint16_t bc, uint8_t wram42) {
    set_sentinel(ctx);
    ctx->af = af;
    ctx->bc = bc;
    ctx->wram[42] = wram42;
}

static void assert_case_sentinel(const GBContext* ctx, uint16_t af, uint16_t bc, uint8_t wram42) {
    assert(ctx->af == af);
    assert(ctx->bc == bc);
    assert(ctx->wram[42] == wram42);
    assert(ctx->vram[17] == 0xA5u);
    assert(ctx->eram[9]  == 0x3Cu);
    assert(ctx->hram[5]  == 0xC3u);
}

int main(void) {
    uint8_t* rom = make_test_rom(32768, 0x11);

    GBConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.model = GB_MODEL_DMG;
    cfg.enable_audio = true;

    GBContext* ctx = gb_context_create(&cfg);
    assert(ctx != NULL);
    assert(gb_context_load_rom(ctx, rom, 32768));

    /* Populate distinctive state across CPU, WRAM, VRAM, ERAM, OAM, HRAM, IO, PPU */
    ctx->af = 0x1230u;
    ctx->bc = 0x4567u;
    ctx->de = 0x89ABu;
    ctx->hl = 0xCDEFu;
    ctx->sp = 0xDF80u;
    ctx->pc = 0x0250u;
    ctx->wram_bank = 3u;
    ctx->vram_bank = 1u;
    ctx->wram[42] = 0x77u;
    ctx->wram[0x1000u * 3u + 100u] = 0x88u;
    ctx->vram[17] = 0x99u;
    ctx->eram[9]  = 0x66u;
    ctx->oam[12]  = 0x44u;
    ctx->hram[5]  = 0x33u;
    ctx->io[0x40] = 0x91u;
    ((GBPPU*)ctx->ppu)->ly = 72u;

    uint8_t* snap = NULL;
    size_t snap_size = 0;
    char err[256] = {0};

    RecompSnapshotStatus st = recomp_snapshot_capture(ctx, &snap, &snap_size, err, sizeof(err));
    assert(st == RECOMP_SNAPSHOT_OK);
    assert(snap != NULL && snap_size > sizeof(RecompStateHeader));

    /* 1. Round-trip restore */
    set_sentinel(ctx);
    ctx->wram_bank = 0u;
    ctx->vram_bank = 0u;
    ((GBPPU*)ctx->ppu)->ly = 0u;

    st = recomp_snapshot_restore(ctx, snap, snap_size, err, sizeof(err));
    assert(st == RECOMP_SNAPSHOT_OK);
    assert(ctx->af == 0x1230u);
    assert(ctx->bc == 0x4567u);
    assert(ctx->de == 0x89ABu);
    assert(ctx->hl == 0xCDEFu);
    assert(ctx->sp == 0xDF80u);
    assert(ctx->pc == 0x0250u);
    assert(ctx->wram_bank == 3u);
    assert(ctx->vram_bank == 1u);
    assert(ctx->wram[42] == 0x77u);
    assert(ctx->wram[0x1000u * 3u + 100u] == 0x88u);
    assert(ctx->vram[17] == 0x99u);
    assert(ctx->eram[9]  == 0x66u);
    assert(ctx->oam[12]  == 0x44u);
    assert(ctx->hram[5]  == 0x33u);
    assert(ctx->io[0x40] == 0x91u);
    assert(((GBPPU*)ctx->ppu)->ly == 72u);

    /* Helper macro for negative validation tests */
    uint8_t* mod = (uint8_t*)malloc(snap_size + 16);
    assert(mod != NULL);

    /* 2. Bad magic */
    set_sentinel(ctx);
    memcpy(mod, snap, snap_size);
    mod[0] = 'X';
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_BAD_MAGIC);
    assert_sentinel_untouched(ctx);

    /* 3. Wrong endianness */
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->endian_marker = 0x04030201u;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_BAD_ENDIAN);
    assert_sentinel_untouched(ctx);

    /* 4. Truncated file */
    set_case_sentinel(ctx, 0x1110u, 0x2221u, 0xA1u);
    assert(recomp_snapshot_restore(ctx, snap, 16, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_TRUNCATED);
    assert_case_sentinel(ctx, 0x1110u, 0x2221u, 0xA1u);
    set_case_sentinel(ctx, 0x1120u, 0x2231u, 0xA2u);
    assert(recomp_snapshot_restore(ctx, snap, snap_size - 1, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_TRUNCATED);
    assert_case_sentinel(ctx, 0x1120u, 0x2231u, 0xA2u);
    set_sentinel(ctx);

    /* 5. Trailing garbage */
    memcpy(mod, snap, snap_size);
    mod[snap_size] = 0xFF;
    assert(recomp_snapshot_restore(ctx, mod, snap_size + 1, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_TRAILING_DATA);
    assert_sentinel_untouched(ctx);

    /* 6. format_version mismatch */
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->format_version = RECOMP_STATE_VERSION + 1u;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_FORMAT_VERSION);
    assert_sentinel_untouched(ctx);

    /* 7. runtime_abi_version mismatch */
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->runtime_abi_version = RECOMP_STATE_RUNTIME_ABI_VERSION + 1u;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_RUNTIME_ABI);
    assert_sentinel_untouched(ctx);

    /* 8. gbrt_build_flags mismatch */
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->gbrt_build_flags ^= 0xFFu;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_BUILD_FLAGS);
    assert_sentinel_untouched(ctx);

    /* 9. rom_sha256 mismatch */
    set_case_sentinel(ctx, 0x3310u, 0x4411u, 0xB1u);
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->rom_sha256[0] ^= 0x01u;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_ROM_MISMATCH);
    assert_case_sentinel(ctx, 0x3310u, 0x4411u, 0xB1u);

    /* 10. rom_size mismatch */
    set_case_sentinel(ctx, 0x3320u, 0x4421u, 0xB2u);
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->rom_size = 65536u;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_ROM_SIZE_MISMATCH);
    assert_case_sentinel(ctx, 0x3320u, 0x4421u, 0xB2u);
    set_sentinel(ctx);

    /* 11. hardware_mode mismatch */
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->hardware_mode = (uint8_t)GB_MODEL_CGB;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_HARDWARE_MODE);
    assert_sentinel_untouched(ctx);

    /* 12. cgb_compat_mode mismatch */
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->cgb_compat_mode = 1u;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_CGB_COMPAT_MODE);
    assert_sentinel_untouched(ctx);

    /* 13. bios_enabled mismatch */
    memcpy(mod, snap, snap_size);
    ((RecompStateHeader*)mod)->bios_enabled = 1u;
    assert(recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_BIOS_MISMATCH);
    assert_sentinel_untouched(ctx);

    /* 14. Bit-flip in compressed payload */
    set_case_sentinel(ctx, 0x5510u, 0x6611u, 0xC1u);
    memcpy(mod, snap, snap_size);
    mod[sizeof(RecompStateHeader) + 4] ^= 0x80u;
    RecompSnapshotStatus flip_st = recomp_snapshot_restore(ctx, mod, snap_size, err, sizeof(err));
    assert(flip_st == RECOMP_SNAPSHOT_ERR_DECOMPRESS || flip_st == RECOMP_SNAPSHOT_ERR_CRC_MISMATCH);
    assert_case_sentinel(ctx, 0x5510u, 0x6611u, 0xC1u);

    /* 15. Out-of-range restored wram_bank = 9 rejected prior to commit */
    ctx->wram_bank = 9u;
    uint8_t* bad_bank_snap = NULL;
    size_t bad_bank_size = 0;
    assert(recomp_snapshot_capture(ctx, &bad_bank_snap, &bad_bank_size, err, sizeof(err)) == RECOMP_SNAPSHOT_OK);
    ctx->wram_bank = 1u;
    set_case_sentinel(ctx, 0x7710u, 0x8811u, 0xD1u);
    assert(recomp_snapshot_restore(ctx, bad_bank_snap, bad_bank_size, err, sizeof(err)) == RECOMP_SNAPSHOT_ERR_INVALID_STATE);
    assert(ctx->wram_bank == 1u);
    assert_case_sentinel(ctx, 0x7710u, 0x8811u, 0xD1u);

    /* 16. Valid snapshot still restores cleanly after rejections */
    st = recomp_snapshot_restore(ctx, snap, snap_size, err, sizeof(err));
    assert(st == RECOMP_SNAPSHOT_OK);
    assert(ctx->af == 0x1230u);
    assert(ctx->bc == 0x4567u);
    assert(ctx->de == 0x89ABu);
    assert(ctx->hl == 0xCDEFu);
    assert(ctx->sp == 0xDF80u);
    assert(ctx->pc == 0x0250u);
    assert(ctx->wram_bank == 3u);
    assert(ctx->vram_bank == 1u);
    assert(ctx->wram[42] == 0x77u);
    assert(ctx->wram[0x1000u * 3u + 100u] == 0x88u);
    assert(ctx->vram[17] == 0x99u);
    assert(ctx->eram[9]  == 0x66u);
    assert(ctx->oam[12]  == 0x44u);
    assert(ctx->hram[5]  == 0x33u);
    assert(ctx->io[0x40] == 0x91u);
    assert(((GBPPU*)ctx->ppu)->ly == 72u);

    recomp_snapshot_free(bad_bank_snap);
    recomp_snapshot_free(snap);
    free(mod);
    gb_context_destroy(ctx);
    free(rom);

    printf("test_snapshot: ALL PASSED\n");
    return 0;
}
