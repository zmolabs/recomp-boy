#ifndef RECOMP_CART_ABI_H
#define RECOMP_CART_ABI_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>
#include "gbrt.h"

#ifdef __cplusplus
extern "C" {
#endif

#define RECOMP_CART_ABI_MAGIC        0x54524352u /* "RCRT" little-endian */
#define RECOMP_CART_ABI_MAJOR        1u
#define RECOMP_CART_ABI_MINOR        0u

/* Compile-time flags that affect GBContext layout (must match libgbrt.so exactly) */
#define RECOMP_GBRT_FLAG_PERF_COUNTERS  (1u << 0)
#define RECOMP_GBRT_FLAG_NATIVE_PATCHES (1u << 1)

#ifdef GBRT_ENABLE_PERFORMANCE_COUNTERS
#define RECOMP_BUILD_FLAG_PERF RECOMP_GBRT_FLAG_PERF_COUNTERS
#else
#define RECOMP_BUILD_FLAG_PERF 0u
#endif

#ifdef GBRT_ENABLE_NATIVE_PATCHES
#define RECOMP_BUILD_FLAG_NP RECOMP_GBRT_FLAG_NATIVE_PATCHES
#else
#define RECOMP_BUILD_FLAG_NP 0u
#endif

#define RECOMP_GBRT_BUILD_FLAGS (RECOMP_BUILD_FLAG_PERF | RECOMP_BUILD_FLAG_NP)

/* Key field-offset fingerprint to detect silent GBContext struct drift across builds */
typedef struct RecompContextLayoutCheck {
    uint32_t sizeof_gb_context;
    uint32_t offset_pc;
    uint32_t offset_sp;
    uint32_t offset_f_z;
    uint32_t offset_stopped;
    uint32_t offset_rom_bank;
    uint32_t offset_wram;
    uint32_t offset_io;
    uint32_t offset_cycles;
    uint32_t build_flags;
} RecompContextLayoutCheck;

#define RECOMP_MAKE_LAYOUT_CHECK() { \
    (uint32_t)sizeof(GBContext), \
    (uint32_t)offsetof(GBContext, pc), \
    (uint32_t)offsetof(GBContext, sp), \
    (uint32_t)offsetof(GBContext, f_z), \
    (uint32_t)offsetof(GBContext, stopped), \
    (uint32_t)offsetof(GBContext, rom_bank), \
    (uint32_t)offsetof(GBContext, wram), \
    (uint32_t)offsetof(GBContext, io), \
    (uint32_t)offsetof(GBContext, cycles), \
    (uint32_t)RECOMP_GBRT_BUILD_FLAGS \
}

/* Optional ROM-code coverage range for Game Genie code-vs-data classification */
typedef struct RecompCodeRange {
    uint16_t bank;
    uint16_t start_addr;
    uint16_t end_addr; /* inclusive */
    uint16_t reserved;
} RecompCodeRange;

typedef struct RecompCartDescriptor {
    uint32_t magic;                        /* Must equal RECOMP_CART_ABI_MAGIC */
    uint16_t abi_major;                    /* Must equal RECOMP_CART_ABI_MAJOR */
    uint16_t abi_minor;                    /* Backward-compatible additions */
    uint32_t struct_size;                  /* sizeof(RecompCartDescriptor) */
    RecompContextLayoutCheck layout;       /* Must match libgbrt.so byte-for-byte */

    /* Cartridge identity */
    char     cart_id[64];                  /* Stable slug, e.g. "dmg-acid2" or SHA prefix */
    char     title[32];                    /* Header title (NUL-terminated) */
    uint8_t  rom_sha256[32];               /* Exact SHA-256 of the source ROM */
    uint64_t rom_size;                     /* Exact byte size of the source ROM */
    uint8_t  mbc_type;                     /* ROM header byte 0x0147 */
    uint8_t  cgb_flag;                     /* ROM header byte 0x0143 (0x00 / 0x80 / 0xC0) */
    uint8_t  has_battery;                  /* Derived from mbc_type */
    uint8_t  has_rtc;                      /* Derived from mbc_type (MBC3 timer) */

    /* Optional embedded ROM pointer:
     * - NULL: ROM-less cart module; shell supplies user ROM bytes (verified against rom_sha256).
     * - Non-NULL: Self-contained cart module (e.g., on-device build or legal homebrew). */
    const uint8_t* embedded_rom;

    /* Required execution entry points */
    const GBConfig* (*default_config)(void);
    void (*dispatch)(GBContext* ctx, uint16_t addr);
    void (*dispatch_call)(GBContext* ctx, uint16_t addr);

    /* Optional compiled code-range inventory (NULL/0 if omitted -> conservative fallback) */
    const RecompCodeRange* code_ranges;
    uint32_t code_range_count;
} RecompCartDescriptor;

typedef const RecompCartDescriptor* (*RecompCartGetDescriptorFn)(void);
#define RECOMP_CART_ENTRY_SYMBOL "recomp_cart_get_descriptor"

#ifdef __cplusplus
}
#endif

#endif /* RECOMP_CART_ABI_H */
