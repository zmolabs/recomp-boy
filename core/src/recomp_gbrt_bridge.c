#include "recomp_gbrt_bridge.h"

#include "ppu.h"

#include <stdio.h>
#include <string.h>

/* ============================================================================
 * Upstream platform joypad globals required by gbrt.c (replaces platform_sdl.cpp)
 * ========================================================================== */

uint8_t g_joypad_buttons = 0xFFu;
uint8_t g_joypad_dpad = 0xFFu;

/* ============================================================================
 * Active Cart Module Binding & Dispatch Override
 * ========================================================================== */

static const RecompCartDescriptor* g_active_cart = NULL;
static bool g_force_interpreter = false;

RecompContextLayoutCheck recomp_gbrt_get_layout_check(void) {
    const RecompContextLayoutCheck check = RECOMP_MAKE_LAYOUT_CHECK();
    return check;
}

static void set_err(char* buf, size_t buf_size, const char* msg) {
    if (buf && buf_size > 0) {
        snprintf(buf, buf_size, "%s", msg);
    }
}

int recomp_cart_validate_descriptor(
    const RecompCartDescriptor* desc,
    const uint8_t* expected_rom_sha256,
    uint64_t expected_rom_size,
    char* err_buf,
    size_t err_buf_size) {
    if (!desc) {
        set_err(err_buf, err_buf_size, "Cart descriptor is NULL");
        return RECOMP_CART_ERR_NULL;
    }

    if (desc->magic != RECOMP_CART_ABI_MAGIC) {
        if (err_buf && err_buf_size > 0) {
            snprintf(err_buf, err_buf_size,
                     "Bad cart ABI magic: expected 0x%08X, got 0x%08X",
                     RECOMP_CART_ABI_MAGIC, desc->magic);
        }
        return RECOMP_CART_ERR_BAD_MAGIC;
    }

    if (desc->abi_major != RECOMP_CART_ABI_MAJOR) {
        if (err_buf && err_buf_size > 0) {
            snprintf(err_buf, err_buf_size,
                     "Incompatible cart ABI major version: runtime=%u, cart=%u",
                     RECOMP_CART_ABI_MAJOR, (unsigned)desc->abi_major);
        }
        return RECOMP_CART_ERR_ABI_MISMATCH;
    }

    if (desc->struct_size < sizeof(RecompCartDescriptor)) {
        if (err_buf && err_buf_size > 0) {
            snprintf(err_buf, err_buf_size,
                     "Cart descriptor struct_size too small: runtime=%zu, cart=%u",
                     sizeof(RecompCartDescriptor), (unsigned)desc->struct_size);
        }
        return RECOMP_CART_ERR_STRUCT_SIZE;
    }

    const RecompContextLayoutCheck expected_layout = recomp_gbrt_get_layout_check();
    if (memcmp(&desc->layout, &expected_layout, sizeof(RecompContextLayoutCheck)) != 0) {
        if (err_buf && err_buf_size > 0) {
            snprintf(err_buf, err_buf_size,
                     "GBContext layout mismatch: runtime(size=%u, flags=0x%X) vs cart(size=%u, flags=0x%X)",
                     expected_layout.sizeof_gb_context,
                     expected_layout.build_flags,
                     desc->layout.sizeof_gb_context,
                     desc->layout.build_flags);
        }
        return RECOMP_CART_ERR_LAYOUT_MISMATCH;
    }

    if (!desc->default_config || !desc->dispatch || !desc->dispatch_call) {
        set_err(err_buf, err_buf_size, "Cart descriptor missing required entry point(s)");
        return RECOMP_CART_ERR_MISSING_ENTRY;
    }

    if (expected_rom_sha256 != NULL) {
        if (expected_rom_size > 0 && desc->rom_size != expected_rom_size) {
            if (err_buf && err_buf_size > 0) {
                snprintf(err_buf, err_buf_size,
                         "ROM size mismatch: cart expects %llu bytes, got %llu bytes",
                         (unsigned long long)desc->rom_size,
                         (unsigned long long)expected_rom_size);
            }
            return RECOMP_CART_ERR_ROM_SIZE;
        }
        if (memcmp(desc->rom_sha256, expected_rom_sha256, 32) != 0) {
            set_err(err_buf, err_buf_size, "ROM SHA-256 does not match compiled cart module");
            return RECOMP_CART_ERR_ROM_HASH;
        }
    }

    set_err(err_buf, err_buf_size, "");
    return RECOMP_CART_OK;
}

void recomp_gbrt_bind_cart(const RecompCartDescriptor* desc) {
    g_active_cart = desc;
}

const RecompCartDescriptor* recomp_gbrt_get_bound_cart(void) {
    return g_active_cart;
}

void recomp_gbrt_set_force_interpreter(bool force) {
    g_force_interpreter = force;
}

bool recomp_gbrt_get_force_interpreter(void) {
    return g_force_interpreter;
}

/* Strong overrides of weak gb_dispatch / gb_dispatch_call defined in gbrt.c */
void gb_dispatch(GBContext* ctx, uint16_t addr) {
    if (!ctx) {
        return;
    }
    if (g_force_interpreter || !g_active_cart || !g_active_cart->dispatch) {
        ctx->pc = addr;
        gb_interpret(ctx, addr);
        return;
    }
    g_active_cart->dispatch(ctx, addr);
}

void gb_dispatch_call(GBContext* ctx, uint16_t addr) {
    if (!ctx) {
        return;
    }
    if (g_force_interpreter || !g_active_cart || !g_active_cart->dispatch_call) {
        ctx->pc = addr;
        gb_interpret(ctx, addr);
        return;
    }
    g_active_cart->dispatch_call(ctx, addr);
}

/* ============================================================================
 * Joypad Helper
 * ========================================================================== */

void recomp_gbrt_set_joypad_mask(GBContext* ctx, uint8_t input_mask) {
    const uint8_t prev_dpad = g_joypad_dpad;
    const uint8_t prev_buttons = g_joypad_buttons;

    uint8_t new_dpad = 0xFFu;
    if (input_mask & RECOMP_INPUT_RIGHT)  new_dpad &= (uint8_t)~0x01u;
    if (input_mask & RECOMP_INPUT_LEFT)   new_dpad &= (uint8_t)~0x02u;
    if (input_mask & RECOMP_INPUT_UP)     new_dpad &= (uint8_t)~0x04u;
    if (input_mask & RECOMP_INPUT_DOWN)   new_dpad &= (uint8_t)~0x08u;

    uint8_t new_buttons = 0xFFu;
    if (input_mask & RECOMP_INPUT_A)      new_buttons &= (uint8_t)~0x01u;
    if (input_mask & RECOMP_INPUT_B)      new_buttons &= (uint8_t)~0x02u;
    if (input_mask & RECOMP_INPUT_SELECT) new_buttons &= (uint8_t)~0x04u;
    if (input_mask & RECOMP_INPUT_START)  new_buttons &= (uint8_t)~0x08u;

    g_joypad_dpad = new_dpad;
    g_joypad_buttons = new_buttons;

    if (ctx && ctx->joypad) {
        GBJoypadState* jp = (GBJoypadState*)ctx->joypad;
        jp->dpad = new_dpad;
        jp->buttons = new_buttons;
    }

    const uint8_t pressed_dpad = (uint8_t)(prev_dpad & (uint8_t)~new_dpad);
    const uint8_t pressed_buttons = (uint8_t)(prev_buttons & (uint8_t)~new_buttons);
    if (ctx && (pressed_dpad != 0u || pressed_buttons != 0u)) {
        ctx->io[0x0F] |= 0x10u; /* IF bit 4: Joypad IRQ */
        if (ctx->halted) {
            ctx->halted = 0;
        }
        if (ctx->stop_mode_active) {
            ctx->stop_mode_active = 0;
        }
    }
}

/* ============================================================================
 * Framebuffer Conversion (GBPPU -> GLES 3.0 RGBA8888)
 * ========================================================================== */

/* Packed [R, G, B, A] bytes for 4 DMG shades (0 = lightest, 3 = darkest) */
static const uint8_t kDmgPalettes[4][4][4] = {
    /* RECOMP_DMG_PALETTE_GRAYSCALE (neutral for shader tinting) */
    {
        { 0xFFu, 0xFFu, 0xFFu, 0xFFu },
        { 0xAAu, 0xAAu, 0xAAu, 0xFFu },
        { 0x55u, 0x55u, 0x55u, 0xFFu },
        { 0x00u, 0x00u, 0x00u, 0xFFu },
    },
    /* RECOMP_DMG_PALETTE_CLASSIC (pea-green reflective LCD) */
    {
        { 0xE0u, 0xF8u, 0xD0u, 0xFFu },
        { 0x88u, 0xC0u, 0x70u, 0xFFu },
        { 0x34u, 0x68u, 0x56u, 0xFFu },
        { 0x08u, 0x18u, 0x20u, 0xFFu },
    },
    /* RECOMP_DMG_PALETTE_POCKET (high-contrast silver-green) */
    {
        { 0xE8u, 0xECu, 0xE4u, 0xFFu },
        { 0xA4u, 0xACu, 0xA0u, 0xFFu },
        { 0x58u, 0x60u, 0x56u, 0xFFu },
        { 0x14u, 0x18u, 0x14u, 0xFFu },
    },
    /* RECOMP_DMG_PALETTE_LIGHT (Game Boy Light teal) */
    {
        { 0x00u, 0xE8u, 0xC6u, 0xFFu },
        { 0x00u, 0xB4u, 0x9Au, 0xFFu },
        { 0x00u, 0x74u, 0x66u, 0xFFu },
        { 0x00u, 0x34u, 0x30u, 0xFFu },
    },
};

void recomp_gbrt_convert_frame_rgba8888(
    const GBContext* ctx,
    RecompDmgPalette dmg_palette,
    uint8_t* out_rgba8888) {
    if (!ctx || !ctx->ppu || !out_rgba8888) {
        return;
    }

    const GBPPU* ppu = (const GBPPU*)ctx->ppu;
    const bool is_cgb = (ctx->config.model == GB_MODEL_CGB) &&
                        !ctx->config.cgb_compatibility_mode;

    if (is_cgb) {
        for (size_t i = 0; i < GB_FRAMEBUFFER_SIZE; ++i) {
            const uint16_t c = ppu->color_framebuffer[i];
            const uint8_t r5 = (uint8_t)((c >> 0) & 0x1Fu);
            const uint8_t g5 = (uint8_t)((c >> 5) & 0x1Fu);
            const uint8_t b5 = (uint8_t)((c >> 10) & 0x1Fu);
            out_rgba8888[i * 4 + 0] = (uint8_t)((r5 << 3) | (r5 >> 2));
            out_rgba8888[i * 4 + 1] = (uint8_t)((g5 << 3) | (g5 >> 2));
            out_rgba8888[i * 4 + 2] = (uint8_t)((b5 << 3) | (b5 >> 2));
            out_rgba8888[i * 4 + 3] = 0xFFu;
        }
    } else {
        int pal_idx = (int)dmg_palette;
        if (pal_idx < 0 || pal_idx > 3) {
            pal_idx = 0;
        }
        for (size_t i = 0; i < GB_FRAMEBUFFER_SIZE; ++i) {
            const uint8_t shade = ppu->framebuffer[i] & 0x03u;
            const uint8_t* rgba = kDmgPalettes[pal_idx][shade];
            out_rgba8888[i * 4 + 0] = rgba[0];
            out_rgba8888[i * 4 + 1] = rgba[1];
            out_rgba8888[i * 4 + 2] = rgba[2];
            out_rgba8888[i * 4 + 3] = rgba[3];
        }
    }
}

/* ============================================================================
 * Minimal Self-Contained SHA-256 (FIPS 180-4)
 * ========================================================================== */

static const uint32_t kSha256K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u,
    0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
    0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu,
    0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
    0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
    0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
    0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u,
    0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
    0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

static inline uint32_t rotr32(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32u - n));
}

static void sha256_transform(uint32_t state[8], const uint8_t block[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = ((uint32_t)block[i * 4 + 0] << 24) |
               ((uint32_t)block[i * 4 + 1] << 16) |
               ((uint32_t)block[i * 4 + 2] << 8)  |
               ((uint32_t)block[i * 4 + 3]);
    }
    for (int i = 16; i < 64; ++i) {
        const uint32_t s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >> 3);
        const uint32_t s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
    uint32_t e = state[4], f = state[5], g = state[6], h = state[7];

    for (int i = 0; i < 64; ++i) {
        const uint32_t s1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
        const uint32_t ch = (e & f) ^ ((~e) & g);
        const uint32_t temp1 = h + s1 + ch + kSha256K[i] + w[i];
        const uint32_t s0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
        const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        const uint32_t temp2 = s0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }

    state[0] += a; state[1] += b; state[2] += c; state[3] += d;
    state[4] += e; state[5] += f; state[6] += g; state[7] += h;
}

void recomp_sha256(const uint8_t* data, size_t len, uint8_t out_hash[32]) {
    uint32_t state[8] = {
        0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
    };

    size_t offset = 0;
    while (len - offset >= 64) {
        sha256_transform(state, data + offset);
        offset += 64;
    }

    uint8_t tail[128];
    memset(tail, 0, sizeof(tail));
    const size_t rem = len - offset;
    if (rem > 0 && data != NULL) {
        memcpy(tail, data + offset, rem);
    }
    tail[rem] = 0x80u;

    const size_t total_blocks = (rem + 1 + 8 <= 64) ? 1u : 2u;
    const uint64_t bit_len = (uint64_t)len * 8u;
    const size_t len_pos = total_blocks * 64u - 8u;
    for (int i = 0; i < 8; ++i) {
        tail[len_pos + (size_t)i] = (uint8_t)(bit_len >> (56 - i * 8));
    }

    sha256_transform(state, tail);
    if (total_blocks == 2u) {
        sha256_transform(state, tail + 64);
    }

    for (int i = 0; i < 8; ++i) {
        out_hash[i * 4 + 0] = (uint8_t)(state[i] >> 24);
        out_hash[i * 4 + 1] = (uint8_t)(state[i] >> 16);
        out_hash[i * 4 + 2] = (uint8_t)(state[i] >> 8);
        out_hash[i * 4 + 3] = (uint8_t)(state[i]);
    }
}
