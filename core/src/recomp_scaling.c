#include "recomp_scaling.h"

#include <math.h>

RecompViewport recomp_compute_viewport(
    int32_t vp_w,
    int32_t vp_h,
    RecompScalingMode mode,
    RecompCropAnchor anchor) {
    RecompViewport out;
    out.dst_x = 0;
    out.dst_y = 0;
    out.dst_w = 0;
    out.dst_h = 0;
    out.shader_w = 0;
    out.shader_h = 0;
    out.integer_scale = 0;
    out.vp_w = vp_w > 0 ? vp_w : 0;
    out.vp_h = vp_h > 0 ? vp_h : 0;

    if (vp_w <= 0 || vp_h <= 0) {
        return out;
    }

    switch (mode) {
        case RECOMP_SCALE_ASPECT: {
            const double sx = (double)vp_w / (double)RECOMP_GB_WIDTH;
            const double sy = (double)vp_h / (double)RECOMP_GB_HEIGHT;
            const double s = sx < sy ? sx : sy;

            int32_t dst_w = (int32_t)llround((double)RECOMP_GB_WIDTH * s);
            int32_t dst_h = (int32_t)llround((double)RECOMP_GB_HEIGHT * s);
            if (dst_w < 1) dst_w = 1;
            if (dst_h < 1) dst_h = 1;
            if (dst_w > vp_w) dst_w = vp_w;
            if (dst_h > vp_h) dst_h = vp_h;

            out.dst_w = dst_w;
            out.dst_h = dst_h;
            out.dst_x = (vp_w - dst_w) / 2;
            out.dst_y = (vp_h - dst_h) / 2;
            out.shader_w = dst_w;
            out.shader_h = dst_h;
            out.integer_scale = 0;
            break;
        }

        case RECOMP_SCALE_INTEGER_UNDERSCALE: {
            const int32_t nw = vp_w / RECOMP_GB_WIDTH;
            const int32_t nh = vp_h / RECOMP_GB_HEIGHT;
            int32_t n = nw < nh ? nw : nh;
            if (n < 1) {
                n = 1; /* Sub-native clamp: never zero or negative */
            }

            const int32_t dst_w = RECOMP_GB_WIDTH * n;
            const int32_t dst_h = RECOMP_GB_HEIGHT * n;

            out.dst_w = dst_w;
            out.dst_h = dst_h;
            out.dst_x = (vp_w - dst_w) / 2;
            out.dst_y = (vp_h - dst_h) / 2;
            out.shader_w = dst_w;
            out.shader_h = dst_h;
            out.integer_scale = n;
            break;
        }

        case RECOMP_SCALE_INTEGER_OVERSCALE: {
            const int32_t nw = vp_w / RECOMP_GB_WIDTH;
            const int32_t nh = vp_h / RECOMP_GB_HEIGHT;
            const int32_t n_fit = nw < nh ? nw : nh;

            int32_t n;
            if (n_fit <= 0) {
                n = 1; /* Sub-native viewport already overscaled at 1x */
            } else if ((RECOMP_GB_WIDTH * n_fit == vp_w) ||
                       (RECOMP_GB_HEIGHT * n_fit == vp_h)) {
                /* Exact integer fit on the limiting axis: do not overshoot unnecessarily */
                n = n_fit;
            } else {
                n = n_fit + 1;
            }

            const int32_t dst_w = RECOMP_GB_WIDTH * n;
            const int32_t dst_h = RECOMP_GB_HEIGHT * n;

            out.dst_w = dst_w;
            out.dst_h = dst_h;
            out.dst_x = (vp_w - dst_w) / 2;

            switch (anchor) {
                case RECOMP_CROP_TOP:
                    out.dst_y = 0;
                    break;
                case RECOMP_CROP_BOTTOM:
                    out.dst_y = vp_h - dst_h;
                    break;
                case RECOMP_CROP_CENTER:
                default:
                    out.dst_y = (vp_h - dst_h) / 2;
                    break;
            }

            out.shader_w = dst_w;
            out.shader_h = dst_h;
            out.integer_scale = n;
            break;
        }

        case RECOMP_SCALE_STRETCH:
        default: {
            out.dst_x = 0;
            out.dst_y = 0;
            out.dst_w = vp_w;
            out.dst_h = vp_h;
            out.shader_w = vp_w;
            out.shader_h = vp_h;
            out.integer_scale = 0;
            break;
        }
    }

    return out;
}
