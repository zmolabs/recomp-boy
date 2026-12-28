#include "recomp_scaling.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>

static int g_failures = 0;

#define CHECK(cond, fmt, ...)                                                   \
    do {                                                                        \
        if (!(cond)) {                                                          \
            fprintf(stderr, "FAIL [%s:%d]: " fmt "\n", __FILE__, __LINE__,      \
                    ##__VA_ARGS__);                                             \
            g_failures++;                                                       \
        }                                                                       \
    } while (0)

typedef struct ViewportCase {
    const char* name;
    int32_t w;
    int32_t h;
} ViewportCase;

static const ViewportCase kCases[] = {
    /* Near-square (1:1) */
    { "1:1 720x720",        720,  720 },
    { "1:1 1080x1080",     1080, 1080 },
    { "near-1:1 1240x1080",1240, 1080 },
    /* 4:3 */
    { "4:3 640x480",        640,  480 },
    { "4:3 1024x768",      1024,  768 },
    { "4:3 1440x1080",     1440, 1080 },
    /* 16:9 */
    { "16:9 1280x720",     1280,  720 },
    { "16:9 1920x1080",    1920, 1080 },
    { "16:9 2560x1440",    2560, 1440 },
    /* Ultra-wide (20:9+) */
    { "20:9 2400x1080",    2400, 1080 },
    { "20:9 3120x1440",    3120, 1440 },
    { "21:9 2560x1080",    2560, 1080 },
    /* Portrait & exact/degenerate edge cases */
    { "portrait 1080x2400",1080, 2400 },
    { "exact 1x 160x144",   160,  144 },
    { "exact 2x 320x288",   320,  288 },
    { "sub-native 100x100", 100,  100 },
};

static void test_zero_and_negative_guards(void) {
    const int32_t bad[][2] = { {0, 0}, {0, 1080}, {1920, 0}, {-10, 200}, {200, -10} };
    for (size_t i = 0; i < sizeof(bad) / sizeof(bad[0]); ++i) {
        for (int m = 0; m <= 3; ++m) {
            for (int a = 0; a <= 2; ++a) {
                RecompViewport vp = recomp_compute_viewport(
                    bad[i][0], bad[i][1],
                    (RecompScalingMode)m, (RecompCropAnchor)a);
                CHECK(vp.dst_x == 0 && vp.dst_y == 0 && vp.dst_w == 0 && vp.dst_h == 0,
                      "degenerate (%d,%d) mode=%d anchor=%d expected 0 rect, got (%d,%d,%d,%d)",
                      bad[i][0], bad[i][1], m, a, vp.dst_x, vp.dst_y, vp.dst_w, vp.dst_h);
                CHECK(vp.shader_w == 0 && vp.shader_h == 0 && vp.integer_scale == 0,
                      "degenerate (%d,%d) expected zero shader/scale", bad[i][0], bad[i][1]);
            }
        }
    }
}

static void test_all_cases(void) {
    const size_t count = sizeof(kCases) / sizeof(kCases[0]);
    for (size_t i = 0; i < count; ++i) {
        const char* name = kCases[i].name;
        const int32_t w = kCases[i].w;
        const int32_t h = kCases[i].h;

        /* 1. Aspect */
        {
            RecompViewport vp = recomp_compute_viewport(
                w, h, RECOMP_SCALE_ASPECT, RECOMP_CROP_CENTER);
            CHECK(vp.dst_w >= 1 && vp.dst_w <= w, "[%s] Aspect dst_w=%d out of [1,%d]", name, vp.dst_w, w);
            CHECK(vp.dst_h >= 1 && vp.dst_h <= h, "[%s] Aspect dst_h=%d out of [1,%d]", name, vp.dst_h, h);
            /* Aspect error < 1 px */
            const double expected_w_from_h = (double)vp.dst_h * ((double)RECOMP_GB_WIDTH / (double)RECOMP_GB_HEIGHT);
            CHECK(fabs((double)vp.dst_w - expected_w_from_h) < 1.0,
                  "[%s] Aspect ratio error >= 1px: dst=%dx%d (expected_w=%.2f)",
                  name, vp.dst_w, vp.dst_h, expected_w_from_h);
            /* Centered within 1 px */
            const int32_t left = vp.dst_x;
            const int32_t right = w - (vp.dst_x + vp.dst_w);
            const int32_t top = vp.dst_y;
            const int32_t bottom = h - (vp.dst_y + vp.dst_h);
            CHECK(abs(left - right) <= 1, "[%s] Aspect horiz not centered: L=%d R=%d", name, left, right);
            CHECK(abs(top - bottom) <= 1, "[%s] Aspect vert not centered: T=%d B=%d", name, top, bottom);
            CHECK(vp.shader_w == vp.dst_w && vp.shader_h == vp.dst_h,
                  "[%s] Aspect shader dims mismatch", name);
        }

        /* 2. Integer Underscale */
        {
            RecompViewport vp = recomp_compute_viewport(
                w, h, RECOMP_SCALE_INTEGER_UNDERSCALE, RECOMP_CROP_CENTER);
            const int32_t n = vp.integer_scale;
            CHECK(n >= 1, "[%s] IntUnder N=%d < 1", name, n);
            CHECK(vp.dst_w == RECOMP_GB_WIDTH * n && vp.dst_h == RECOMP_GB_HEIGHT * n,
                  "[%s] IntUnder dims %dx%d != %dx%d",
                  name, vp.dst_w, vp.dst_h, RECOMP_GB_WIDTH * n, RECOMP_GB_HEIGHT * n);
            if (w >= RECOMP_GB_WIDTH && h >= RECOMP_GB_HEIGHT) {
                CHECK(vp.dst_w <= w && vp.dst_h <= h,
                      "[%s] IntUnder %dx%d exceeds %dx%d", name, vp.dst_w, vp.dst_h, w, h);
                CHECK((RECOMP_GB_WIDTH * (n + 1) > w) || (RECOMP_GB_HEIGHT * (n + 1) > h),
                      "[%s] IntUnder N=%d is not maximal for %dx%d", name, n, w, h);
            } else {
                CHECK(n == 1, "[%s] Sub-native IntUnder expected N=1, got %d", name, n);
            }
            CHECK(vp.dst_x == (w - vp.dst_w) / 2 && vp.dst_y == (h - vp.dst_h) / 2,
                  "[%s] IntUnder centering mismatch", name);
        }

        /* 3. Integer Overscale across Top / Center / Bottom anchors */
        {
            const int32_t nw = w / RECOMP_GB_WIDTH;
            const int32_t nh = h / RECOMP_GB_HEIGHT;
            const int32_t n_fit = nw < nh ? nw : nh;
            int32_t expected_n;
            if (n_fit <= 0) {
                expected_n = 1;
            } else if (RECOMP_GB_WIDTH * n_fit == w || RECOMP_GB_HEIGHT * n_fit == h) {
                expected_n = n_fit;
            } else {
                expected_n = n_fit + 1;
            }

            RecompViewport vp_top = recomp_compute_viewport(
                w, h, RECOMP_SCALE_INTEGER_OVERSCALE, RECOMP_CROP_TOP);
            RecompViewport vp_ctr = recomp_compute_viewport(
                w, h, RECOMP_SCALE_INTEGER_OVERSCALE, RECOMP_CROP_CENTER);
            RecompViewport vp_bot = recomp_compute_viewport(
                w, h, RECOMP_SCALE_INTEGER_OVERSCALE, RECOMP_CROP_BOTTOM);

            CHECK(vp_top.integer_scale == expected_n,
                  "[%s] IntOver expected N=%d, got %d", name, expected_n, vp_top.integer_scale);
            CHECK(vp_top.dst_w == RECOMP_GB_WIDTH * expected_n &&
                  vp_top.dst_h == RECOMP_GB_HEIGHT * expected_n,
                  "[%s] IntOver dims mismatch", name);
            CHECK(vp_top.dst_x == (w - vp_top.dst_w) / 2, "[%s] IntOver Top horiz not centered", name);
            CHECK(vp_ctr.dst_x == (w - vp_ctr.dst_w) / 2, "[%s] IntOver Center horiz not centered", name);
            CHECK(vp_bot.dst_x == (w - vp_bot.dst_w) / 2, "[%s] IntOver Bottom horiz not centered", name);

            CHECK(vp_top.dst_y == 0,
                  "[%s] IntOver Top expected dst_y=0, got %d", name, vp_top.dst_y);
            CHECK(vp_ctr.dst_y == (h - vp_ctr.dst_h) / 2,
                  "[%s] IntOver Center expected dst_y=%d, got %d",
                  name, (h - vp_ctr.dst_h) / 2, vp_ctr.dst_y);
            CHECK(vp_bot.dst_y + vp_bot.dst_h == h,
                  "[%s] IntOver Bottom expected dst_y+dst_h=%d, got %d",
                  name, h, vp_bot.dst_y + vp_bot.dst_h);
        }

        /* 4. Stretch */
        {
            RecompViewport vp = recomp_compute_viewport(
                w, h, RECOMP_SCALE_STRETCH, RECOMP_CROP_CENTER);
            CHECK(vp.dst_x == 0 && vp.dst_y == 0 && vp.dst_w == w && vp.dst_h == h,
                  "[%s] Stretch expected (0,0,%d,%d), got (%d,%d,%d,%d)",
                  name, w, h, vp.dst_x, vp.dst_y, vp.dst_w, vp.dst_h);
        }
    }
}

static void test_architecture_spot_checks(void) {
    /* 1:1 720x720: Aspect=720x648, Underscale=640x576 (4x), Overscale=800x720 (5x) */
    RecompViewport a720 = recomp_compute_viewport(720, 720, RECOMP_SCALE_ASPECT, RECOMP_CROP_CENTER);
    CHECK(a720.dst_w == 720 && a720.dst_h == 648, "720x720 Aspect expected 720x648, got %dx%d", a720.dst_w, a720.dst_h);

    RecompViewport u720 = recomp_compute_viewport(720, 720, RECOMP_SCALE_INTEGER_UNDERSCALE, RECOMP_CROP_CENTER);
    CHECK(u720.dst_w == 640 && u720.dst_h == 576 && u720.integer_scale == 4, "720x720 IntUnder mismatch");

    RecompViewport o720 = recomp_compute_viewport(720, 720, RECOMP_SCALE_INTEGER_OVERSCALE, RECOMP_CROP_CENTER);
    CHECK(o720.dst_w == 800 && o720.dst_h == 720 && o720.integer_scale == 5 && o720.dst_x == -40 && o720.dst_y == 0,
          "720x720 IntOver mismatch");

    /* 4:3 1024x768: Underscale=800x720 (5x), Overscale=960x864 (6x) */
    RecompViewport u1024 = recomp_compute_viewport(1024, 768, RECOMP_SCALE_INTEGER_UNDERSCALE, RECOMP_CROP_CENTER);
    CHECK(u1024.dst_w == 800 && u1024.dst_h == 720 && u1024.integer_scale == 5, "1024x768 IntUnder mismatch");

    RecompViewport o1024 = recomp_compute_viewport(1024, 768, RECOMP_SCALE_INTEGER_OVERSCALE, RECOMP_CROP_BOTTOM);
    CHECK(o1024.dst_w == 960 && o1024.dst_h == 864 && o1024.integer_scale == 6 && o1024.dst_y == -96,
          "1024x768 IntOver Bottom mismatch");

    /* 16:9 1920x1080: Underscale=1120x1008 (7x), Overscale=1280x1152 (8x) */
    RecompViewport u1080 = recomp_compute_viewport(1920, 1080, RECOMP_SCALE_INTEGER_UNDERSCALE, RECOMP_CROP_CENTER);
    CHECK(u1080.dst_w == 1120 && u1080.dst_h == 1008 && u1080.integer_scale == 7, "1920x1080 IntUnder mismatch");

    RecompViewport o1080 = recomp_compute_viewport(1920, 1080, RECOMP_SCALE_INTEGER_OVERSCALE, RECOMP_CROP_CENTER);
    CHECK(o1080.dst_w == 1280 && o1080.dst_h == 1152 && o1080.integer_scale == 8 && o1080.dst_y == -36,
          "1920x1080 IntOver Center mismatch");

    /* Exact height fit 1280x720 -> 144*5 == 720, so Overscale stays 5x (800x720), no overshoot! */
    RecompViewport o720p = recomp_compute_viewport(1280, 720, RECOMP_SCALE_INTEGER_OVERSCALE, RECOMP_CROP_CENTER);
    CHECK(o720p.integer_scale == 5 && o720p.dst_w == 800 && o720p.dst_h == 720,
          "1280x720 exact-fit IntOver should stay 5x, got %dx", o720p.integer_scale);
}

int main(void) {
    test_zero_and_negative_guards();
    test_all_cases();
    test_architecture_spot_checks();

    if (g_failures == 0) {
        printf("PASS: test_scaling (all viewport classes & edge cases passed)\n");
        return 0;
    }
    fprintf(stderr, "FAIL: test_scaling had %d failure(s)\n", g_failures);
    return 1;
}
