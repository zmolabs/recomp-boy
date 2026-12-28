#include "audio.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "%s:%d: %s failed\n", __FILE__, __LINE__, #expr); \
    exit(1); \
} } while (0)

static void check_fade(uint16_t envelope, uint8_t route) {
    GBConfig config = {0};
    config.enable_audio = true;
    GBContext* ctx = gb_context_create(&config);
    CHECK(ctx && ctx->apu);
    gb_audio_reset(ctx->apu);
    gb_audio_write(ctx, 0xff25, route);
    gb_audio_write(ctx, envelope, 0x0f); /* Start at zero, rise every seven ticks. */
    gb_audio_write(ctx, envelope + 1, 0x30);
    gb_audio_write(ctx, envelope + 2, 0x80);
    int16_t left, right;
    gb_audio_step(ctx, 1024);
    gb_audio_get_samples(ctx->apu, &left, &right);
    CHECK(left == 0 && right == 0);

    /* Clock eight envelope ticks at 64 Hz, then sample the live mixer. */
    gb_audio_step_timed(ctx, 0, 8 * 65536, false, 0);
    gb_audio_step(ctx, 128);
    gb_audio_get_samples(ctx->apu, &left, &right);
    CHECK(left != 0 && left == right);
    gb_audio_write(ctx, envelope, 0x07); /* DAC off */
    CHECK((gb_audio_read(ctx, 0xff26) & route & 0x0f) == 0);
    gb_context_destroy(ctx);
}

static unsigned samples;
static int peak;

static void collect(GBContext* ctx, int16_t left, int16_t right) {
    (void)ctx;
    CHECK(left == right);
    if (abs(left) > peak) peak = abs(left);
    ++samples;
}

static void check_alias_rejection(void) {
    GBConfig config = {0};
    config.enable_audio = true;
    GBContext* ctx = gb_context_create(&config);
    CHECK(ctx && ctx->apu);
    gb_audio_reset(ctx->apu);
    ctx->callbacks.on_audio_sample = collect;
    gb_audio_write(ctx, 0xff25, 0x22);
    gb_audio_write(ctx, 0xff16, 0x80); /* 50% duty */
    gb_audio_write(ctx, 0xff17, 0xf0);
    gb_audio_write(ctx, 0xff18, 0xfd);
    gb_audio_write(ctx, 0xff19, 0x87); /* 4,194,304 / 96 Hz aliases to 409 Hz */
    /* The unipolar DAC has a DC step at trigger. Measure a full second of
     * the persistent alias after the DC blocker has settled. */
    gb_audio_step(ctx, 262144);
    CHECK(peak <= 7680);
    samples = 0;
    peak = 0;
    gb_audio_step(ctx, 4194304);
    CHECK(samples == 44100);
    CHECK(peak < 1000); /* Unfiltered pulse amplitude is 7680 before DC blocking. */

    /* A partial sample must survive a snapshot and arbitrary CPU batching. */
    const size_t size = gb_audio_state_size();
    void* partial = malloc(size);
    void* expected = malloc(size);
    void* actual = malloc(size);
    CHECK(partial && expected && actual);
    gb_audio_step(ctx, 47);
    CHECK(gb_audio_save_state(ctx->apu, partial, size));
    gb_audio_step(ctx, 57);
    CHECK(gb_audio_save_state(ctx->apu, expected, size));
    CHECK(gb_audio_load_state(ctx->apu, partial, size));
    for (int i = 0; i < 57; ++i) gb_audio_step(ctx, 1);
    CHECK(gb_audio_save_state(ctx->apu, actual, size));
    CHECK(memcmp(expected, actual, size) == 0);
    free(actual);
    free(expected);
    free(partial);

    /* A normal 440 Hz note must still reach its original level. */
    gb_audio_reset(ctx->apu);
    gb_audio_write(ctx, 0xff25, 0x22);
    gb_audio_write(ctx, 0xff16, 0x80);
    gb_audio_write(ctx, 0xff17, 0xf0);
    gb_audio_write(ctx, 0xff18, 0xd6);
    gb_audio_write(ctx, 0xff19, 0x86);
    peak = 0;
    gb_audio_step(ctx, 65536);
    CHECK(peak >= 7500 && peak <= 9000);
    gb_context_destroy(ctx);
}

static void check_wave_level_and_silence(void) {
    GBConfig config = {0};
    config.enable_audio = true;
    GBContext* ctx = gb_context_create(&config);
    CHECK(ctx && ctx->apu);
    gb_audio_reset(ctx->apu);
    gb_audio_write(ctx, 0xff25, 0x44);
    for (int i = 0; i < 16; ++i) gb_audio_write(ctx, 0xff30 + i, 0xff);
    gb_audio_write(ctx, 0xff1a, 0x80);
    gb_audio_write(ctx, 0xff1c, 0x20);
    gb_audio_write(ctx, 0xff1e, 0x80);
    gb_audio_step(ctx, 96);
    int16_t left, right;
    gb_audio_get_samples(ctx->apu, &left, &right);
    CHECK(left == 15 * 8 * 64 && right == left);
    gb_audio_write(ctx, 0xff1c, 0);
    gb_audio_step(ctx, 262144);
    gb_audio_get_samples(ctx->apu, &left, &right);
    CHECK(left == 0 && right == 0);
    /* Switching from a muted wave to DAC off must not inject a click. */
    gb_audio_write(ctx, 0xff1a, 0);
    gb_audio_step(ctx, 128);
    gb_audio_get_samples(ctx->apu, &left, &right);
    CHECK(left == 0 && right == 0);
    gb_context_destroy(ctx);
}

int main(void) {
    check_wave_level_and_silence();
    check_alias_rejection();
    check_fade(0xff12, 0x11);
    check_fade(0xff17, 0x22);
    check_fade(0xff21, 0x88);
    return 0;
}
