#include "recomp_cart_abi.h"
#include "recomp_gbrt_bridge.h"
#include "ppu.h"

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int g_failures = 0;

#define CHECK(cond, fmt, ...)                                                   \
    do {                                                                        \
        if (!(cond)) {                                                          \
            fprintf(stderr, "FAIL [%s:%d]: " fmt "\n", __FILE__, __LINE__,      \
                    ##__VA_ARGS__);                                             \
            g_failures++;                                                       \
        }                                                                       \
    } while (0)

typedef struct TestCallbacksState {
    uint64_t audio_samples;
    uint64_t nonzero_audio_samples;
    uint8_t saved_eram[32768];
    size_t saved_eram_size;
    int save_calls;
} TestCallbacksState;

static TestCallbacksState g_cb_state;

static void on_audio_sample_cb(GBContext* ctx, int16_t left, int16_t right) {
    (void)ctx;
    g_cb_state.audio_samples++;
    if (left != 0 || right != 0) {
        g_cb_state.nonzero_audio_samples++;
    }
}

static bool load_battery_ram_cb(GBContext* ctx, const char* rom_name, void* data, size_t size) {
    (void)ctx;
    (void)rom_name;
    if (g_cb_state.saved_eram_size == size && size <= sizeof(g_cb_state.saved_eram)) {
        memcpy(data, g_cb_state.saved_eram, size);
        return true;
    }
    return false;
}

static bool save_battery_ram_cb(GBContext* ctx, const char* rom_name, const void* data, size_t size) {
    (void)ctx;
    (void)rom_name;
    if (size <= sizeof(g_cb_state.saved_eram)) {
        memcpy(g_cb_state.saved_eram, data, size);
        g_cb_state.saved_eram_size = size;
        g_cb_state.save_calls++;
        return true;
    }
    return false;
}

static bool copy_to_readonly_temp(const char* src_path, char* out_path, size_t out_size) {
    snprintf(out_path, out_size, "/tmp/recomp_ro_cart_XXXXXX");
    int fd = mkstemp(out_path);
    if (fd < 0) {
        fprintf(stderr, "mkstemp failed: %s\n", strerror(errno));
        return false;
    }

    FILE* in = fopen(src_path, "rb");
    if (!in) {
        close(fd);
        unlink(out_path);
        fprintf(stderr, "fopen(%s) failed: %s\n", src_path, strerror(errno));
        return false;
    }

    uint8_t buf[16384];
    size_t n;
    while ((n = fread(buf, 1, sizeof(buf), in)) > 0) {
        ssize_t w = write(fd, buf, n);
        if (w != (ssize_t)n) {
            fclose(in);
            close(fd);
            unlink(out_path);
            return false;
        }
    }
    fclose(in);
    fsync(fd);
    close(fd);

    /* Android 14+ (API 34+) Safer Dynamic Code Loading invariant: chmod 0444 BEFORE dlopen */
    if (chmod(out_path, 0444) != 0) {
        fprintf(stderr, "chmod 0444 failed: %s\n", strerror(errno));
        unlink(out_path);
        return false;
    }
    return true;
}

static uint8_t* read_entire_file(const char* path, size_t* out_size) {
    FILE* f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    if (sz <= 0) {
        fclose(f);
        return NULL;
    }
    fseek(f, 0, SEEK_SET);
    uint8_t* data = (uint8_t*)malloc((size_t)sz);
    if (!data) {
        fclose(f);
        return NULL;
    }
    if (fread(data, 1, (size_t)sz, f) != (size_t)sz) {
        free(data);
        fclose(f);
        return NULL;
    }
    fclose(f);
    *out_size = (size_t)sz;
    return data;
}

static void test_negative_abi_validation(const RecompCartDescriptor* valid_desc) {
    char err[256];
    RecompCartDescriptor bad;

    bad = *valid_desc;
    bad.magic = 0xDEADBEEFu;
    CHECK(recomp_cart_validate_descriptor(&bad, NULL, 0, err, sizeof(err)) == RECOMP_CART_ERR_BAD_MAGIC,
          "Expected BAD_MAGIC error");

    bad = *valid_desc;
    bad.abi_major = RECOMP_CART_ABI_MAJOR + 1;
    CHECK(recomp_cart_validate_descriptor(&bad, NULL, 0, err, sizeof(err)) == RECOMP_CART_ERR_ABI_MISMATCH,
          "Expected ABI_MISMATCH error");

    bad = *valid_desc;
    bad.struct_size = 16;
    CHECK(recomp_cart_validate_descriptor(&bad, NULL, 0, err, sizeof(err)) == RECOMP_CART_ERR_STRUCT_SIZE,
          "Expected STRUCT_SIZE error");

    bad = *valid_desc;
    bad.layout.sizeof_gb_context += 8;
    CHECK(recomp_cart_validate_descriptor(&bad, NULL, 0, err, sizeof(err)) == RECOMP_CART_ERR_LAYOUT_MISMATCH,
          "Expected LAYOUT_MISMATCH error");

    bad = *valid_desc;
    bad.layout.build_flags ^= RECOMP_GBRT_FLAG_PERF_COUNTERS;
    CHECK(recomp_cart_validate_descriptor(&bad, NULL, 0, err, sizeof(err)) == RECOMP_CART_ERR_LAYOUT_MISMATCH,
          "Expected build_flags LAYOUT_MISMATCH error");

    bad = *valid_desc;
    bad.dispatch = NULL;
    CHECK(recomp_cart_validate_descriptor(&bad, NULL, 0, err, sizeof(err)) == RECOMP_CART_ERR_MISSING_ENTRY,
          "Expected MISSING_ENTRY error");

    uint8_t wrong_hash[32];
    memcpy(wrong_hash, valid_desc->rom_sha256, 32);
    wrong_hash[0] ^= 0xFFu;
    CHECK(recomp_cart_validate_descriptor(valid_desc, wrong_hash, valid_desc->rom_size, err, sizeof(err)) == RECOMP_CART_ERR_ROM_HASH,
          "Expected ROM_HASH error");

    CHECK(recomp_cart_validate_descriptor(valid_desc, valid_desc->rom_sha256, valid_desc->rom_size + 1, err, sizeof(err)) == RECOMP_CART_ERR_ROM_SIZE,
          "Expected ROM_SIZE error");
}

static void run_dmg_embedded_cart(const char* dmg_so_path) {
    char ro_path[256];
    CHECK(copy_to_readonly_temp(dmg_so_path, ro_path, sizeof(ro_path)), "Failed to stage DMG .so");

    struct stat st;
    CHECK(stat(ro_path, &st) == 0 && (st.st_mode & 0777) == 0444, "Staged DMG .so must be mode 0444");

    void* handle = dlopen(ro_path, RTLD_NOW | RTLD_LOCAL);
    CHECK(handle != NULL, "dlopen(DMG) failed: %s", dlerror());
    if (!handle) {
        unlink(ro_path);
        return;
    }

    RecompCartGetDescriptorFn get_desc =
        (RecompCartGetDescriptorFn)dlsym(handle, RECOMP_CART_ENTRY_SYMBOL);
    CHECK(get_desc != NULL, "dlsym(%s) failed: %s", RECOMP_CART_ENTRY_SYMBOL, dlerror());
    const RecompCartDescriptor* desc = get_desc ? get_desc() : NULL;

    char err[256] = {0};
    int v = recomp_cart_validate_descriptor(desc, NULL, 0, err, sizeof(err));
    CHECK(v == RECOMP_CART_OK, "DMG descriptor validation failed (%d): %s", v, err);
    CHECK(desc->embedded_rom != NULL, "Expected embedded ROM pointer in DMG smoke cart");
    CHECK(desc->has_battery == 1, "Expected battery flag on DMG smoke cart");

    /* Verify embedded ROM matches desc->rom_sha256 */
    uint8_t computed_sha[32];
    recomp_sha256(desc->embedded_rom, (size_t)desc->rom_size, computed_sha);
    CHECK(memcmp(computed_sha, desc->rom_sha256, 32) == 0, "Embedded DMG ROM SHA-256 mismatch");

    /* Run negative descriptor validation checks */
    test_negative_abi_validation(desc);

    memset(&g_cb_state, 0, sizeof(g_cb_state));
    GBConfig cfg = *desc->default_config();
    CHECK(cfg.model == GB_MODEL_DMG && !cfg.cgb_compatibility_mode, "Expected native DMG configuration");
    cfg.enable_audio = true;

    GBContext* ctx = gb_context_create(&cfg);
    CHECK(ctx != NULL, "gb_context_create(DMG) failed");
    gb_context_set_save_id(ctx, desc->cart_id);

    GBPlatformCallbacks cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.on_audio_sample = on_audio_sample_cb;
    cbs.load_battery_ram = load_battery_ram_cb;
    cbs.save_battery_ram = save_battery_ram_cb;
    gb_set_platform_callbacks(ctx, &cbs);

    CHECK(gb_context_load_rom(ctx, desc->embedded_rom, (size_t)desc->rom_size), "load_rom(DMG) failed");
    gb_context_reset(ctx, true);

    recomp_gbrt_bind_cart(desc);
    recomp_gbrt_set_force_interpreter(false);

    for (int frame = 0; frame < 120; ++frame) {
        uint8_t mask = 0;
        if (frame >= 10 && frame < 14) mask |= RECOMP_INPUT_START;
        if (frame >= 20 && frame < 24) mask |= RECOMP_INPUT_A;
        recomp_gbrt_set_joypad_mask(ctx, mask);

        gb_run_frame(ctx);
        gb_reset_frame(ctx);
    }

    /* Check frame counter in WRAM $C000 */
    const uint16_t guest_frames = (uint16_t)(ctx->wram[0] | ((uint16_t)ctx->wram[1] << 8));
    CHECK(guest_frames >= 100, "DMG guest frame counter too low: %u", (unsigned)guest_frames);

    /* Check PPU framebuffer has all 4 DMG shades */
    const GBPPU* ppu = (const GBPPU*)ctx->ppu;
    int shade_seen[4] = {0, 0, 0, 0};
    for (size_t i = 0; i < GB_FRAMEBUFFER_SIZE; ++i) {
        shade_seen[ppu->framebuffer[i] & 0x03u]++;
    }
    CHECK(shade_seen[0] > 0 && shade_seen[1] > 0 && shade_seen[2] > 0 && shade_seen[3] > 0,
          "DMG PPU expected all 4 shades, counts=(%d,%d,%d,%d)",
          shade_seen[0], shade_seen[1], shade_seen[2], shade_seen[3]);

    /* Check RGBA8888 staging conversion */
    uint8_t rgba[GB_FRAMEBUFFER_SIZE * 4];
    recomp_gbrt_convert_frame_rgba8888(ctx, RECOMP_DMG_PALETTE_CLASSIC, rgba);
    CHECK(rgba[3] == 0xFFu, "Expected opaque alpha in RGBA8888 output");

    /* Check audio callback produced real non-zero square wave samples */
    CHECK(g_cb_state.audio_samples > 40000, "Expected >40k audio samples over 120 frames, got %llu",
          (unsigned long long)g_cb_state.audio_samples);
    CHECK(g_cb_state.nonzero_audio_samples > 100, "Expected audible non-zero Ch1 tone samples, got %llu",
          (unsigned long long)g_cb_state.nonzero_audio_samples);

    /* Check battery ERAM contents & save callback */
    CHECK(ctx->eram != NULL && ctx->eram_size == 8192, "Expected 8 KiB ERAM, got %zu", ctx->eram_size);
    CHECK(ctx->eram[0] == 1 && ctx->eram[1] == 'R' && ctx->eram[2] == 'B',
          "DMG ERAM boot header mismatch: [%u, 0x%02X, 0x%02X]",
          ctx->eram[0], ctx->eram[1], ctx->eram[2]);
    CHECK(ctx->eram[3] >= 1, "DMG ERAM Start-press counter should be >= 1, got %u", ctx->eram[3]);

    CHECK(gb_context_save_ram(ctx), "gb_context_save_ram(DMG) failed");
    CHECK(g_cb_state.save_calls >= 1 && g_cb_state.saved_eram_size == 8192,
          "Expected battery save callback with 8192 bytes");

    recomp_gbrt_bind_cart(NULL);
    gb_context_destroy(ctx);
    CHECK(dlclose(handle) == 0, "dlclose(DMG) failed");
    unlink(ro_path);
}

static void run_gbc_romless_cart(const char* gbc_so_path, const char* gbc_rom_path) {
    size_t rom_size = 0;
    uint8_t* rom_bytes = read_entire_file(gbc_rom_path, &rom_size);
    CHECK(rom_bytes != NULL && rom_size == 32768, "Failed to read GBC ROM file");
    if (!rom_bytes) return;

    uint8_t rom_sha[32];
    recomp_sha256(rom_bytes, rom_size, rom_sha);

    char ro_path[256];
    CHECK(copy_to_readonly_temp(gbc_so_path, ro_path, sizeof(ro_path)), "Failed to stage GBC .so");

    void* handle = dlopen(ro_path, RTLD_NOW | RTLD_LOCAL);
    CHECK(handle != NULL, "dlopen(GBC) failed: %s", dlerror());
    if (!handle) {
        free(rom_bytes);
        unlink(ro_path);
        return;
    }

    RecompCartGetDescriptorFn get_desc =
        (RecompCartGetDescriptorFn)dlsym(handle, RECOMP_CART_ENTRY_SYMBOL);
    const RecompCartDescriptor* desc = get_desc ? get_desc() : NULL;

    char err[256] = {0};
    int v = recomp_cart_validate_descriptor(desc, rom_sha, (uint64_t)rom_size, err, sizeof(err));
    CHECK(v == RECOMP_CART_OK, "GBC romless descriptor validation failed (%d): %s", v, err);
    CHECK(desc->embedded_rom == NULL, "Expected NULL embedded_rom for --romless GBC cart");
    CHECK(desc->cgb_flag == 0xC0u, "Expected CGB-only flag 0xC0, got 0x%02X", desc->cgb_flag);

    GBConfig cfg = *desc->default_config();
    CHECK(cfg.model == GB_MODEL_CGB && !cfg.cgb_compatibility_mode, "Expected native CGB configuration");

    GBContext* ctx = gb_context_create(&cfg);
    CHECK(ctx != NULL, "gb_context_create(GBC) failed");
    CHECK(gb_context_load_rom(ctx, rom_bytes, rom_size), "load_rom(GBC) failed");
    gb_context_reset(ctx, true);

    recomp_gbrt_bind_cart(desc);
    for (int frame = 0; frame < 120; ++frame) {
        gb_run_frame(ctx);
        gb_reset_frame(ctx);
    }

    /* Check GBC color_framebuffer contains distinct saturated colors (Red, Green, Blue) */
    const GBPPU* ppu = (const GBPPU*)ctx->ppu;
    int saw_red = 0, saw_green = 0, saw_blue = 0;
    for (size_t i = 0; i < GB_FRAMEBUFFER_SIZE; ++i) {
        uint16_t c = ppu->color_framebuffer[i];
        int r = c & 0x1F;
        int g = (c >> 5) & 0x1F;
        int b = (c >> 10) & 0x1F;
        if (r >= 20 && g == 0 && b == 0) saw_red++;
        if (g >= 20 && r == 0 && b == 0) saw_green++;
        if (b >= 20 && r == 0 && g == 0) saw_blue++;
    }
    CHECK(saw_red > 100 && saw_green > 100 && saw_blue > 100,
          "Expected saturated GBC color bars (R=%d, G=%d, B=%d)", saw_red, saw_green, saw_blue);

    /* Check GBC ERAM signature */
    CHECK(ctx->eram != NULL && ctx->eram[1] == 'G' && ctx->eram[2] == 'B' && ctx->eram[3] == 'C',
          "GBC ERAM signature mismatch: [%u, 0x%02X, 0x%02X, 0x%02X]",
          ctx->eram ? ctx->eram[0] : 0,
          ctx->eram ? ctx->eram[1] : 0,
          ctx->eram ? ctx->eram[2] : 0,
          ctx->eram ? ctx->eram[3] : 0);

    /* Also verify interpreter fallback toggle runs cleanly */
    recomp_gbrt_set_force_interpreter(true);
    for (int frame = 0; frame < 5; ++frame) {
        gb_run_frame(ctx);
        gb_reset_frame(ctx);
    }
    recomp_gbrt_set_force_interpreter(false);

    recomp_gbrt_bind_cart(NULL);
    gb_context_destroy(ctx);
    CHECK(dlclose(handle) == 0, "dlclose(GBC) failed");
    free(rom_bytes);
    unlink(ro_path);
}

int main(int argc, char** argv) {
    if (argc < 4) {
        fprintf(stderr, "Usage: %s <dmg_cart.so> <gbc_cart.so> <smoke_gbc.gbc>\n", argv[0]);
        return 2;
    }

    run_dmg_embedded_cart(argv[1]);
    run_gbc_romless_cart(argv[2], argv[3]);

    if (g_failures == 0) {
        printf("PASS: test_cart_dlopen (multi-cart read-only dlopen, PPU, audio, SRAM, romless SHA-256 passed)\n");
        return 0;
    }
    fprintf(stderr, "FAIL: test_cart_dlopen had %d failure(s)\n", g_failures);
    return 1;
}
