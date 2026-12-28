#include "gbrt.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define CHECK(expr) do { if (!(expr)) { fprintf(stderr, "Failed: %s\n", #expr); return 1; } } while (0)

static uint8_t saved_ram[32768], saved_clock[128];
static size_t clock_size;

static bool save_data(GBContext* ctx, const char* name, const void* data, size_t size) {
    (void)ctx;
    (void)name;
    if (size == sizeof(saved_ram)) {
        memcpy(saved_ram, data, size);
    } else {
        if (size > sizeof(saved_clock)) return false;
        memcpy(saved_clock, data, size);
        clock_size = size;
    }
    return true;
}

static bool load_data(GBContext* ctx, const char* name, void* data, size_t size) {
    (void)ctx;
    (void)name;
    if (size != sizeof(saved_ram) && size != clock_size) return false;
    memcpy(data, size == sizeof(saved_ram) ? saved_ram : saved_clock, size);
    return true;
}

static unsigned rtc_attempts;

static bool load_legacy_clock(GBContext* ctx, const char* name, void* data, size_t size) {
    ++rtc_attempts;
    if (rtc_attempts == 1 && strcmp(name, "cart-id") == 0) return false;
    if (rtc_attempts == 2 && strcmp(name, "LEGACY") == 0)
        return load_data(ctx, name, data, size);
    abort(); /* Unexpected RTC lookup order or identifier. */
}

static uint8_t command(GBContext* ctx, uint8_t value) {
    gb_write8(ctx, 0, 0x0B);
    gb_write8(ctx, 0xA000, value);
    gb_write8(ctx, 0, 0x0D);
    gb_write8(ctx, 0xBFFF, 0xFE);
    gb_write8(ctx, 0, 0x0C);
    return gb_read8(ctx, 0xA000) & 15;
}

int main(void) {
    GBConfig cfg = {0};
    GBContext* ctx = gb_context_create(&cfg);
    size_t size = 128 * 16384;
    uint8_t* rom = calloc(size, 1);
    CHECK(ctx && rom);
    /* Pause and unload both flush, including on ROM-only carts. */
    CHECK(!gb_context_save_ram(ctx));
    CHECK(gb_context_load_rom(ctx, rom, 32768));
    CHECK(!ctx->eram_size && gb_context_save_ram(ctx) && gb_context_save_ram(ctx));
    rom[0x147] = 0x0F; /* Timer-only MBC3 still needs persistence. */
    CHECK(gb_context_load_rom(ctx, rom, 32768));
    CHECK(!gb_context_save_ram(ctx));
    memcpy(rom + 0x134, "LEGACY", 6);
    rom[0x147] = 0xFE;
    rom[0x148] = 6;
    rom[0x149] = 3;
    for (int i = 0; i < 128; i++) rom[i * 16384] = i;
    CHECK(gb_context_load_rom(ctx, rom, size));

    gb_context_reset(ctx, true);
    gb_write8(ctx, 0x2000, 0xE5);
    CHECK(gb_read8(ctx, 0x4000) == 0x65 && gb_read8(ctx, 0) == 0);
    gb_write8(ctx, 0x3FFF, 0);
    CHECK(gb_read8(ctx, 0x4000) == 0);

    gb_write8(ctx, 0, 0xFA);
    gb_write8(ctx, 0xA000, 42);
    gb_write8(ctx, 0x4000, 3);
    gb_write8(ctx, 0xA000, 99);
    gb_write8(ctx, 0, 0);
    gb_write8(ctx, 0xA000, 88);
    CHECK(gb_read8(ctx, 0xA000) == 99);
    gb_write8(ctx, 0x4000, 0);
    CHECK(gb_read8(ctx, 0xA000) == 42);

    CHECK(command(ctx, 0x62) == 1);
    command(ctx, 0x50);
    command(ctx, 0x40);
    /* 23:59 on day 0xAFF, least significant nibble first. */
    for (unsigned n = 0; n < 6; n++) command(ctx, 0x30 | ((0xAFF59Fu >> (4*n)) & 15));
    command(ctx, 0x61);
    CHECK(ctx->rtc.h == 23 && ctx->rtc.m == 59);
    ctx->rtc.s = 59;
    ctx->rtc.last_time = 4194300;
    gb_tick(ctx, 4);
    command(ctx, 0x60);
    command(ctx, 0x40);
    for (int n = 0; n < 5; n++) CHECK(command(ctx, 0x10) == 0);
    CHECK(command(ctx, 0x10) == 0xB);
    gb_write8(ctx, 0, 0);
    CHECK(gb_read8(ctx, 0xA000) == 42);
    ctx->config.rtc_unix_time_override_enabled = true;
    ctx->config.rtc_unix_time_override = 946684800;
    CHECK(!gb_context_save_ram(ctx)); /* Missing writers must still fail. */
    ctx->callbacks.save_battery_ram = save_data;
    ctx->callbacks.save_rtc_data = save_data;
    CHECK(gb_context_save_ram(ctx) && clock_size > 0);
    ctx->callbacks.load_battery_ram = load_data;
    ctx->callbacks.load_rtc_data = load_data;
    ctx->config.rtc_unix_time_override += 86460;
    CHECK(gb_context_load_rom(ctx, rom, size));
    gb_context_reset(ctx, true);
    CHECK(gb_read8(ctx, 0xA000) == 42);
    CHECK(ctx->rtc.dh == 0xB && ctx->rtc.dl == 1 && ctx->rtc.m == 1);
    /* Simulate loading a title-based save after adopting a stable cart ID. */
    gb_context_set_save_id(ctx, "cart-id");
    ctx->callbacks.load_rtc_data = load_legacy_clock;
    ctx->rtc.m = 0;
    CHECK(gb_context_load_rom(ctx, rom, size));
    CHECK(rtc_attempts == 2 && ctx->rtc.m == 1);
    free(rom);
    gb_context_destroy(ctx);
    return 0;
}
