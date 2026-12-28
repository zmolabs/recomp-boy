#version 450

/*
 * Recomp Boy - Fractional-Scale Dot Matrix LCD Shader
 * Inspired by Themaister's handheld/dot.slang + Sharp Shimmerless area balancing.
 *
 * Combines 1-sample area-balanced pixel resampling (filter_linear0 = true) with an
 * analytically area-integrated raised-cosine dot matrix and subtle luminance bloom.
 * Eliminates both scrolling shimmer and repeating moire bands at non-integer scales
 * such as 4.5x (720x648 on 720x720) while staying crisp at integer scales.
 */

layout(push_constant) uniform Push {
    vec4 SourceSize;
    vec4 OriginalSize;
    vec4 OutputSize;
    uint FrameCount;
} params;

layout(std140, set = 0, binding = 0) uniform UBO {
    mat4 MVP;
    float PIXELLATE;
} global;

#pragma stage vertex
layout(location = 0) in vec4 Position;
layout(location = 1) in vec2 TexCoord;
layout(location = 0) out vec2 vTexCoord;

void main() {
    gl_Position = global.MVP * Position;
    vTexCoord = TexCoord;
}

#pragma stage fragment
layout(location = 0) in vec2 vTexCoord;
layout(location = 0) out vec4 FragColor;

layout(set = 0, binding = 2) uniform sampler2D Source;

const float PI = 3.14159265359;
const float TWO_PI = 6.28318530718;

#include "balance.inc"
vec2 sharp_shimmerless_uv(vec2 uv) {
    vec2 pixel = uv * params.OutputSize.xy;
    vec2 pixel_floored = floor(pixel);
    vec2 pixel_ceiled = ceil(pixel);
    vec2 scale = params.OutputSize.xy * params.SourceSize.zw;
    vec2 invscale = params.SourceSize.xy * params.OutputSize.zw;
    vec2 texel_floored = floor(invscale * pixel_floored);
    vec2 texel_ceiled = floor(invscale * pixel_ceiled);

    vec2 mod_texel;
    if (texel_floored.x == texel_ceiled.x) {
        mod_texel.x = texel_ceiled.x + 0.5;
    } else {
        float w = clamp(scale.x * texel_ceiled.x - pixel_floored.x, 0.0, 1.0);
        mod_texel.x = texel_ceiled.x + 0.5 - w;
    }
    if (texel_floored.y == texel_ceiled.y) {
        mod_texel.y = texel_ceiled.y + 0.5;
    } else {
        float w = clamp(scale.y * texel_ceiled.y - pixel_floored.y, 0.0, 1.0);
        mod_texel.y = texel_ceiled.y + 0.5 - w;
    }
    return mod_texel * params.SourceSize.zw;
}

float sinc_pi(float x) {
    float px = PI * x;
    return (abs(px) < 1e-4) ? 1.0 : (sin(px) / px);
}

void main() {
    vec3 color = balanced_sample(Source, sharp_shimmerless_uv(vTexCoord));

    vec2 scale = params.OutputSize.xy * params.OriginalSize.zw;
    vec2 invscale = params.OriginalSize.xy * params.OutputSize.zw;
    float min_scale = min(scale.x, scale.y);

    /* Fade dot modulation smoothly below 2x so tiny viewports never alias */
    float fade = smoothstep(1.5, 2.5, min_scale);

    /* Exact 1D area integral of raised-cosine dot profile (1 - cos(2*pi*u)) / 2
     * over [u - h/2, u + h/2]: 0.5 - 0.5 * cos(2*pi*u) * sinc(pi * h). */
    vec2 p = vTexCoord * params.OriginalSize.xy;
    float sx = sinc_pi(invscale.x);
    float sy = sinc_pi(invscale.y);
    float dx = 0.5 - 0.5 * cos(TWO_PI * p.x) * sx;
    float dy = 0.5 - 0.5 * cos(TWO_PI * p.y) * sy;

    /* Subtle luminance-dependent bloom (brighter dots fill slightly more of the cell) */
    float lum = dot(color, vec3(0.299, 0.587, 0.114));
    float dot_depth = mix(0.30, 0.22, lum) * fade;
    float mx = mix(1.0 - dot_depth, 1.0, dx);
    float my = mix(1.0 - dot_depth, 1.0, dy);
    float mask = mx * my;

    /* Slight gain compensation so average brightness stays balanced */
    float comp = 1.0 + 0.14 * fade;
    FragColor = vec4(clamp(color * mask * comp, 0.0, 1.0), 1.0);
}
