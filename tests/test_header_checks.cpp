#include <algorithm>
#include "recompiler/rom.h"
#include "gbrt.h"
#include <fstream>
#include <cstdlib>
#include <iostream>
#include <vector>

#define CHECK(expr) do { if (!(expr)) { std::cerr << "Failed: " #expr "\n"; return 1; } } while (0)

static int check(const std::vector<uint8_t>& image, bool valid, bool multicart) {
    auto rom = gbrecomp::ROM::load_from_buffer(image, "Header test");
    CHECK(rom && rom->header().logo_valid == valid);
    GBConfig config{};
    config.model = GB_MODEL_DMG;
    GBContext* ctx = gb_context_create(&config);
    CHECK(ctx && gb_context_load_rom(ctx, image.data(), image.size()));
    CHECK(bool(ctx->mbc1_multicart) == multicart);
    gb_write8(ctx, 0x4000, 1);
    CHECK(gb_resolve_rom_bank(ctx, 0x4000) == (multicart ? 17 : 33));
    gb_context_destroy(ctx);
    return 0;
}

int main() {
    std::vector<uint8_t> image(64 * 0x4000);
    image[0x147] = 1;
    image[0x148] = 5;
    CHECK(check(image, false, false) == 0);
    if (const char* path = std::getenv("RECOMP_WL2_ROM")) {
        // Read only the validation field from a local cartridge, never a test asset.
        std::ifstream input(path, std::ios::binary);
        auto primary = image.data() + 0x104;
        CHECK(input.seekg(0x104).read(reinterpret_cast<char*>(primary), 48));
        CHECK(check(image, true, false) == 0);
        auto secondary = primary + 16 * 0x4000;
        std::copy_n(primary, 48, secondary);
        CHECK(check(image, true, true) == 0);
        secondary[47] ^= 1;
        CHECK(check(image, true, false) == 0);
        primary[0] ^= 1;
        CHECK(check(image, false, false) == 0);
    }
}
