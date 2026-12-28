#ifndef RECOMP_GBRT_BRIDGE_H
#define RECOMP_GBRT_BRIDGE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "gbrt.h"
#include "recomp_cart_abi.h"

#ifdef __cplusplus
extern "C" {
#endif

/* Validation error codes returned by recomp_cart_validate_descriptor() */
enum {
    RECOMP_CART_OK                  =  0,
    RECOMP_CART_ERR_NULL            = -1,
    RECOMP_CART_ERR_BAD_MAGIC       = -2,
    RECOMP_CART_ERR_ABI_MISMATCH    = -3,
    RECOMP_CART_ERR_STRUCT_SIZE     = -4,
    RECOMP_CART_ERR_LAYOUT_MISMATCH = -5,
    RECOMP_CART_ERR_MISSING_ENTRY   = -6,
    RECOMP_CART_ERR_ROM_SIZE        = -7,
    RECOMP_CART_ERR_ROM_HASH        = -8,
};

/* Active-HIGH joypad bitmask passed to recomp_gbrt_set_joypad_mask() */
enum {
    RECOMP_INPUT_RIGHT  = (1u << 0),
    RECOMP_INPUT_LEFT   = (1u << 1),
    RECOMP_INPUT_UP     = (1u << 2),
    RECOMP_INPUT_DOWN   = (1u << 3),
    RECOMP_INPUT_A      = (1u << 4),
    RECOMP_INPUT_B      = (1u << 5),
    RECOMP_INPUT_SELECT = (1u << 6),
    RECOMP_INPUT_START  = (1u << 7),
};

/* DMG 4-shade palette presets for RGBA8888 staging conversion */
typedef enum RecompDmgPalette {
    RECOMP_DMG_PALETTE_GRAYSCALE = 0, /* Neutral white->black (ideal for DMG shader presets) */
    RECOMP_DMG_PALETTE_CLASSIC   = 1, /* Classic DMG pea-green */
    RECOMP_DMG_PALETTE_POCKET    = 2, /* Game Boy Pocket silver-gray */
    RECOMP_DMG_PALETTE_LIGHT     = 3, /* Game Boy Light teal */
} RecompDmgPalette;

/* Returns libgbrt.so's compile-time GBContext layout fingerprint. */
RecompContextLayoutCheck recomp_gbrt_get_layout_check(void);

/* Validates a loaded cart descriptor against libgbrt.so's ABI & layout.
 * If expected_rom_sha256 != NULL, also verifies rom_sha256 (and rom_size if expected_rom_size > 0).
 * Returns RECOMP_CART_OK (0) on success, or a negative RECOMP_CART_ERR_* code. */
int recomp_cart_validate_descriptor(
    const RecompCartDescriptor* desc,
    const uint8_t* expected_rom_sha256,
    uint64_t expected_rom_size,
    char* err_buf,
    size_t err_buf_size);

/* Bind or unbind (desc == NULL) the active cart descriptor for gb_dispatch(). */
void recomp_gbrt_bind_cart(const RecompCartDescriptor* desc);
const RecompCartDescriptor* recomp_gbrt_get_bound_cart(void);

/* Control interpreter fallback override (e.g., for Game Genie ROM code patches). */
void recomp_gbrt_set_force_interpreter(bool force);
bool recomp_gbrt_get_force_interpreter(void);

/* Update active-low joypad registers and request joypad IRQ on any press edge. */
void recomp_gbrt_set_joypad_mask(GBContext* ctx, uint8_t input_mask);

/* Convert GBPPU output (160x144) into packed RGBA8888 (bytes [R,G,B,A] in memory)
 * suitable for GLES 3.0 GL_RGBA / GL_UNSIGNED_BYTE upload. */
void recomp_gbrt_convert_frame_rgba8888(
    const GBContext* ctx,
    RecompDmgPalette dmg_palette,
    uint8_t* out_rgba8888);

/* Pure-C SHA-256 helper for ROM/BIOS identity validation without external crypto deps. */
void recomp_sha256(const uint8_t* data, size_t len, uint8_t out_hash[32]);

#ifdef __cplusplus
}
#endif

#endif /* RECOMP_GBRT_BRIDGE_H */
