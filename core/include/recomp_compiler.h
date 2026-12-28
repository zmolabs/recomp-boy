#ifndef RECOMP_COMPILER_H
#define RECOMP_COMPILER_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "recomp_cheats.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef enum RecompCompilerBackend {
    RECOMP_COMPILER_BACKEND_AUTO  = 0, /* Embedded libtcc first, fallback to external clang/cc */
    RECOMP_COMPILER_BACKEND_TCC   = 1, /* Embedded libtcc (fast, zero-sysroot, disk .so output) */
    RECOMP_COMPILER_BACKEND_CLANG = 2, /* External clang/cc driver (W^X nativeLibraryDir or host cc) */
} RecompCompilerBackend;

typedef enum RecompCompileStage {
    RECOMP_STAGE_PREPARE   = 0,
    RECOMP_STAGE_PATCH_ROM = 1,
    RECOMP_STAGE_ANALYZE   = 2,
    RECOMP_STAGE_EMIT_C    = 3, /* 0/2 starts graph construction, 1/2 starts lowering and C emission */
    RECOMP_STAGE_COMPILE   = 4,
    RECOMP_STAGE_LINK      = 5,
    RECOMP_STAGE_DONE      = 6,
} RecompCompileStage;

typedef void (*RecompCompileProgressFn)(
    RecompCompileStage stage,
    int completed_units,
    int total_units,
    const char* message,
    void* user_data);

typedef struct RecompCompileOptions {
    RecompCompilerBackend backend;

    /* Optional cart_id override; auto-derived from ROM title + SHA-256 prefix if NULL/empty. */
    const char* cart_id;

    /* Required output path for the compiled cart .so (atomically replaced & chmod 0444). */
    const char* output_so_path;

    /* Optional output path where the (possibly Game Genie patched) ROM bytes are saved atomically. */
    const char* output_rom_path;

    /* Required writable scratch directory for intermediate generated .c and .o files. */
    const char* work_dir;

    /* Include directories for compiling generated C11 cart code.
     * shim_include_dir is required for RECOMP_COMPILER_BACKEND_TCC (zero-sysroot C11 headers). */
    const char* shim_include_dir;
    const char* runtime_include_dir;
    const char* abi_include_dir;

    /* Directory containing libgbrt.so (nativeLibraryDir on Android, build/lib on host). */
    const char* libgbrt_dir;

    /* Optional path to external clang/cc driver for RECOMP_COMPILER_BACKEND_CLANG. */
    const char* external_cc_path;

    /* false = ROM-less cart module (default on-device); true = embed ROM bytes in cart.so. */
    bool embed_rom;

    /* false = reachable-only analysis (fast, safe default); true = aggressive ROM scan. */
    bool aggressive_scan;

    /* Optional Game Genie ROM patches to bake permanently into the ROM prior to recompilation. */
    const RecompCheatOp* rom_patches;
    size_t rom_patch_count;

    /* Optional progress callback invoked synchronously on the compiler worker thread. */
    RecompCompileProgressFn progress_cb;
    void* progress_user_data;
} RecompCompileOptions;

typedef struct RecompCompileResult {
    bool ok;
    RecompCompilerBackend used_backend;
    char cart_id[64];
    char title[32];
    uint8_t rom_sha256[32];
    uint64_t rom_size;
    uint8_t mbc_type;
    uint8_t cgb_flag;
    uint8_t has_battery;
    uint8_t has_rtc;
    uint32_t function_count;
    uint32_t code_range_count;
    uint32_t patches_applied;
    uint64_t elapsed_ms;
    char error_message[512];
    /* Counts before code generation and file sizes before preprocessing. */
    uint64_t ir_blocks;
    uint64_t ir_block_references;
    uint64_t generated_c_bytes;
    uint64_t generated_header_bytes;
} RecompCompileResult;

/**
 * Apply Game Genie ROM patches directly to an in-memory ROM buffer, matching
 * recomp_cheats_sync_rom_patches() bank/compare semantics.
 * Returns number of byte locations modified (also written to out_applied if non-NULL).
 */
uint32_t recomp_apply_game_genie_patches(
    uint8_t* rom_data,
    size_t rom_size,
    const RecompCheatOp* ops,
    size_t op_count);

/**
 * Query whether a compiler backend is available in this build/environment.
 * For RECOMP_COMPILER_BACKEND_CLANG, checks external_cc_path (if non-NULL/executable).
 */
bool recomp_compiler_backend_available(
    RecompCompilerBackend backend,
    const char* external_cc_path);

/**
 * Compile an in-memory GB/GBC ROM buffer into a loadable Recomp Boy cart .so module
 * conforming to core/include/recomp_cart_abi.h (with accurate RecompCodeRange metadata).
 */
bool recomp_compile_rom_buffer(
    const uint8_t* rom_data,
    size_t rom_size,
    const char* rom_name,
    const RecompCompileOptions* opts,
    RecompCompileResult* out_result);

/**
 * Convenience wrapper that reads a .gb/.gbc ROM file from disk and calls recomp_compile_rom_buffer().
 */
bool recomp_compile_rom_file(
    const char* rom_path,
    const RecompCompileOptions* opts,
    RecompCompileResult* out_result);

#ifdef __cplusplus
}
#endif

#endif /* RECOMP_COMPILER_H */
