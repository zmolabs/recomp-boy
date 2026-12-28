#include "gbrt.h"
#include "ppu.h"
#include <stdio.h>
#include <string.h>

#define CHECK(expr) do { if (!(expr)) { fprintf(stderr, "Failed: %s\n", #expr); return 1; } } while (0)

int main(void) {
    GBConfig config = {.model = GB_MODEL_CGB, .cgb_compatibility_mode = true};
    GBContext *ctx = gb_context_create(&config);
    uint8_t rom[32768] = {0};
    CHECK(ctx && gb_context_load_rom(ctx, rom, sizeof(rom)));
    GBPPU *ppu = ctx->ppu;

    // Explicit compatibility mode uses the same four DMG shades for BG, OBP0 and OBP1.
    for (int reset = 0; reset < 2; ++reset) {
        memset(ppu->bg_palette_ram, 0xaa, sizeof(ppu->bg_palette_ram));
        memset(ppu->obj_palette_ram, 0x55, sizeof(ppu->obj_palette_ram));
        gb_context_reset(ctx, true);
        CHECK(ctx->config.cgb_compatibility_mode);
        CHECK(memcmp(ppu->bg_palette_ram, ppu->obj_palette_ram, 8) == 0);
        CHECK(memcmp(ppu->bg_palette_ram, ppu->obj_palette_ram + 8, 8) == 0);
        unsigned previous = 0x8000;
        for (unsigned i = 0; i < 8; i += 2) {
            unsigned color = ppu->bg_palette_ram[i] | (ppu->bg_palette_ram[i+1] << 8);
            CHECK(color < previous);
            previous = color;
        }
        for (unsigned i = 8; i < sizeof(ppu->bg_palette_ram); ++i)
            CHECK(!ppu->bg_palette_ram[i]);
        for (unsigned i = 16; i < sizeof(ppu->obj_palette_ram); ++i)
            CHECK(!ppu->obj_palette_ram[i]);
    }
    gb_context_destroy(ctx);
    return 0;
}
