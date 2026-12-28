#define _POSIX_C_SOURCE 200809L
#include <dlfcn.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <time.h>

#include "gbrt.h"
#include "ppu.h"
#include "recomp_cart_abi.h"
#include "recomp_compiler.h"
#include "recomp_gbrt_bridge.h"
#include "recomp_rewind.h"
#include "recomp_scaling.h"
#include "recomp_snapshot.h"

typedef struct SerialBuf {
    char data[16384];
    size_t len;
    const char* stop_substr;
    bool matched;
} SerialBuf;

static SerialBuf g_serial;

static void on_serial_byte(GBContext* ctx, uint8_t byte) {
    (void)ctx;
    if (g_serial.len + 1 < sizeof(g_serial.data)) {
        g_serial.data[g_serial.len++] = (char)byte;
        g_serial.data[g_serial.len] = '\0';
    }
    if (g_serial.stop_substr && g_serial.stop_substr[0] != '\0') {
        if (strstr(g_serial.data, g_serial.stop_substr) != NULL ||
            strstr(g_serial.data, "Failed") != NULL) {
            g_serial.matched = true;
        }
    }
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static uint8_t* read_file_all(const char* path, size_t* out_size) {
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

static bool write_ppm_rgba(const char* path, const uint8_t* rgba) {
    FILE* f = fopen(path, "wb");
    if (!f) return false;
    fprintf(f, "P6\n%d %d\n255\n", RECOMP_GB_WIDTH, RECOMP_GB_HEIGHT);
    uint8_t rgb[RECOMP_GB_WIDTH * 3];
    for (int y = 0; y < RECOMP_GB_HEIGHT; ++y) {
        for (int x = 0; x < RECOMP_GB_WIDTH; ++x) {
            const size_t si = ((size_t)y * RECOMP_GB_WIDTH + (size_t)x) * 4u;
            rgb[x * 3 + 0] = rgba[si + 0];
            rgb[x * 3 + 1] = rgba[si + 1];
            rgb[x * 3 + 2] = rgba[si + 2];
        }
        if (fwrite(rgb, 1, sizeof(rgb), f) != sizeof(rgb)) {
            fclose(f);
            return false;
        }
    }
    return fclose(f) == 0;
}

static void hex_encode(const uint8_t* data, size_t len, char* out) {
    static const char kHex[] = "0123456789abcdef";
    for (size_t i = 0; i < len; ++i) {
        out[i * 2 + 0] = kHex[(data[i] >> 4) & 0xFu];
        out[i * 2 + 1] = kHex[data[i] & 0xFu];
    }
    out[len * 2] = '\0';
}

static void print_json_escaped(const char* s) {
    putchar('"');
    if (s) {
        for (const unsigned char* p = (const unsigned char*)s; *p; ++p) {
            switch (*p) {
                case '"':  fputs("\\\"", stdout); break;
                case '\\': fputs("\\\\", stdout); break;
                case '\n': fputs("\\n", stdout); break;
                case '\r': fputs("\\r", stdout); break;
                case '\t': fputs("\\t", stdout); break;
                default:
                    if (*p < 0x20u || *p >= 0x7Fu) {
                        printf("\\u%04x", (unsigned)*p);
                    } else {
                        putchar((int)*p);
                    }
                    break;
            }
        }
    }
    putchar('"');
}

static uint32_t count_unique_colors(const uint8_t* rgba) {
    uint32_t seen[64];
    uint32_t count = 0;
    for (size_t i = 0; i < (size_t)RECOMP_GB_WIDTH * RECOMP_GB_HEIGHT; ++i) {
        uint32_t rgb = ((uint32_t)rgba[i * 4 + 0] << 16) |
                       ((uint32_t)rgba[i * 4 + 1] << 8) |
                       ((uint32_t)rgba[i * 4 + 2]);
        bool found = false;
        for (uint32_t j = 0; j < count; ++j) {
            if (seen[j] == rgb) {
                found = true;
                break;
            }
        }
        if (!found) {
            if (count < 64) {
                seen[count] = rgb;
            }
            count++;
            if (count >= 64) {
                /* Plenty of distinct colors already observed */
                return count;
            }
        }
    }
    return count;
}

typedef struct InputEvent {
    int start_frame;
    int end_frame;
    uint8_t mask;
} InputEvent;

typedef struct RunStats {
    bool ok;
    int frames_run;
    double exec_ms;
    double fps;
    bool stopped;
    uint8_t fb_sha[32];
    uint8_t rgba[RECOMP_GB_WIDTH * RECOMP_GB_HEIGHT * 4];
    uint32_t unique_colors;
    uint64_t interpreter_fallbacks;
    uint64_t generated_direct_transitions;
    char serial[16384];

    bool savestate_tested;
    bool savestate_ok;
    size_t savestate_bytes;

    bool rewind_tested;
    bool rewind_ok;
    size_t rewind_slots;
    char error[256];
} RunStats;

static bool emulate_apu;
static int input_period;
static int capture_every;
static const char* capture_dir;
static bool capture_failed;

static uint8_t input_mask_for_frame(const InputEvent* events, int event_count, int frame) {
    if (input_period) frame %= input_period;
    uint8_t mask = 0;
    for (int i = 0; i < event_count; ++i) {
        if (frame >= events[i].start_frame && frame < events[i].end_frame) {
            mask |= events[i].mask;
        }
    }
    return mask;
}

/* Flush each checkpoint before entering the next stage, even if it crashes. */
static bool sweep_mode = false;

static void stage_complete(const char* name) {
    if (sweep_mode) {
        fflush(stdout);
        fprintf(stderr, "RECOMP_DONE %s\n", name);
        fflush(stderr);
    }
}

/* Report the boundary before entering a potentially unbounded frame. */
static void sweep_checkpoint(GBContext* ctx, int completed, bool interpreter,
                             uint8_t* rgba) {
    fprintf(stderr, "RECOMP_FRAME {\"frames_run\":%d,\"interpreter\":%s,"
            "\"pc\":%u,\"rom_bank\":%u,\"lcdc\":%u,\"ie\":%u,\"if\":%u,"
            "\"ime\":%u,\"halted\":%u}\n",
            completed, interpreter ? "true" : "false", ctx->pc, ctx->rom_bank,
            ctx->io[0x40], ctx->io[0x80], ctx->io[0x0f], ctx->ime, ctx->halted);
    if (completed && completed % 60 == 0) {
        uint8_t sha[32];
        char hex[65];
        recomp_gbrt_convert_frame_rgba8888(ctx, RECOMP_DMG_PALETTE_GRAYSCALE, rgba);
        if (capture_every && completed % capture_every == 0) {
            char path[1024];
            int n = snprintf(path, sizeof(path), "%s/%s-%06d.ppm", capture_dir,
                             interpreter ? "interp" : "generated", completed);
            if (n < 0 || (size_t)n >= sizeof(path) || !write_ppm_rgba(path, rgba)) {
                fprintf(stderr, "Screenshot failed at frame %d\n", completed);
                capture_failed = true;
            }
        }
        recomp_sha256(rgba, RECOMP_GB_WIDTH * RECOMP_GB_HEIGHT * 4, sha);
        hex_encode(sha, sizeof(sha), hex);
        fprintf(stderr, "RECOMP_SAMPLE {\"frame\":%d,\"interpreter\":%s,"
                "\"unique_colors\":%u,\"fb_sha256\":\"%s\"}\n",
                completed, interpreter ? "true" : "false", count_unique_colors(rgba), hex);
    }
    fflush(stderr);
}

static bool execute_cart(
    const RecompCartDescriptor* desc,
    const uint8_t* rom,
    size_t rom_size,
    int max_frames,
    bool force_interpreter,
    bool final_pass,
    bool enable_breakpoint,
    const char* stop_serial_substr,
    bool test_savestate,
    bool test_rewind,
    const InputEvent* input_events,
    int input_event_count,
    RunStats* out) {
    memset(out, 0, sizeof(*out));
    memset(&g_serial, 0, sizeof(g_serial));
    g_serial.stop_substr = stop_serial_substr;

    GBConfig cfg = *desc->default_config();
    if (sweep_mode) {
        cfg.rtc_unix_time_override_enabled = true;
        cfg.rtc_unix_time_override = 946684800; /* 2000-01-01 UTC */
    }
    /* Games can poll NR52 even when no audio device is attached. */
    cfg.enable_audio = emulate_apu;
    recomp_gbrt_set_joypad_mask(NULL, 0);
    cfg.enable_serial = true;
    GBContext* ctx = gb_context_create(&cfg);
    if (!ctx) {
        snprintf(out->error, sizeof(out->error), "gb_context_create failed");
        return false;
    }
    if (!gb_context_load_rom(ctx, rom, rom_size)) {
        snprintf(out->error, sizeof(out->error), "gb_context_load_rom failed");
        gb_context_destroy(ctx);
        return false;
    }
    gb_context_reset(ctx, true);
    stage_complete("load");
    ctx->callbacks.on_serial_byte = on_serial_byte;

    gbrt_test_breakpoint_enabled = enable_breakpoint;
    recomp_gbrt_bind_cart(desc);
    recomp_gbrt_set_force_interpreter(force_interpreter);

    RecompRewindRing rewind;
    memset(&rewind, 0, sizeof(rewind));
    bool rewind_inited = false;
    if (test_rewind) {
        rewind_inited = recomp_rewind_init(&rewind, 32, 0, 15);
    }

    const int ss_check_frame = (max_frames >= 30) ? (max_frames / 2) : (max_frames > 4 ? max_frames / 2 : -1);
    const int ss_delta_frames = 8;

    uint64_t t0 = now_ns();
    int f = 0;
    for (; f < max_frames; ++f) {
        if (sweep_mode) sweep_checkpoint(ctx, f, force_interpreter, out->rgba);
        recomp_gbrt_set_joypad_mask(ctx, input_mask_for_frame(input_events, input_event_count, f));
        gb_run_frame(ctx);

        if (rewind_inited && ((f % 15) == 0)) {
            uint8_t tmp_rgba[RECOMP_GB_WIDTH * RECOMP_GB_HEIGHT * 4];
            recomp_gbrt_convert_frame_rgba8888(ctx, RECOMP_DMG_PALETTE_GRAYSCALE, tmp_rgba);
            char rw_err[128] = {0};
            (void)recomp_rewind_capture(&rewind, ctx, (uint64_t)(f + 1), (uint64_t)(f + 1) * 16u,
                                        tmp_rgba, rw_err, sizeof(rw_err));
        }

        if (test_savestate && !out->savestate_tested && f == ss_check_frame) {
            out->savestate_tested = true;
            uint8_t* snap_buf = NULL;
            size_t snap_sz = 0;
            char ss_err[128] = {0};
            RecompSnapshotStatus st = recomp_snapshot_capture(ctx, &snap_buf, &snap_sz, ss_err, sizeof(ss_err));
            if (st == RECOMP_SNAPSHOT_OK && snap_buf && snap_sz > 0) {
                out->savestate_bytes = snap_sz;
                /* Advance ss_delta_frames and hash the resulting framebuffer */
                for (int k = 0; k < ss_delta_frames; ++k) {
                    recomp_gbrt_set_joypad_mask(ctx, input_mask_for_frame(input_events, input_event_count, f + 1 + k));
                    gb_run_frame(ctx);
                }
                uint8_t fb_a[RECOMP_GB_WIDTH * RECOMP_GB_HEIGHT * 4];
                uint8_t sha_a[32];
                recomp_gbrt_convert_frame_rgba8888(ctx, RECOMP_DMG_PALETTE_GRAYSCALE, fb_a);
                recomp_sha256(fb_a, sizeof(fb_a), sha_a);

                /* Restore snapshot and re-run the exact same ss_delta_frames */
                RecompSnapshotStatus rst = recomp_snapshot_restore(ctx, snap_buf, snap_sz, ss_err, sizeof(ss_err));
                if (rst == RECOMP_SNAPSHOT_OK) {
                    for (int k = 0; k < ss_delta_frames; ++k) {
                        recomp_gbrt_set_joypad_mask(ctx, input_mask_for_frame(input_events, input_event_count, f + 1 + k));
                        gb_run_frame(ctx);
                    }
                    uint8_t fb_b[RECOMP_GB_WIDTH * RECOMP_GB_HEIGHT * 4];
                    uint8_t sha_b[32];
                    recomp_gbrt_convert_frame_rgba8888(ctx, RECOMP_DMG_PALETTE_GRAYSCALE, fb_b);
                    recomp_sha256(fb_b, sizeof(fb_b), sha_b);
                    out->savestate_ok = (memcmp(sha_a, sha_b, 32) == 0);
                }
                recomp_snapshot_free(snap_buf);
                f += ss_delta_frames;
            }
        }

        if (enable_breakpoint && ctx->stopped) {
            f++;
            break;
        }
        if (g_serial.matched) {
            f++;
            break;
        }
    }
    uint64_t t1 = now_ns();

    if (sweep_mode) sweep_checkpoint(ctx, f, force_interpreter, out->rgba);
    out->frames_run = f;
    out->exec_ms = (double)(t1 - t0) / 1e6;
    out->fps = (out->exec_ms > 0.001) ? ((double)f * 1000.0 / out->exec_ms) : 0.0;
    out->stopped = (ctx->stopped != 0);
    out->interpreter_fallbacks = ctx->performance_counters.interpreter_fallbacks;
    out->generated_direct_transitions = ctx->performance_counters.generated_direct_transitions;
    memcpy(out->serial, g_serial.data, sizeof(out->serial));

    recomp_gbrt_convert_frame_rgba8888(ctx, RECOMP_DMG_PALETTE_GRAYSCALE, out->rgba);
    recomp_sha256(out->rgba, sizeof(out->rgba), out->fb_sha);
    out->unique_colors = count_unique_colors(out->rgba);

    if (rewind_inited) {
        uint32_t slots = recomp_rewind_count(&rewind);
        out->rewind_tested = true;
        out->rewind_slots = slots;
        char rw_err[128] = {0};
        if (slots >= 3) {
            uint32_t mid = slots / 2;
            const RecompRewindEntry* e = recomp_rewind_get(&rewind, mid);
            uint64_t expected_frame = e ? e->frame_number : 0;
            RecompSnapshotStatus rst = recomp_rewind_restore_and_truncate(&rewind, ctx, mid, rw_err, sizeof(rw_err));
            if (rst == RECOMP_SNAPSHOT_OK && recomp_rewind_count(&rewind) == mid + 1) {
                const RecompRewindEntry* newest = recomp_rewind_get(&rewind, recomp_rewind_count(&rewind) - 1);
                out->rewind_ok = (newest != NULL && newest->frame_number == expected_frame);
            }
        } else if (slots >= 1) {
            RecompSnapshotStatus rst = recomp_rewind_restore_and_truncate(&rewind, ctx, 0, rw_err, sizeof(rw_err));
            out->rewind_ok = (rst == RECOMP_SNAPSHOT_OK && recomp_rewind_count(&rewind) == 1);
        }
        recomp_rewind_free(&rewind);
    }

    if (final_pass && !capture_failed) stage_complete("run");
    gbrt_test_breakpoint_enabled = false;
    recomp_gbrt_bind_cart(NULL);
    recomp_gbrt_set_force_interpreter(false);
    gb_context_destroy(ctx);
    out->ok = true;
    return true;
}

static void print_usage(const char* prog) {
    fprintf(stderr,
            "Usage: %s --rom <file.gb|gbc> --shim-inc <dir> --rt-inc <dir> --abi-inc <dir>\n"
            "          --libgbrt-dir <dir> --work-dir <dir>\n"
            "          [--frames N] [--sweep] [--backend tcc|clang|auto] [--breakpoint]\n"
            "          [--stop-on-serial SUBSTR] [--differential] [--test-savestate]\n"
            "          [--test-rewind] [--dump-ppm path] [--input start:mask_hex:dur]\n"
            "          [--apu] [--input-period frames] [--capture-every multiple_of_60 directory]\n",
            prog);
}

/* One ROM per process. These are cumulative high-water marks, not
 * independent stage maxima. Sample before loading or running the cart. */
static long peak_rss_kib(void) {
    struct rusage usage;
    if (getrusage(RUSAGE_SELF, &usage) != 0) return -1;
#ifdef __APPLE__
    return usage.ru_maxrss / 1024;
#else
    return usage.ru_maxrss;
#endif
}

enum ProfilePhase { ANALYSIS, IR, EMISSION, COMPILATION, LINK, FINISHED };
static const char* const phases[] = {"analysis", "ir", "emit", "compile", "link", "done"};

typedef struct CompileProfile {
    uint64_t start[FINISHED + 1];
    long peaks[FINISHED + 1];
    int units;
} CompileProfile;

static long current_rss_kib(void) {
#ifdef __linux__
    FILE* file = fopen("/proc/self/status", "r");
    if (file) {
        char line[256];
        long rss = 0;
        while (fgets(line, sizeof(line), file)) {
            if (sscanf(line, "VmRSS: %ld", &rss) == 1) break;
        }
        fclose(file);
        return rss;
    }
#endif
    return 0;
}

static void sample_compile_memory(RecompCompileStage stage, int done, int total,
                                  const char* message, void* user_data) {
    (void)message;
    CompileProfile* profile = user_data;
    enum ProfilePhase phase;
    switch (stage) {
        case RECOMP_STAGE_ANALYZE: phase = ANALYSIS; break;
        case RECOMP_STAGE_EMIT_C: phase = done ? EMISSION : IR; break;
        case RECOMP_STAGE_COMPILE:
            profile->units = total;
            if (done % 16) return;
            phase = COMPILATION;
            break;
        case RECOMP_STAGE_LINK: phase = LINK; break;
        case RECOMP_STAGE_DONE: phase = FINISHED; break;
        default: return;
    }
    uint64_t now = now_ns();
    long peak = peak_rss_kib();
    if (!profile->start[phase]) {
        profile->start[phase] = now;
        profile->peaks[phase] = peak;
    }
    if (sweep_mode) {
        fflush(stdout);
        fprintf(stderr, "RECOMP_PROFILE {\"phase\":\"%s\",\"elapsed_ms\":%llu,"
                "\"rss_kib\":%ld,\"peak_rss_kib\":%ld,\"completed\":%d,\"total\":%d}\n",
                phases[phase], (unsigned long long)((now - profile->start[ANALYSIS]) / 1000000),
                current_rss_kib(), peak, done, total);
        fflush(stderr);
    }
}

static void print_compile_memory(long compile_peak, const CompileProfile* profile,
                                 const RecompCompileResult* result) {
    printf(",\"compile_peak_rss_kib\":%ld", compile_peak);
    printf(",\"peak_rss_before_emit_kib\":%ld", profile->peaks[IR]);
    printf(",\"peak_rss_before_codegen_kib\":%ld", profile->peaks[EMISSION]);
    printf(",\"peak_rss_before_compile_kib\":%ld", profile->peaks[COMPILATION]);
    printf(",\"peak_rss_before_link_kib\":%ld", profile->peaks[LINK]);
    printf(",\"translation_units\":%d", profile->units);
    printf(",\"ir_blocks\":%llu", (unsigned long long)result->ir_blocks);
    printf(",\"ir_block_references\":%llu", (unsigned long long)result->ir_block_references);
    printf(",\"generated_c_bytes\":%llu", (unsigned long long)result->generated_c_bytes);
    printf(",\"generated_header_bytes\":%llu", (unsigned long long)result->generated_header_bytes);
    for (int i = ANALYSIS; i < FINISHED; ++i) {
        if (profile->start[i + 1] && profile->start[i]) {
            printf(",\"phase_%s_ms\":%.3f", phases[i],
                   (profile->start[i + 1] - profile->start[i]) / 1e6);
        }
    }
}

int main(int argc, char** argv) {
    const char* rom_path = NULL;
    const char* shim_inc = NULL;
    const char* rt_inc = NULL;
    const char* abi_inc = NULL;
    const char* libgbrt_dir = NULL;
    const char* work_dir = NULL;
    const char* dump_ppm = NULL;
    const char* stop_serial = NULL;
    const char* external_cc = "/usr/bin/cc";
    RecompCompilerBackend backend = RECOMP_COMPILER_BACKEND_TCC;
    int max_frames = 300;
    bool enable_breakpoint = false;
    bool differential = false;
    bool force_interp_only = false;
    bool test_savestate = false;
    bool test_rewind = false;
    InputEvent inputs[32];
    int input_count = 0;

    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--rom") == 0 && i + 1 < argc) {
            rom_path = argv[++i];
        } else if (strcmp(argv[i], "--shim-inc") == 0 && i + 1 < argc) {
            shim_inc = argv[++i];
        } else if (strcmp(argv[i], "--rt-inc") == 0 && i + 1 < argc) {
            rt_inc = argv[++i];
        } else if (strcmp(argv[i], "--abi-inc") == 0 && i + 1 < argc) {
            abi_inc = argv[++i];
        } else if (strcmp(argv[i], "--libgbrt-dir") == 0 && i + 1 < argc) {
            libgbrt_dir = argv[++i];
        } else if (strcmp(argv[i], "--work-dir") == 0 && i + 1 < argc) {
            work_dir = argv[++i];
        } else if (strcmp(argv[i], "--frames") == 0 && i + 1 < argc) {
            max_frames = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--backend") == 0 && i + 1 < argc) {
            const char* b = argv[++i];
            if (strcmp(b, "clang") == 0) backend = RECOMP_COMPILER_BACKEND_CLANG;
            else if (strcmp(b, "auto") == 0) backend = RECOMP_COMPILER_BACKEND_AUTO;
            else backend = RECOMP_COMPILER_BACKEND_TCC;
        } else if (strcmp(argv[i], "--external-cc") == 0 && i + 1 < argc) {
            external_cc = argv[++i];
        } else if (strcmp(argv[i], "--force-interp") == 0) {
            force_interp_only = true;
        } else if (strcmp(argv[i], "--sweep") == 0) {
            sweep_mode = true;
        } else if (strcmp(argv[i], "--breakpoint") == 0) {
            enable_breakpoint = true;
        } else if (strcmp(argv[i], "--stop-on-serial") == 0 && i + 1 < argc) {
            stop_serial = argv[++i];
        } else if (strcmp(argv[i], "--differential") == 0) {
            differential = true;
        } else if (strcmp(argv[i], "--test-savestate") == 0) {
            test_savestate = true;
        } else if (strcmp(argv[i], "--test-rewind") == 0) {
            test_rewind = true;
        } else if (strcmp(argv[i], "--dump-ppm") == 0 && i + 1 < argc) {
            dump_ppm = argv[++i];
        } else if (strcmp(argv[i], "--apu") == 0) {
            emulate_apu = true;
        } else if (strcmp(argv[i], "--input-period") == 0 && i + 1 < argc) {
            input_period = atoi(argv[++i]);
            if (input_period <= 0) return 2;
        } else if (strcmp(argv[i], "--capture-every") == 0 && i + 2 < argc) {
            capture_every = atoi(argv[++i]);
            capture_dir = argv[++i];
            if (capture_every <= 0 || capture_every % 60) return 2;
            sweep_mode = true;
        } else if (strcmp(argv[i], "--input") == 0 && i + 1 < argc) {
            int sf = 0, dur = 10;
            unsigned mask = 0;
            if (sscanf(argv[++i], "%d:%x:%d", &sf, &mask, &dur) == 3 && input_count < 32 &&
                sf >= 0 && dur > 0 && sf <= INT32_MAX - dur && mask <= 255) {
                inputs[input_count].start_frame = sf;
                inputs[input_count].end_frame = sf + dur;
                inputs[input_count].mask = (uint8_t)mask;
                input_count++;
            } else return 2;
        } else {
            print_usage(argv[0]);
            return 2;
        }
    }

    if (!rom_path || !shim_inc || !rt_inc || !abi_inc || !libgbrt_dir || !work_dir) {
        print_usage(argv[0]);
        return 2;
    }

    mkdir(work_dir, 0755);
    char so_path[1024];
    snprintf(so_path, sizeof(so_path), "%s/cart.so", work_dir);

    RecompCompileOptions opts;
    memset(&opts, 0, sizeof(opts));
    opts.backend = backend;
    opts.output_so_path = so_path;
    opts.work_dir = work_dir;
    opts.shim_include_dir = shim_inc;
    opts.runtime_include_dir = rt_inc;
    opts.abi_include_dir = abi_inc;
    opts.libgbrt_dir = libgbrt_dir;
    opts.external_cc_path = external_cc;
    opts.embed_rom = false;
    opts.aggressive_scan = false;

    CompileProfile profile = {0};
    opts.progress_cb = sample_compile_memory;
    opts.progress_user_data = &profile;

    RecompCompileResult cres;
    memset(&cres, 0, sizeof(cres));
    bool compiled = recomp_compile_rom_file(rom_path, &opts, &cres);

    const long compile_peak = peak_rss_kib();
    if (!compiled || !cres.ok) {
        printf("{\"compile_ok\":false,\"compile_ms\":%llu,\"compile_error\":",
               (unsigned long long)cres.elapsed_ms);
        print_json_escaped(cres.error_message);
        print_compile_memory(compile_peak, &profile, &cres);
        printf("}\n");
        return 1;
    }

    struct stat st;
    if (stat(so_path, &st) != 0 || (st.st_mode & 0777) != 0444) {
        printf("{\"compile_ok\":false,\"compile_error\":\"Compiled .so missing or not 0444\"}\n");
        return 1;
    }

    stage_complete("build");
    void* handle = dlopen(so_path, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        printf("{\"compile_ok\":false,\"compile_error\":");
        print_json_escaped(dlerror());
        printf("}\n");
        return 1;
    }

    RecompCartGetDescriptorFn get_desc =
        (RecompCartGetDescriptorFn)dlsym(handle, RECOMP_CART_ENTRY_SYMBOL);
    const RecompCartDescriptor* desc = get_desc ? get_desc() : NULL;
    if (!desc) {
        dlclose(handle);
        printf("{\"compile_ok\":false,\"compile_error\":\"Missing recomp_cart_get_descriptor\"}\n");
        return 1;
    }

    size_t rom_size = 0;
    uint8_t* rom = read_file_all(rom_path, &rom_size);
    if (!rom) {
        dlclose(handle);
        printf("{\"compile_ok\":false,\"compile_error\":\"Failed to read ROM\"}\n");
        return 1;
    }

    uint8_t rom_sha[32];
    recomp_sha256(rom, rom_size, rom_sha);
    char abi_err[256] = {0};
    if (recomp_cart_validate_descriptor(desc, rom_sha, (uint64_t)rom_size, abi_err, sizeof(abi_err)) != RECOMP_CART_OK) {
        free(rom);
        dlclose(handle);
        printf("{\"compile_ok\":false,\"compile_error\":");
        print_json_escaped(abi_err);
        printf("}\n");
        return 1;
    }

    RunStats gen_stats;
    execute_cart(desc, rom, rom_size, max_frames, force_interp_only, !differential,
                 enable_breakpoint, stop_serial,
                 test_savestate, test_rewind,
                 inputs, input_count, &gen_stats);

    if (dump_ppm && dump_ppm[0] != '\0' && gen_stats.ok) {
        (void)write_ppm_rgba(dump_ppm, gen_stats.rgba);
    }

    RunStats interp_stats;
    memset(&interp_stats, 0, sizeof(interp_stats));
    bool diff_fb_match = false;
    bool diff_serial_match = false;
    if (differential && gen_stats.ok) {
        /* Run interpreter for the exact same frame count (without mid-run savestate mutations) */
        execute_cart(desc, rom, rom_size, gen_stats.frames_run, true, true,
                     enable_breakpoint, stop_serial,
                     false, false,
                     inputs, input_count, &interp_stats);
        diff_fb_match = (memcmp(gen_stats.fb_sha, interp_stats.fb_sha, 32) == 0);
        diff_serial_match = (strcmp(gen_stats.serial, interp_stats.serial) == 0);
    }

    char fb_hex[65], interp_hex[65];
    hex_encode(gen_stats.fb_sha, 32, fb_hex);
    hex_encode(interp_stats.fb_sha, 32, interp_hex);

    printf("{");
    printf("\"compile_ok\":true");
    printf(",\"compile_ms\":%llu", (unsigned long long)cres.elapsed_ms);
    print_compile_memory(compile_peak, &profile, &cres);
    printf(",\"module_bytes\":%llu", (unsigned long long)st.st_size);
    printf(",\"backend\":%s", cres.used_backend == RECOMP_COMPILER_BACKEND_TCC ? "\"libtcc\"" : "\"clang\"");
    printf(",\"cart_id\":"); print_json_escaped(cres.cart_id);
    printf(",\"title\":"); print_json_escaped(cres.title);
    printf(",\"cgb_flag\":%u", (unsigned)cres.cgb_flag);
    printf(",\"mbc_type\":%u", (unsigned)cres.mbc_type);
    printf(",\"rom_size\":%llu", (unsigned long long)cres.rom_size);
    printf(",\"functions\":%u", cres.function_count);
    printf(",\"code_ranges\":%u", cres.code_range_count);
    if (!gen_stats.ok) {
        printf(",\"run_error\":");
        print_json_escaped(gen_stats.error);
    }
    printf(",\"frames_run\":%d", gen_stats.frames_run);
    printf(",\"exec_ms\":%.2f", gen_stats.exec_ms);
    printf(",\"fps\":%.1f", gen_stats.fps);
    printf(",\"stopped\":%s", gen_stats.stopped ? "true" : "false");
    printf(",\"fb_sha256\":\"%s\"", fb_hex);
    printf(",\"unique_colors\":%u", gen_stats.unique_colors);
    printf(",\"non_uniform_fb\":%s", gen_stats.unique_colors > 1 ? "true" : "false");
    printf(",\"interpreter_fallbacks\":%llu", (unsigned long long)gen_stats.interpreter_fallbacks);
    printf(",\"generated_direct_transitions\":%llu", (unsigned long long)gen_stats.generated_direct_transitions);
    printf(",\"serial\":"); print_json_escaped(gen_stats.serial);
    printf(",\"differential_tested\":%s", differential ? "true" : "false");
    if (differential) {
        printf(",\"differential_fb_match\":%s", diff_fb_match ? "true" : "false");
        printf(",\"differential_serial_match\":%s", diff_serial_match ? "true" : "false");
        printf(",\"interp_fb_sha256\":\"%s\"", interp_hex);
        printf(",\"interp_stopped\":%s", interp_stats.stopped ? "true" : "false");
    }
    printf(",\"savestate_tested\":%s", gen_stats.savestate_tested ? "true" : "false");
    if (gen_stats.savestate_tested) {
        printf(",\"savestate_ok\":%s", gen_stats.savestate_ok ? "true" : "false");
        printf(",\"savestate_bytes\":%zu", gen_stats.savestate_bytes);
    }
    printf(",\"rewind_tested\":%s", gen_stats.rewind_tested ? "true" : "false");
    if (gen_stats.rewind_tested) {
        printf(",\"rewind_ok\":%s", gen_stats.rewind_ok ? "true" : "false");
        printf(",\"rewind_slots\":%zu", gen_stats.rewind_slots);
    }
    printf("}\n");

    free(rom);
    if (dlclose(handle) != 0) {
        fprintf(stderr, "dlclose failed: %s\n", dlerror());
        return 1;
    }
    if (gen_stats.ok) stage_complete("close");
    return gen_stats.ok && (!differential || interp_stats.ok) && !capture_failed ? 0 : 1;
}
