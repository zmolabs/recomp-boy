#include "recomp_snapshot_internal.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <zlib.h>

#include "audio.h"
#include "ppu.h"
#include "recomp_cart_abi.h"
#include "recomp_gbrt_bridge.h"

#define RECOMP_WRAM_TOTAL_SIZE (0x1000u * 8u)
#define RECOMP_VRAM_TOTAL_SIZE (0x2000u * 2u)
#define RECOMP_OAM_TOTAL_SIZE  160u
#define RECOMP_HRAM_TOTAL_SIZE 127u
#define RECOMP_IO_TOTAL_SIZE   129u

typedef struct RecompSnapshotCoreState {
    uint16_t af;
    uint16_t bc;
    uint16_t de;
    uint16_t hl;
    uint16_t sp;
    uint16_t pc;
    uint8_t f_z;
    uint8_t f_n;
    uint8_t f_h;
    uint8_t f_c;
    uint8_t ime;
    uint8_t ime_pending;
    uint8_t halted;
    uint8_t stopped;
    uint8_t stop_mode_active;
    uint8_t halt_bug;
    uint8_t single_step_mode;
    uint8_t cgb_double_speed;
    uint8_t cgb_system_cycle_remainder;
    GBConfig config;
    char save_id[64];
    uint16_t rom_bank;
    uint8_t ram_bank;
    uint8_t wram_bank;
    uint8_t vram_bank;
    uint8_t mbc_type;
    uint8_t ram_enabled;
    uint8_t mbc_mode;
    uint8_t rom_bank_low;
    uint8_t rom_bank_upper;
    uint8_t mbc1_multicart;
    uint8_t rtc_mode;
    uint8_t rtc_reg;
    uint8_t last_joypad;
    uint16_t div_counter;
    uint8_t tima_reload_pending;
    uint32_t audio_pending_cpu_cycles;
    uint32_t audio_cycles_until_event;
    uint16_t audio_pending_old_div;
    uint8_t audio_pending_system_cycle_remainder;
    uint8_t audio_pending_double_speed;
    struct {
        uint8_t active;
        uint8_t pending;
        uint8_t source_high;
        uint8_t active_source_high;
        uint8_t progress;
        uint16_t cycles_remaining;
        uint8_t startup_delay;
    } dma;
    struct {
        uint16_t source;
        uint16_t dest;
        uint8_t blocks_remaining;
        uint8_t active;
        uint8_t hblank_mode;
        uint16_t cpu_stall_cycles;
        uint8_t processing_stall;
    } hdma;
    struct {
        uint8_t active;
        uint8_t fast_clock;
        uint32_t cycles_remaining;
    } serial_transfer;
    struct {
        uint8_t s, m, h, dl, dh;
        uint8_t latched_s, latched_m, latched_h, latched_dl, latched_dh;
        uint8_t latch_state;
        uint64_t last_time;
        uint8_t active;
    } rtc;
    uint32_t cycles;
    uint64_t total_cycles;
    uint32_t frame_cycles;
    uint32_t last_sync_cycles;
    uint32_t run_cycle_budget;
    uint32_t run_cycle_budget_start;
    uint8_t frame_done;
    uint8_t lcd_off_active;
    uint32_t lcd_off_start_cycles;
    uint32_t lcd_off_start_frame_cycles;
    uint32_t frame_lcd_off_cycles;
    uint32_t frame_lcd_transition_count;
    uint32_t frame_lcd_off_span_count;
    uint32_t last_lcd_off_span_cycles;
    uint64_t total_lcd_off_cycles;
    uint64_t total_lcd_transition_count;
    uint64_t total_lcd_off_span_count;
    uint64_t completed_frames;
} RecompSnapshotCoreState;

static void set_err(char* err_buf, size_t err_buf_size, const char* fmt, ...) {
    if (!err_buf || err_buf_size == 0) return;
    va_list args;
    va_start(args, fmt);
    vsnprintf(err_buf, err_buf_size, fmt, args);
    va_end(args);
}

uint32_t recomp_crc32(const uint8_t* data, size_t len) {
    uLong crc = crc32(0L, Z_NULL, 0);
    if (data && len > 0) {
        crc = crc32(crc, data, (uInt)len);
    }
    return (uint32_t)crc;
}

static void capture_core_state(const GBContext* ctx, RecompSnapshotCoreState* s) {
    memset(s, 0, sizeof(*s));
    s->af = ctx->af;
    s->bc = ctx->bc;
    s->de = ctx->de;
    s->hl = ctx->hl;
    s->sp = ctx->sp;
    s->pc = ctx->pc;
    s->f_z = ctx->f_z;
    s->f_n = ctx->f_n;
    s->f_h = ctx->f_h;
    s->f_c = ctx->f_c;
    s->ime = ctx->ime;
    s->ime_pending = ctx->ime_pending;
    s->halted = ctx->halted;
    s->stopped = ctx->stopped;
    s->stop_mode_active = ctx->stop_mode_active;
    s->halt_bug = ctx->halt_bug;
    s->single_step_mode = ctx->single_step_mode;
    s->cgb_double_speed = ctx->cgb_double_speed;
    s->cgb_system_cycle_remainder = ctx->cgb_system_cycle_remainder;
    s->config = ctx->config;
    memcpy(s->save_id, ctx->save_id, sizeof(s->save_id));
    s->rom_bank = ctx->rom_bank;
    s->ram_bank = ctx->ram_bank;
    s->wram_bank = ctx->wram_bank;
    s->vram_bank = ctx->vram_bank;
    s->mbc_type = ctx->mbc_type;
    s->ram_enabled = ctx->ram_enabled;
    s->mbc_mode = ctx->mbc_mode;
    s->rom_bank_low = ctx->rom_bank_low;
    s->rom_bank_upper = ctx->rom_bank_upper;
    s->mbc1_multicart = ctx->mbc1_multicart;
    s->rtc_mode = ctx->rtc_mode;
    s->rtc_reg = ctx->rtc_reg;
    s->last_joypad = ctx->last_joypad;
    s->div_counter = ctx->div_counter;
    s->tima_reload_pending = ctx->tima_reload_pending;
    s->audio_pending_cpu_cycles = ctx->audio_pending_cpu_cycles;
    s->audio_cycles_until_event = ctx->audio_cycles_until_event;
    s->audio_pending_old_div = ctx->audio_pending_old_div;
    s->audio_pending_system_cycle_remainder = ctx->audio_pending_system_cycle_remainder;
    s->audio_pending_double_speed = ctx->audio_pending_double_speed;

    s->dma.active = ctx->dma.active;
    s->dma.pending = ctx->dma.pending;
    s->dma.source_high = ctx->dma.source_high;
    s->dma.active_source_high = ctx->dma.active_source_high;
    s->dma.progress = ctx->dma.progress;
    s->dma.cycles_remaining = ctx->dma.cycles_remaining;
    s->dma.startup_delay = ctx->dma.startup_delay;

    s->hdma.source = ctx->hdma.source;
    s->hdma.dest = ctx->hdma.dest;
    s->hdma.blocks_remaining = ctx->hdma.blocks_remaining;
    s->hdma.active = ctx->hdma.active;
    s->hdma.hblank_mode = ctx->hdma.hblank_mode;
    s->hdma.cpu_stall_cycles = ctx->hdma.cpu_stall_cycles;
    s->hdma.processing_stall = ctx->hdma.processing_stall;

    s->serial_transfer.active = ctx->serial_transfer.active;
    s->serial_transfer.fast_clock = ctx->serial_transfer.fast_clock;
    s->serial_transfer.cycles_remaining = ctx->serial_transfer.cycles_remaining;

    s->rtc.s = ctx->rtc.s;
    s->rtc.m = ctx->rtc.m;
    s->rtc.h = ctx->rtc.h;
    s->rtc.dl = ctx->rtc.dl;
    s->rtc.dh = ctx->rtc.dh;
    s->rtc.latched_s = ctx->rtc.latched_s;
    s->rtc.latched_m = ctx->rtc.latched_m;
    s->rtc.latched_h = ctx->rtc.latched_h;
    s->rtc.latched_dl = ctx->rtc.latched_dl;
    s->rtc.latched_dh = ctx->rtc.latched_dh;
    s->rtc.latch_state = ctx->rtc.latch_state;
    s->rtc.last_time = ctx->rtc.last_time;
    s->rtc.active = ctx->rtc.active ? 1u : 0u;

    s->cycles = ctx->cycles;
    s->total_cycles = ctx->total_cycles;
    s->frame_cycles = ctx->frame_cycles;
    s->last_sync_cycles = ctx->last_sync_cycles;
    s->run_cycle_budget = ctx->run_cycle_budget;
    s->run_cycle_budget_start = ctx->run_cycle_budget_start;
    s->frame_done = ctx->frame_done;
    s->lcd_off_active = ctx->lcd_off_active;
    s->lcd_off_start_cycles = ctx->lcd_off_start_cycles;
    s->lcd_off_start_frame_cycles = ctx->lcd_off_start_frame_cycles;
    s->frame_lcd_off_cycles = ctx->frame_lcd_off_cycles;
    s->frame_lcd_transition_count = ctx->frame_lcd_transition_count;
    s->frame_lcd_off_span_count = ctx->frame_lcd_off_span_count;
    s->last_lcd_off_span_cycles = ctx->last_lcd_off_span_cycles;
    s->total_lcd_off_cycles = ctx->total_lcd_off_cycles;
    s->total_lcd_transition_count = ctx->total_lcd_transition_count;
    s->total_lcd_off_span_count = ctx->total_lcd_off_span_count;
    s->completed_frames = ctx->completed_frames;
}

static void restore_core_state(GBContext* ctx, const RecompSnapshotCoreState* s) {
    ctx->af = s->af;
    ctx->bc = s->bc;
    ctx->de = s->de;
    ctx->hl = s->hl;
    ctx->sp = s->sp;
    ctx->pc = s->pc;
    ctx->f_z = s->f_z;
    ctx->f_n = s->f_n;
    ctx->f_h = s->f_h;
    ctx->f_c = s->f_c;
    ctx->ime = s->ime;
    ctx->ime_pending = s->ime_pending;
    ctx->halted = s->halted;
    ctx->stopped = s->stopped;
    ctx->stop_mode_active = s->stop_mode_active;
    ctx->halt_bug = s->halt_bug;
    ctx->single_step_mode = s->single_step_mode;
    ctx->cgb_double_speed = s->cgb_double_speed;
    ctx->cgb_system_cycle_remainder = s->cgb_system_cycle_remainder;
    ctx->config = s->config;
    memcpy(ctx->save_id, s->save_id, sizeof(ctx->save_id));
    ctx->rom_bank = s->rom_bank;
    ctx->ram_bank = s->ram_bank;
    ctx->wram_bank = s->wram_bank;
    ctx->vram_bank = s->vram_bank;
    ctx->mbc_type = s->mbc_type;
    ctx->ram_enabled = s->ram_enabled;
    ctx->mbc_mode = s->mbc_mode;
    ctx->rom_bank_low = s->rom_bank_low;
    ctx->rom_bank_upper = s->rom_bank_upper;
    ctx->mbc1_multicart = s->mbc1_multicart;
    ctx->rtc_mode = s->rtc_mode;
    ctx->rtc_reg = s->rtc_reg;
    ctx->last_joypad = s->last_joypad;
    ctx->div_counter = s->div_counter;
    ctx->tima_reload_pending = s->tima_reload_pending;
    ctx->audio_pending_cpu_cycles = s->audio_pending_cpu_cycles;
    ctx->audio_cycles_until_event = s->audio_cycles_until_event;
    ctx->audio_pending_old_div = s->audio_pending_old_div;
    ctx->audio_pending_system_cycle_remainder = s->audio_pending_system_cycle_remainder;
    ctx->audio_pending_double_speed = s->audio_pending_double_speed;

    ctx->dma.active = s->dma.active;
    ctx->dma.pending = s->dma.pending;
    ctx->dma.source_high = s->dma.source_high;
    ctx->dma.active_source_high = s->dma.active_source_high;
    ctx->dma.progress = s->dma.progress;
    ctx->dma.cycles_remaining = s->dma.cycles_remaining;
    ctx->dma.startup_delay = s->dma.startup_delay;

    ctx->hdma.source = s->hdma.source;
    ctx->hdma.dest = s->hdma.dest;
    ctx->hdma.blocks_remaining = s->hdma.blocks_remaining;
    ctx->hdma.active = s->hdma.active;
    ctx->hdma.hblank_mode = s->hdma.hblank_mode;
    ctx->hdma.cpu_stall_cycles = s->hdma.cpu_stall_cycles;
    ctx->hdma.processing_stall = s->hdma.processing_stall;

    ctx->serial_transfer.active = s->serial_transfer.active;
    ctx->serial_transfer.fast_clock = s->serial_transfer.fast_clock;
    ctx->serial_transfer.cycles_remaining = s->serial_transfer.cycles_remaining;

    ctx->rtc.s = s->rtc.s;
    ctx->rtc.m = s->rtc.m;
    ctx->rtc.h = s->rtc.h;
    ctx->rtc.dl = s->rtc.dl;
    ctx->rtc.dh = s->rtc.dh;
    ctx->rtc.latched_s = s->rtc.latched_s;
    ctx->rtc.latched_m = s->rtc.latched_m;
    ctx->rtc.latched_h = s->rtc.latched_h;
    ctx->rtc.latched_dl = s->rtc.latched_dl;
    ctx->rtc.latched_dh = s->rtc.latched_dh;
    ctx->rtc.latch_state = s->rtc.latch_state;
    ctx->rtc.last_time = s->rtc.last_time;
    ctx->rtc.active = (s->rtc.active != 0);

    ctx->cycles = s->cycles;
    ctx->total_cycles = s->total_cycles;
    ctx->frame_cycles = s->frame_cycles;
    ctx->last_sync_cycles = s->last_sync_cycles;
    ctx->run_cycle_budget = s->run_cycle_budget;
    ctx->run_cycle_budget_start = s->run_cycle_budget_start;
    ctx->frame_done = s->frame_done;
    ctx->lcd_off_active = s->lcd_off_active;
    ctx->lcd_off_start_cycles = s->lcd_off_start_cycles;
    ctx->lcd_off_start_frame_cycles = s->lcd_off_start_frame_cycles;
    ctx->frame_lcd_off_cycles = s->frame_lcd_off_cycles;
    ctx->frame_lcd_transition_count = s->frame_lcd_transition_count;
    ctx->frame_lcd_off_span_count = s->frame_lcd_off_span_count;
    ctx->last_lcd_off_span_cycles = s->last_lcd_off_span_cycles;
    ctx->total_lcd_off_cycles = s->total_lcd_off_cycles;
    ctx->total_lcd_transition_count = s->total_lcd_transition_count;
    ctx->total_lcd_off_span_count = s->total_lcd_off_span_count;
    ctx->completed_frames = s->completed_frames;
}

RecompSnapshotStatus recomp_snapshot_capture(
    const GBContext* ctx,
    uint8_t** out_buf,
    size_t* out_size,
    char* err_buf,
    size_t err_buf_size)
{
    return recomp_snapshot_capture_with_digest(ctx, NULL, out_buf, out_size, err_buf, err_buf_size);
}

RecompSnapshotStatus recomp_snapshot_capture_with_digest(
    const GBContext* ctx,
    const uint8_t verified_sha256[32],
    uint8_t** out_buf,
    size_t* out_size,
    char* err_buf,
    size_t err_buf_size)
{
    if (!ctx || !out_buf || !out_size || !ctx->rom || ctx->rom_size == 0) {
        set_err(err_buf, err_buf_size, "Invalid context or output arguments");
        return RECOMP_SNAPSHOT_ERR_INVALID_ARG;
    }

    *out_buf = NULL;
    *out_size = 0;

    const uint32_t core_size = (uint32_t)sizeof(RecompSnapshotCoreState);
    const uint32_t eram_size = (uint32_t)ctx->eram_size;
    const uint32_t wram_size = ctx->wram ? RECOMP_WRAM_TOTAL_SIZE : 0u;
    const uint32_t vram_size = ctx->vram ? RECOMP_VRAM_TOTAL_SIZE : 0u;
    const uint32_t oam_size  = ctx->oam  ? RECOMP_OAM_TOTAL_SIZE : 0u;
    const uint32_t hram_size = ctx->hram ? RECOMP_HRAM_TOTAL_SIZE : 0u;
    const uint32_t io_size   = ctx->io   ? RECOMP_IO_TOTAL_SIZE : 0u;
    const uint32_t ppu_size  = ctx->ppu  ? (uint32_t)sizeof(GBPPU) : 0u;
    const uint32_t apu_size  = ctx->apu  ? (uint32_t)gb_audio_state_size() : 0u;

    const uint32_t uncomp_size = core_size + eram_size + wram_size + vram_size +
                                 oam_size + hram_size + io_size + ppu_size + apu_size;

    uint8_t* raw = (uint8_t*)malloc(uncomp_size);
    if (!raw) {
        set_err(err_buf, err_buf_size, "Out of memory allocating %u bytes for snapshot", uncomp_size);
        return RECOMP_SNAPSHOT_ERR_OOM;
    }

    uint8_t* p = raw;
    RecompSnapshotCoreState core;
    capture_core_state(ctx, &core);
    memcpy(p, &core, core_size); p += core_size;
    if (eram_size > 0 && ctx->eram) { memcpy(p, ctx->eram, eram_size); p += eram_size; }
    if (wram_size > 0) { memcpy(p, ctx->wram, wram_size); p += wram_size; }
    if (vram_size > 0) { memcpy(p, ctx->vram, vram_size); p += vram_size; }
    if (oam_size  > 0) { memcpy(p, ctx->oam,  oam_size);  p += oam_size; }
    if (hram_size > 0) { memcpy(p, ctx->hram, hram_size); p += hram_size; }
    if (io_size   > 0) { memcpy(p, ctx->io,   io_size);   p += io_size; }
    if (ppu_size  > 0) { memcpy(p, ctx->ppu,  ppu_size);  p += ppu_size; }
    if (apu_size  > 0) {
        if (!gb_audio_save_state(ctx->apu, p, apu_size)) {
            free(raw);
            set_err(err_buf, err_buf_size, "gb_audio_save_state() failed");
            return RECOMP_SNAPSHOT_ERR_APU_FAILED;
        }
        p += apu_size;
    }

    const uint32_t crc = recomp_crc32(raw, uncomp_size);

    uLongf comp_bound = compressBound((uLong)uncomp_size);
    uint8_t* out = (uint8_t*)malloc(sizeof(RecompStateHeader) + comp_bound);
    if (!out) {
        free(raw);
        set_err(err_buf, err_buf_size, "Out of memory allocating compressed snapshot");
        return RECOMP_SNAPSHOT_ERR_OOM;
    }

    uLongf comp_len = comp_bound;
    int zrc = compress2(out + sizeof(RecompStateHeader), &comp_len, raw, (uLong)uncomp_size, Z_BEST_SPEED);
    free(raw);
    if (zrc != Z_OK) {
        free(out);
        set_err(err_buf, err_buf_size, "zlib compress2() failed (rc=%d)", zrc);
        return RECOMP_SNAPSHOT_ERR_DECOMPRESS;
    }

    RecompStateHeader hdr;
    memset(&hdr, 0, sizeof(hdr));
    memcpy(hdr.magic, RECOMP_STATE_MAGIC, 8);
    hdr.format_version = RECOMP_STATE_VERSION;
    hdr.endian_marker = RECOMP_STATE_ENDIAN;
    hdr.header_size = (uint32_t)sizeof(RecompStateHeader);
    hdr.runtime_abi_version = RECOMP_STATE_RUNTIME_ABI_VERSION;
    hdr.gbrt_build_flags = RECOMP_GBRT_BUILD_FLAGS;
    hdr.compression_codec = RECOMP_STATE_CODEC_ZLIB;

    if (verified_sha256) {
        memcpy(hdr.rom_sha256, verified_sha256, sizeof(hdr.rom_sha256));
    } else {
        recomp_sha256(ctx->rom, ctx->rom_size, hdr.rom_sha256);
    }
    hdr.rom_size = (uint64_t)ctx->rom_size;
    hdr.hardware_mode = (uint8_t)ctx->config.model;
    hdr.cgb_compat_mode = ctx->config.cgb_compatibility_mode ? 1u : 0u;
    hdr.bios_enabled = 0u;
    hdr.bios_active = 0u;
    memset(hdr.bios_sha256, 0, sizeof(hdr.bios_sha256));

    hdr.core_state_size = core_size;
    hdr.eram_size = eram_size;
    hdr.wram_size = wram_size;
    hdr.vram_size = vram_size;
    hdr.oam_size = oam_size;
    hdr.hram_size = hram_size;
    hdr.io_size = io_size;
    hdr.ppu_size = ppu_size;
    hdr.apu_size = apu_size;
    hdr.uncompressed_size = uncomp_size;
    hdr.compressed_size = (uint32_t)comp_len;
    hdr.payload_crc32 = crc;

    memcpy(out, &hdr, sizeof(hdr));
    *out_buf = out;
    *out_size = sizeof(RecompStateHeader) + (size_t)comp_len;
    return RECOMP_SNAPSHOT_OK;
}

RecompSnapshotStatus recomp_snapshot_restore(
    GBContext* ctx,
    const uint8_t* data,
    size_t size,
    char* err_buf,
    size_t err_buf_size)
{
    if (!ctx || !data || !ctx->rom || ctx->rom_size == 0) {
        set_err(err_buf, err_buf_size, "Invalid context or snapshot buffer");
        return RECOMP_SNAPSHOT_ERR_INVALID_ARG;
    }

    if (size < sizeof(RecompStateHeader)) {
        set_err(err_buf, err_buf_size, "Snapshot truncated (%zu < %zu bytes)", size, sizeof(RecompStateHeader));
        return RECOMP_SNAPSHOT_ERR_TRUNCATED;
    }

    RecompStateHeader hdr;
    memcpy(&hdr, data, sizeof(hdr));

    if (memcmp(hdr.magic, RECOMP_STATE_MAGIC, 8) != 0) {
        set_err(err_buf, err_buf_size, "Invalid snapshot magic");
        return RECOMP_SNAPSHOT_ERR_BAD_MAGIC;
    }
    if (hdr.endian_marker != RECOMP_STATE_ENDIAN) {
        set_err(err_buf, err_buf_size, "Endianness mismatch (0x%08x)", hdr.endian_marker);
        return RECOMP_SNAPSHOT_ERR_BAD_ENDIAN;
    }
    if (hdr.header_size != (uint32_t)sizeof(RecompStateHeader)) {
        set_err(err_buf, err_buf_size, "Header size mismatch (%u vs %zu)", hdr.header_size, sizeof(RecompStateHeader));
        return RECOMP_SNAPSHOT_ERR_BAD_HEADER_SIZE;
    }
    if (hdr.format_version != RECOMP_STATE_VERSION) {
        set_err(err_buf, err_buf_size, "Unsupported snapshot format version %u (expected %u)",
                hdr.format_version, RECOMP_STATE_VERSION);
        return RECOMP_SNAPSHOT_ERR_FORMAT_VERSION;
    }
    if (hdr.runtime_abi_version != RECOMP_STATE_RUNTIME_ABI_VERSION) {
        set_err(err_buf, err_buf_size, "Incompatible runtime ABI (v%u vs v%u)",
                hdr.runtime_abi_version, RECOMP_STATE_RUNTIME_ABI_VERSION);
        return RECOMP_SNAPSHOT_ERR_RUNTIME_ABI;
    }
    if (hdr.gbrt_build_flags != RECOMP_GBRT_BUILD_FLAGS) {
        set_err(err_buf, err_buf_size, "Build flags mismatch (0x%08x vs 0x%08x)",
                hdr.gbrt_build_flags, RECOMP_GBRT_BUILD_FLAGS);
        return RECOMP_SNAPSHOT_ERR_BUILD_FLAGS;
    }
    if (hdr.compression_codec != RECOMP_STATE_CODEC_ZLIB) {
        set_err(err_buf, err_buf_size, "Unsupported compression codec %u", hdr.compression_codec);
        return RECOMP_SNAPSHOT_ERR_UNSUPPORTED_CODEC;
    }

    const size_t expected_total = sizeof(RecompStateHeader) + (size_t)hdr.compressed_size;
    if (size < expected_total) {
        set_err(err_buf, err_buf_size, "Snapshot payload truncated (%zu < %zu)", size, expected_total);
        return RECOMP_SNAPSHOT_ERR_TRUNCATED;
    }
    if (size > expected_total) {
        set_err(err_buf, err_buf_size, "Snapshot has %zu trailing bytes", size - expected_total);
        return RECOMP_SNAPSHOT_ERR_TRAILING_DATA;
    }

    if (hdr.rom_size != (uint64_t)ctx->rom_size) {
        set_err(err_buf, err_buf_size, "ROM size mismatch (%llu vs %zu)",
                (unsigned long long)hdr.rom_size, ctx->rom_size);
        return RECOMP_SNAPSHOT_ERR_ROM_SIZE_MISMATCH;
    }
    uint8_t cur_sha[32];
    recomp_sha256(ctx->rom, ctx->rom_size, cur_sha);
    if (memcmp(hdr.rom_sha256, cur_sha, 32) != 0) {
        set_err(err_buf, err_buf_size, "ROM SHA-256 mismatch");
        return RECOMP_SNAPSHOT_ERR_ROM_MISMATCH;
    }

    if (hdr.hardware_mode != (uint8_t)ctx->config.model) {
        set_err(err_buf, err_buf_size, "Hardware mode mismatch (%u vs %u)",
                hdr.hardware_mode, (uint8_t)ctx->config.model);
        return RECOMP_SNAPSHOT_ERR_HARDWARE_MODE;
    }
    const uint8_t cur_compat = ctx->config.cgb_compatibility_mode ? 1u : 0u;
    if (hdr.cgb_compat_mode != cur_compat) {
        set_err(err_buf, err_buf_size, "CGB compatibility mode mismatch (%u vs %u)",
                hdr.cgb_compat_mode, cur_compat);
        return RECOMP_SNAPSHOT_ERR_CGB_COMPAT_MODE;
    }

    uint8_t zero_sha[32];
    memset(zero_sha, 0, sizeof(zero_sha));
    if (hdr.bios_enabled != 0u || hdr.bios_active != 0u ||
        memcmp(hdr.bios_sha256, zero_sha, 32) != 0) {
        set_err(err_buf, err_buf_size, "BIOS configuration mismatch");
        return RECOMP_SNAPSHOT_ERR_BIOS_MISMATCH;
    }

    const uint32_t exp_core = (uint32_t)sizeof(RecompSnapshotCoreState);
    const uint32_t exp_eram = (uint32_t)ctx->eram_size;
    const uint32_t exp_wram = ctx->wram ? RECOMP_WRAM_TOTAL_SIZE : 0u;
    const uint32_t exp_vram = ctx->vram ? RECOMP_VRAM_TOTAL_SIZE : 0u;
    const uint32_t exp_oam  = ctx->oam  ? RECOMP_OAM_TOTAL_SIZE : 0u;
    const uint32_t exp_hram = ctx->hram ? RECOMP_HRAM_TOTAL_SIZE : 0u;
    const uint32_t exp_io   = ctx->io   ? RECOMP_IO_TOTAL_SIZE : 0u;
    const uint32_t exp_ppu  = ctx->ppu  ? (uint32_t)sizeof(GBPPU) : 0u;
    const uint32_t exp_apu  = ctx->apu  ? (uint32_t)gb_audio_state_size() : 0u;
    const uint32_t exp_uncomp = exp_core + exp_eram + exp_wram + exp_vram +
                                exp_oam + exp_hram + exp_io + exp_ppu + exp_apu;

    if (hdr.core_state_size != exp_core ||
        hdr.eram_size != exp_eram ||
        hdr.wram_size != exp_wram ||
        hdr.vram_size != exp_vram ||
        hdr.oam_size  != exp_oam  ||
        hdr.hram_size != exp_hram ||
        hdr.io_size   != exp_io   ||
        hdr.ppu_size  != exp_ppu  ||
        hdr.apu_size  != exp_apu  ||
        hdr.uncompressed_size != exp_uncomp) {
        set_err(err_buf, err_buf_size, "Snapshot section size mismatch");
        return RECOMP_SNAPSHOT_ERR_SECTION_SIZE;
    }

    uint8_t* raw = (uint8_t*)malloc(exp_uncomp);
    if (!raw) {
        set_err(err_buf, err_buf_size, "Out of memory decompressing snapshot");
        return RECOMP_SNAPSHOT_ERR_OOM;
    }

    uLongf dest_len = (uLongf)exp_uncomp;
    int zrc = uncompress(raw, &dest_len, data + sizeof(RecompStateHeader), (uLong)hdr.compressed_size);
    if (zrc != Z_OK || dest_len != (uLongf)exp_uncomp) {
        free(raw);
        set_err(err_buf, err_buf_size, "Snapshot decompression failed (rc=%d)", zrc);
        return RECOMP_SNAPSHOT_ERR_DECOMPRESS;
    }

    const uint32_t crc = recomp_crc32(raw, exp_uncomp);
    if (crc != hdr.payload_crc32) {
        free(raw);
        set_err(err_buf, err_buf_size, "Snapshot CRC32 mismatch (0x%08x vs 0x%08x)", crc, hdr.payload_crc32);
        return RECOMP_SNAPSHOT_ERR_CRC_MISMATCH;
    }

    /* Validate core state invariants BEFORE touching live ctx */
    RecompSnapshotCoreState core;
    memcpy(&core, raw, sizeof(core));
    if (core.wram_bank > 7u) {
        free(raw);
        set_err(err_buf, err_buf_size, "Invalid WRAM bank %u (max 7)", core.wram_bank);
        return RECOMP_SNAPSHOT_ERR_INVALID_STATE;
    }
    if (core.vram_bank > 1u) {
        free(raw);
        set_err(err_buf, err_buf_size, "Invalid VRAM bank %u (max 1)", core.vram_bank);
        return RECOMP_SNAPSHOT_ERR_INVALID_STATE;
    }
    if (core.dma.progress > 160u) {
        free(raw);
        set_err(err_buf, err_buf_size, "Invalid DMA progress %u (max 160)", core.dma.progress);
        return RECOMP_SNAPSHOT_ERR_INVALID_STATE;
    }

    /* All checks passed — atomically commit into ctx */
    const uint8_t* p = raw + exp_core;
    const uint8_t* eram_ptr = p; p += exp_eram;
    const uint8_t* wram_ptr = p; p += exp_wram;
    const uint8_t* vram_ptr = p; p += exp_vram;
    const uint8_t* oam_ptr  = p; p += exp_oam;
    const uint8_t* hram_ptr = p; p += exp_hram;
    const uint8_t* io_ptr   = p; p += exp_io;
    const uint8_t* ppu_ptr  = p; p += exp_ppu;
    const uint8_t* apu_ptr  = p;

    if (exp_apu > 0) {
        if (!gb_audio_load_state(ctx->apu, apu_ptr, exp_apu)) {
            free(raw);
            set_err(err_buf, err_buf_size, "gb_audio_load_state() failed");
            return RECOMP_SNAPSHOT_ERR_APU_FAILED;
        }
    }

    restore_core_state(ctx, &core);
    if (exp_eram > 0 && ctx->eram) memcpy(ctx->eram, eram_ptr, exp_eram);
    if (exp_wram > 0) memcpy(ctx->wram, wram_ptr, exp_wram);
    if (exp_vram > 0) memcpy(ctx->vram, vram_ptr, exp_vram);
    if (exp_oam  > 0) memcpy(ctx->oam,  oam_ptr,  exp_oam);
    if (exp_hram > 0) memcpy(ctx->hram, hram_ptr, exp_hram);
    if (exp_io   > 0) memcpy(ctx->io,   io_ptr,   exp_io);
    if (exp_ppu  > 0) memcpy(ctx->ppu,  ppu_ptr,  exp_ppu);

    free(raw);
    return RECOMP_SNAPSHOT_OK;
}

void recomp_snapshot_free(uint8_t* buf) {
    free(buf);
}

const char* recomp_snapshot_status_string(RecompSnapshotStatus status) {
    switch (status) {
        case RECOMP_SNAPSHOT_OK:                    return "ok";
        case RECOMP_SNAPSHOT_ERR_INVALID_ARG:       return "invalid argument";
        case RECOMP_SNAPSHOT_ERR_OOM:               return "out of memory";
        case RECOMP_SNAPSHOT_ERR_TRUNCATED:         return "snapshot truncated";
        case RECOMP_SNAPSHOT_ERR_TRAILING_DATA:     return "trailing garbage data";
        case RECOMP_SNAPSHOT_ERR_BAD_MAGIC:         return "bad magic";
        case RECOMP_SNAPSHOT_ERR_BAD_ENDIAN:        return "endianness mismatch";
        case RECOMP_SNAPSHOT_ERR_BAD_HEADER_SIZE:   return "header size mismatch";
        case RECOMP_SNAPSHOT_ERR_FORMAT_VERSION:    return "format version mismatch";
        case RECOMP_SNAPSHOT_ERR_RUNTIME_ABI:       return "runtime ABI mismatch";
        case RECOMP_SNAPSHOT_ERR_BUILD_FLAGS:       return "build flags mismatch";
        case RECOMP_SNAPSHOT_ERR_UNSUPPORTED_CODEC: return "unsupported compression codec";
        case RECOMP_SNAPSHOT_ERR_ROM_MISMATCH:      return "ROM mismatch";
        case RECOMP_SNAPSHOT_ERR_ROM_SIZE_MISMATCH: return "ROM size mismatch";
        case RECOMP_SNAPSHOT_ERR_HARDWARE_MODE:     return "hardware mode mismatch";
        case RECOMP_SNAPSHOT_ERR_CGB_COMPAT_MODE:   return "CGB compatibility mode mismatch";
        case RECOMP_SNAPSHOT_ERR_BIOS_MISMATCH:     return "BIOS mismatch";
        case RECOMP_SNAPSHOT_ERR_SECTION_SIZE:      return "section size mismatch";
        case RECOMP_SNAPSHOT_ERR_DECOMPRESS:        return "decompression failed";
        case RECOMP_SNAPSHOT_ERR_CRC_MISMATCH:      return "CRC32 checksum mismatch";
        case RECOMP_SNAPSHOT_ERR_INVALID_STATE:     return "invalid restored state";
        case RECOMP_SNAPSHOT_ERR_APU_FAILED:        return "APU state restore failed";
        default:                                    return "unknown error";
    }
}
