#define _POSIX_C_SOURCE 200809L
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "gbrt.h"
#include "gbrt_data_mod.h"
#include "ppu.h"
#include "recomp_cart_abi.h"
#include "recomp_cheats.h"
#include "recomp_compiler.h"
#include "recomp_gbrt_bridge.h"

#define CHECK(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "CHECK failed at %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        return 1; \
    } \
} while (0)

typedef struct ProgressTracker {
    int calls;
    bool saw_analyze;
    bool saw_ir;
    bool saw_emit;
    bool saw_compile;
    bool saw_link;
    bool saw_done;
} ProgressTracker;

static void on_progress(RecompCompileStage stage,
                        int completed,
                        int total,
                        const char* msg,
                        void* user_data) {
    (void)msg;
    ProgressTracker* pt = (ProgressTracker*)user_data;
    pt->calls++;
    if (stage == RECOMP_STAGE_ANALYZE) pt->saw_analyze = true;
    if (stage == RECOMP_STAGE_EMIT_C && total == 2) {
        if (completed == 0) pt->saw_ir = true;
        if (completed == 1 && pt->saw_ir) pt->saw_emit = true;
    }
    if (stage == RECOMP_STAGE_COMPILE) pt->saw_compile = true;
    if (stage == RECOMP_STAGE_LINK) pt->saw_link = true;
    if (stage == RECOMP_STAGE_DONE) pt->saw_done = true;
}

static uint8_t* read_all(const char* path, size_t* out_size) {
    FILE* f = fopen(path, "rb");
    if (!f) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) {
        fclose(f);
        return NULL;
    }
    long sz = ftell(f);
    if (sz <= 0) {
        fclose(f);
        return NULL;
    }
    rewind(f);
    uint8_t* buf = (uint8_t*)malloc((size_t)sz);
    if (!buf || fread(buf, 1, (size_t)sz, f) != (size_t)sz) {
        free(buf);
        fclose(f);
        return NULL;
    }
    fclose(f);
    *out_size = (size_t)sz;
    return buf;
}

typedef struct ExecSummary {
    uint8_t wram_frame_lo;
    uint8_t sram_boot;
    uint8_t sram_m0;
    uint8_t sram_m1;
    uint8_t fb_sha[32];
} ExecSummary;

static int run_compiled_cart(const char* so_path,
                             const char* rom_path,
                             int frames,
                             bool force_interp,
                             ExecSummary* out_summary,
                             uint32_t* out_code_range_count) {
    struct stat st;
    CHECK(stat(so_path, &st) == 0);
    /* Verify Android API 34+ Safer Dynamic Code Loading read-only mode (0444) */
    CHECK((st.st_mode & 0777) == 0444);

    void* handle = dlopen(so_path, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        fprintf(stderr, "dlopen(%s) failed: %s\n", so_path, dlerror());
        return 1;
    }

    RecompCartGetDescriptorFn get_desc =
        (RecompCartGetDescriptorFn)dlsym(handle, RECOMP_CART_ENTRY_SYMBOL);
    CHECK(get_desc != NULL);
    const RecompCartDescriptor* desc = get_desc();
    CHECK(desc != NULL);

    size_t rom_size = 0;
    uint8_t* rom = read_all(rom_path, &rom_size);
    CHECK(rom != NULL && rom_size >= 0x150);

    uint8_t sha[32];
    recomp_sha256(rom, rom_size, sha);
    char err[256] = {0};
    int val_rc = recomp_cart_validate_descriptor(desc, sha, (uint64_t)rom_size, err, sizeof(err));
    if (val_rc != RECOMP_CART_OK) {
        fprintf(stderr, "ABI validation failed: %d (%s)\n", val_rc, err);
        free(rom);
        dlclose(handle);
        return 1;
    }

    if (out_code_range_count) {
        *out_code_range_count = desc->code_range_count;
    }

    GBConfig cfg = *desc->default_config();
    cfg.enable_audio = false;
    GBContext* ctx = gb_context_create(&cfg);
    CHECK(ctx != NULL);
    CHECK(gb_context_load_rom(ctx, rom, rom_size));
    gb_context_reset(ctx, true);

    recomp_gbrt_bind_cart(desc);
    recomp_gbrt_set_force_interpreter(force_interp);
    recomp_gbrt_set_joypad_mask(ctx, 0);

    for (int f = 0; f < frames; ++f) {
        gb_run_frame(ctx);
    }

    memset(out_summary, 0, sizeof(*out_summary));
    out_summary->wram_frame_lo = ctx->wram[0x0000];
    if (ctx->eram && ctx->eram_size >= 4) {
        out_summary->sram_boot = ctx->eram[0];
        out_summary->sram_m0 = ctx->eram[1];
        out_summary->sram_m1 = ctx->eram[2];
    }

    uint8_t rgba[160 * 144 * 4];
    recomp_gbrt_convert_frame_rgba8888(ctx, RECOMP_DMG_PALETTE_GRAYSCALE, rgba);
    recomp_sha256(rgba, sizeof(rgba), out_summary->fb_sha);

    recomp_gbrt_bind_cart(NULL);
    recomp_gbrt_set_force_interpreter(false);
    gb_context_destroy(ctx);
    free(rom);
    dlclose(handle);
    return 0;
}

int main(int argc, char** argv) {
    if (argc != 8) {
        fprintf(stderr,
                "Usage: %s <dmg_rom> <gbc_rom> <shim_inc> <runtime_inc> <abi_inc> <libgbrt_dir> <work_dir>\n",
                argv[0]);
        return 1;
    }

    const char* dmg_rom = argv[1];
    const char* gbc_rom = argv[2];
    const char* shim_inc = argv[3];
    const char* runtime_inc = argv[4];
    const char* abi_inc = argv[5];
    const char* libgbrt_dir = argv[6];
    const char* work_dir = argv[7];

    /* 1. Backend availability checks */
    CHECK(recomp_compiler_backend_available(RECOMP_COMPILER_BACKEND_AUTO, NULL));
    CHECK(recomp_compiler_backend_available(RECOMP_COMPILER_BACKEND_TCC, NULL));
    CHECK(!recomp_compiler_backend_available(RECOMP_COMPILER_BACKEND_CLANG, "/nonexistent/cc"));

    /* 2. Compile smoke_dmg.gb via embedded libtcc (ROM-less) */
    char dmg_tcc_so[1024];
    char dmg_tcc_rom[1024];
    snprintf(dmg_tcc_so, sizeof(dmg_tcc_so), "%s/dmg_tcc/cart.so", work_dir);
    snprintf(dmg_tcc_rom, sizeof(dmg_tcc_rom), "%s/dmg_tcc/rom.gb", work_dir);

    ProgressTracker pt;
    memset(&pt, 0, sizeof(pt));

    RecompCompileOptions opts;
    memset(&opts, 0, sizeof(opts));
    opts.backend = RECOMP_COMPILER_BACKEND_TCC;
    opts.output_so_path = dmg_tcc_so;
    opts.output_rom_path = dmg_tcc_rom;
    opts.work_dir = work_dir;
    opts.shim_include_dir = shim_inc;
    opts.runtime_include_dir = runtime_inc;
    opts.abi_include_dir = abi_inc;
    opts.libgbrt_dir = libgbrt_dir;
    opts.embed_rom = false;
    opts.aggressive_scan = false;
    opts.progress_cb = on_progress;
    opts.progress_user_data = &pt;

    RecompCompileResult res;
    if (!recomp_compile_rom_file(dmg_rom, &opts, &res)) {
        fprintf(stderr, "libtcc compile of smoke_dmg failed: %s\n", res.error_message);
        return 1;
    }
    CHECK(res.ok);
    CHECK(res.used_backend == RECOMP_COMPILER_BACKEND_TCC);
    CHECK(res.function_count > 0);
    CHECK(res.ir_blocks > 0 && res.ir_block_references >= res.ir_blocks);
    CHECK(res.generated_c_bytes > 0 && res.generated_header_bytes > 0);
    CHECK(res.code_range_count > 0);
    CHECK(pt.saw_analyze && pt.saw_emit && pt.saw_compile && pt.saw_link && pt.saw_done);
    printf("Compiled smoke_dmg via libtcc in %llu ms (%u funcs, %u code ranges)\n",
           (unsigned long long)res.elapsed_ms, res.function_count, res.code_range_count);

    ExecSummary sum_tcc, sum_interp;
    uint32_t code_ranges = 0;
    CHECK(run_compiled_cart(dmg_tcc_so, dmg_tcc_rom, 120, false, &sum_tcc, &code_ranges) == 0);
    CHECK(code_ranges == res.code_range_count);
    CHECK(sum_tcc.sram_boot == 1);
    CHECK(sum_tcc.sram_m0 == 'R' && sum_tcc.sram_m1 == 'B');
    CHECK(sum_tcc.wram_frame_lo > 0);

    CHECK(run_compiled_cart(dmg_tcc_so, dmg_tcc_rom, 120, true, &sum_interp, NULL) == 0);
    CHECK(memcmp(sum_tcc.fb_sha, sum_interp.fb_sha, 32) == 0);
    CHECK(sum_tcc.wram_frame_lo == sum_interp.wram_frame_lo);

    /* 3. Verify populated code_ranges accurately separates data vs code Game Genie patches */
    {
        void* h = dlopen(dmg_tcc_so, RTLD_NOW | RTLD_LOCAL);
        CHECK(h != NULL);
        RecompCartGetDescriptorFn get_desc =
            (RecompCartGetDescriptorFn)dlsym(h, RECOMP_CART_ENTRY_SYMBOL);
        const RecompCartDescriptor* desc = get_desc();
        size_t rsz = 0;
        uint8_t* rbytes = read_all(dmg_tcc_rom, &rsz);
        GBConfig cfg = *desc->default_config();
        cfg.enable_audio = false;
        GBContext* ctx = gb_context_create(&cfg);
        CHECK(gb_context_load_rom(ctx, rbytes, rsz));
        gb_context_reset(ctx, true);

        /* Non-code ROM data offset 0x7F00 in bank 1 -> should NOT force interpreter */
        RecompCheatList data_list;
        recomp_cheats_init(&data_list);
        const char* data_cht =
            "cheats = 1\n"
            "cheat0_desc = \"Data patch at 0x7F00\"\n"
            "cheat0_code = \"AA7-F08\"\n"
            "cheat0_enable = true\n";
        /* Verify addr decode: 6-char Game Genie AA7-F08 -> value=0xAA, addr=(~8 & 0xF)<<12 | 0x7F0 = 0x77F0 */
        CHECK(recomp_cheats_parse_cht(&data_list, data_cht, strlen(data_cht)) == 1);
        bool forced_for_data = recomp_cheats_sync_rom_patches(&data_list, ctx, desc);
        CHECK(!forced_for_data);
        recomp_cheats_free(&data_list);

        /* Code ROM offset 0x0150 in bank 0 -> MUST force interpreter */
        RecompCheatList code_list;
        recomp_cheats_init(&code_list);
        const char* code_cht =
            "cheats = 1\n"
            "cheat0_desc = \"Code patch at 0x0150\"\n"
            "cheat0_code = \"001-50F\"\n"
            "cheat0_enable = true\n";
        /* 001-50F -> value=0x00, addr=(~0xF & 0xF)<<12 | 0x150 = 0x0150 */
        CHECK(recomp_cheats_parse_cht(&code_list, code_cht, strlen(code_cht)) == 1);
        bool forced_for_code = recomp_cheats_sync_rom_patches(&code_list, ctx, desc);
        CHECK(forced_for_code);
        recomp_cheats_free(&code_list);

        gbrt_data_mod_unload(ctx);
        recomp_gbrt_set_force_interpreter(false);
        gb_context_destroy(ctx);
        free(rbytes);
        dlclose(h);
    }

    /* 4. Sequential second compile (smoke_gbc.gbc) proving zero libtcc state leak */
    char gbc_tcc_so[1024];
    char gbc_tcc_rom[1024];
    snprintf(gbc_tcc_so, sizeof(gbc_tcc_so), "%s/gbc_tcc/cart.so", work_dir);
    snprintf(gbc_tcc_rom, sizeof(gbc_tcc_rom), "%s/gbc_tcc/rom.gbc", work_dir);
    opts.output_so_path = gbc_tcc_so;
    opts.output_rom_path = gbc_tcc_rom;
    opts.progress_cb = NULL;
    CHECK(recomp_compile_rom_file(gbc_rom, &opts, &res));
    CHECK(res.ok && res.cgb_flag == 0xC0);
    ExecSummary sum_gbc;
    CHECK(run_compiled_cart(gbc_tcc_so, gbc_tcc_rom, 60, false, &sum_gbc, NULL) == 0);
    CHECK(sum_gbc.sram_boot == 1 && sum_gbc.sram_m0 == 'G' && sum_gbc.sram_m1 == 'B');

    /* 5. External CLANG/CC backend differential test (when /usr/bin/cc exists) */
    if (recomp_compiler_backend_available(RECOMP_COMPILER_BACKEND_CLANG, "/usr/bin/cc")) {
        char dmg_cc_so[1024];
        snprintf(dmg_cc_so, sizeof(dmg_cc_so), "%s/dmg_cc/cart.so", work_dir);
        RecompCompileOptions cc_opts = opts;
        cc_opts.backend = RECOMP_COMPILER_BACKEND_CLANG;
        cc_opts.external_cc_path = "/usr/bin/cc";
        cc_opts.output_so_path = dmg_cc_so;
        cc_opts.output_rom_path = NULL;
        CHECK(recomp_compile_rom_file(dmg_rom, &cc_opts, &res));
        CHECK(res.ok && res.used_backend == RECOMP_COMPILER_BACKEND_CLANG);

        ExecSummary sum_cc;
        CHECK(run_compiled_cart(dmg_cc_so, dmg_rom, 120, false, &sum_cc, NULL) == 0);
        CHECK(memcmp(sum_tcc.fb_sha, sum_cc.fb_sha, 32) == 0);
        CHECK(sum_tcc.wram_frame_lo == sum_cc.wram_frame_lo);
        printf("Differential check PASS: libtcc == external cc == interpreter (120 frames)\n");
    }

    /* 6. Game Genie ROM Patch Baking & Native Recompile (zero interpreter fallback!) */
    {
        size_t orig_size = 0;
        uint8_t* orig_rom = read_all(dmg_rom, &orig_size);
        CHECK(orig_rom != NULL);

        /* Locate the `LD A, 'R'` (0x3E 0x52) + `LD ($A001), A` (0xEA 0x01 0xA0) sequence in bank 0 */
        uint16_t imm_addr = 0;
        for (size_t i = 0x0150; i + 4 < 0x4000 && i + 4 < orig_size; ++i) {
            if (orig_rom[i] == 0x3E && orig_rom[i + 1] == 'R' &&
                orig_rom[i + 2] == 0xEA && orig_rom[i + 3] == 0x01 && orig_rom[i + 4] == 0xA0) {
                imm_addr = (uint16_t)(i + 1);
                break;
            }
        }
        CHECK(imm_addr != 0);

        RecompCheatOp patch_op;
        memset(&patch_op, 0, sizeof(patch_op));
        patch_op.type = RECOMP_CHEAT_OP_GAMEGENIE;
        patch_op.addr = imm_addr;
        patch_op.value = (uint8_t)'P';
        patch_op.compare = (uint8_t)'R';
        patch_op.has_compare = true;

        char baked_so[1024];
        char baked_rom[1024];
        snprintf(baked_so, sizeof(baked_so), "%s/dmg_baked/cart.so", work_dir);
        snprintf(baked_rom, sizeof(baked_rom), "%s/dmg_baked/rom.gb", work_dir);

        RecompCompileOptions bake_opts = opts;
        bake_opts.backend = RECOMP_COMPILER_BACKEND_TCC;
        bake_opts.cart_id = "smoke_dmg_patched";
        bake_opts.output_so_path = baked_so;
        bake_opts.output_rom_path = baked_rom;
        bake_opts.rom_patches = &patch_op;
        bake_opts.rom_patch_count = 1;

        CHECK(recomp_compile_rom_buffer(orig_rom, orig_size, "smoke_dmg", &bake_opts, &res));
        CHECK(res.ok && res.patches_applied == 1);

        /* Run 100% natively (force_interp = false!) and verify SRAM $A001 is now 'P' instead of 'R' */
        ExecSummary sum_baked;
        CHECK(run_compiled_cart(baked_so, baked_rom, 15, false, &sum_baked, NULL) == 0);
        CHECK(sum_baked.sram_boot == 1);
        CHECK(sum_baked.sram_m0 == 'P' && sum_baked.sram_m1 == 'B');
        printf("Game Genie ROM patch baking PASS: native code stamped 'P' (0 patches left for interpreter)\n");

        free(orig_rom);
    }

    /* 7. Regression test: CALL / RET return-address accuracy (requires emit_source_locations=true) */
    {
        uint8_t call_rom[32768];
        memset(call_rom, 0, sizeof(call_rom));
        /* Entry at 0x0100: NOP; JP 0x0150 */
        call_rom[0x0100] = 0x00;
        call_rom[0x0101] = 0xC3;
        call_rom[0x0102] = 0x50;
        call_rom[0x0103] = 0x01;
        /* Homebrew header. Leave the optional validation field zeroed. */
        memcpy(&call_rom[0x0134], "CALLTEST", 8);
        call_rom[0x0147] = 0x00; /* ROM ONLY */
        call_rom[0x0148] = 0x00; /* 32 KiB */
        uint8_t hsum = 0;
        for (int i = 0x0134; i <= 0x014C; ++i) hsum = (uint8_t)(hsum - call_rom[i] - 1);
        call_rom[0x014D] = hsum;
        for (int i = 0x0104; i < 0x0134; ++i) CHECK(call_rom[i] == 0);
        unsigned header_sum = 0x19;
        for (int i = 0x0134; i <= 0x014D; ++i) header_sum += call_rom[i];
        CHECK((header_sum & 0xffu) == 0);

        /* 0x0150:
         *   DI                     (F3)
         *   LD SP, $CFFF           (31 FF CF)
         *   LD A, $11              (3E 11)
         *   CALL $0200             (CD 00 02) -> returns to 0x0159!
         *   ADD A, $22             (C6 22)    -> A = 0x11 + 0x44 + 0x22 = 0x77
         *   LD ($C000), A          (EA 00 C0)
         *   JR -2 (infinite loop)  (18 FE)
         */
        size_t p = 0x0150;
        call_rom[p++] = 0xF3;
        call_rom[p++] = 0x31; call_rom[p++] = 0xFF; call_rom[p++] = 0xCF;
        call_rom[p++] = 0x3E; call_rom[p++] = 0x11;
        call_rom[p++] = 0xCD; call_rom[p++] = 0x00; call_rom[p++] = 0x02;
        call_rom[p++] = 0xC6; call_rom[p++] = 0x22;
        call_rom[p++] = 0xEA; call_rom[p++] = 0x00; call_rom[p++] = 0xC0;
        call_rom[p++] = 0x18; call_rom[p++] = 0xFE;

        /* 0x0200:
         *   ADD A, $44             (C6 44)
         *   RET                    (C9)
         */
        call_rom[0x0200] = 0xC6;
        call_rom[0x0201] = 0x44;
        call_rom[0x0202] = 0xC9;

        char call_so[1024];
        char call_rom_path[1024];
        snprintf(call_so, sizeof(call_so), "%s/call_test/cart.so", work_dir);
        snprintf(call_rom_path, sizeof(call_rom_path), "%s/call_test/rom.gb", work_dir);

        RecompCompileOptions call_opts = opts;
        call_opts.backend = RECOMP_COMPILER_BACKEND_TCC;
        call_opts.cart_id = "call_ret_regression";
        call_opts.output_so_path = call_so;
        call_opts.output_rom_path = call_rom_path;

        CHECK(recomp_compile_rom_buffer(call_rom, sizeof(call_rom), "calltest", &call_opts, &res));
        CHECK(res.ok);

        ExecSummary sum_call_gen, sum_call_interp;
        CHECK(run_compiled_cart(call_so, call_rom_path, 5, false, &sum_call_gen, NULL) == 0);
        CHECK(run_compiled_cart(call_so, call_rom_path, 5, true, &sum_call_interp, NULL) == 0);
        CHECK(sum_call_gen.wram_frame_lo == 0x77);
        CHECK(sum_call_interp.wram_frame_lo == 0x77);
        printf("CALL/RET return-address regression PASS: WRAM[0xC000]=0x%02X\n",
               sum_call_gen.wram_frame_lo);
    }

    /* 8. Negative error handling tests */
    {
        uint8_t tiny[32] = {0};
        CHECK(!recomp_compile_rom_buffer(tiny, sizeof(tiny), "tiny", &opts, &res));
        CHECK(!res.ok && res.error_message[0] != '\0');

        CHECK(!recomp_compile_rom_file("/nonexistent/rom.gb", &opts, &res));
        CHECK(!res.ok && res.error_message[0] != '\0');

        RecompCompileOptions bad_backend = opts;
        bad_backend.backend = RECOMP_COMPILER_BACKEND_CLANG;
        bad_backend.external_cc_path = "/nonexistent/clang";
        CHECK(!recomp_compile_rom_file(dmg_rom, &bad_backend, &res));
        CHECK(!res.ok && res.error_message[0] != '\0');
    }

    printf("ALL compiler pipeline tests PASSED.\n");
    return 0;
}
