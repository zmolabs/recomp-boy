#ifndef RECOMP_SCALING_H
#define RECOMP_SCALING_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define RECOMP_GB_WIDTH  160
#define RECOMP_GB_HEIGHT 144

typedef enum RecompScalingMode {
    RECOMP_SCALE_ASPECT             = 0, /* Max fit preserving 10:9 aspect ratio */
    RECOMP_SCALE_INTEGER_OVERSCALE  = 1, /* Next integer N above fit, cropped vertically by anchor */
    RECOMP_SCALE_INTEGER_UNDERSCALE = 2, /* Largest integer N fitting inside viewport */
    RECOMP_SCALE_STRETCH            = 3, /* Fill entire viewport */
} RecompScalingMode;

typedef enum RecompCropAnchor {
    RECOMP_CROP_TOP    = 0, /* dst_y = 0 (crop bottom) */
    RECOMP_CROP_CENTER = 1, /* dst_y = (vp_h - dst_h) / 2 */
    RECOMP_CROP_BOTTOM = 2, /* dst_y = vp_h - dst_h (crop top) */
} RecompCropAnchor;

typedef struct RecompViewport {
    /* Destination rectangle in top-left origin physical surface pixels.
     * May extend outside [0, vp_w] x [0, vp_h] in Integer Overscale mode. */
    int32_t dst_x;
    int32_t dst_y;
    int32_t dst_w;
    int32_t dst_h;

    /* Target output resolution for the librashader pass (matches dst_w x dst_h). */
    int32_t shader_w;
    int32_t shader_h;

    /* Integer multiplier N for integer modes, or 0 for non-integer/degenerate modes. */
    int32_t integer_scale;

    /* Input viewport dimensions echoed back for convenience. */
    int32_t vp_w;
    int32_t vp_h;
} RecompViewport;

/* Compute destination geometry and shader target resolution for native 160x144 output. */
RecompViewport recomp_compute_viewport(
    int32_t vp_w,
    int32_t vp_h,
    RecompScalingMode mode,
    RecompCropAnchor anchor);

#ifdef __cplusplus
}
#endif

#endif /* RECOMP_SCALING_H */
