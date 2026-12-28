#pragma once

#include "gbrt.h"

/* HuC3 clock mailbox (https://gbdev.io/pandocs/HuC3.html). Reuse the
 * serialized mapper fields so snapshots include a partially issued command.
 * rtc_reg holds the pending command, latch_state the nibble address,
 * latched_dh the response, and the other latch bytes the transfer buffer. */
static uint32_t huc3_time(const GBContext* ctx) {
    uint32_t days = ctx->rtc.dl | ((ctx->rtc.dh & 15u) << 8);
    return (days << 12) | (ctx->rtc.h * 60u + ctx->rtc.m);
}

static void huc3_execute(GBContext* ctx) {
    uint8_t addr = ctx->rtc.latch_state;
    uint8_t arg = ctx->rtc_reg & 15;
    uint32_t buffer = ctx->rtc.latched_s | (ctx->rtc.latched_m << 8) |
                      (ctx->rtc.latched_h << 16) | ((uint32_t)ctx->rtc.latched_dl << 24);
    uint8_t result = 0;
    switch (ctx->rtc_reg >> 4) {
        case 1:
            if (addr <= 6) result = (buffer >> (4 * addr)) & 15;
            if (addr >= 0x10 && addr <= 0x15)
                result = (huc3_time(ctx) >> (4 * (addr - 0x10))) & 15;
            ctx->rtc.latch_state++;
            break;
        case 3:
            if (addr <= 6) {
                unsigned shift = 4 * addr;
                buffer = (buffer & ~(15u << shift)) | ((uint32_t)arg << shift);
            }
            ctx->rtc.latch_state++;
            break;
        case 4: ctx->rtc.latch_state = (addr & 0xF0) | arg; break;
        case 5: ctx->rtc.latch_state = (addr & 0x0F) | (arg << 4); break;
        case 6:
            if (arg == 0) {
                buffer = huc3_time(ctx);
            } else if (arg == 1) {
                unsigned minutes = (buffer & 0xFFF) % 1440;
                ctx->rtc.m = minutes % 60;
                ctx->rtc.h = minutes / 60;
                ctx->rtc.dl = (buffer >> 12) & 255;
                ctx->rtc.dh = (buffer >> 20) & 15;
            } else if (arg == 2) {
                result = 1; /* MCU ready */
            }
            break;
    }
    ctx->rtc.latched_s = buffer & 255;
    ctx->rtc.latched_m = (buffer >> 8) & 255;
    ctx->rtc.latched_h = (buffer >> 16) & 255;
    ctx->rtc.latched_dl = (buffer >> 24) & 15;
    ctx->rtc.latched_dh = result;
}
