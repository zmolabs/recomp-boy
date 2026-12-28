#version 450

/*
 * Recomp Boy - Fractional-Scale Simple LCD (GBC) Shader
 * Texture-free LCD grid computed from pixel coverage,
 * paired with Sharp Shimmerless area balancing, GBC-style color mixing,
 * and exact analytic 2D cell-gap integration (no RGB subpixel fringing).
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

vec3 gbc_color_correct(vec3 c) {
    vec3 lin = pow(clamp(c, 0.0, 1.0), vec3(2.2));
    vec3 out_lin = vec3(
        lin.r * 0.8125 + lin.g * 0.15625 + lin.b * 0.03125,
        lin.r * 0.0625 + lin.g * 0.75000 + lin.b * 0.18750,
        lin.r * 0.03125 + lin.g * 0.18750 + lin.b * 0.78125
    );
    return pow(clamp(out_lin, 0.0, 1.0), vec3(1.0 / 2.2));
}

#include "cell_coverage.inc"

void main() {
    vec3 raw = balanced_sample(Source, sharp_shimmerless_uv(vTexCoord));
    vec3 color = gbc_color_correct(raw);

    vec2 scale = params.OutputSize.xy * params.OriginalSize.zw;
    vec2 invscale = params.OriginalSize.xy * params.OutputSize.zw;
    float min_scale = min(scale.x, scale.y);

    float grid_strength = smoothstep(1.5, 2.5, min_scale) * 0.34;
    const float gap = 0.16;
    vec2 p = vTexCoord * params.OriginalSize.xy;
    float gx = lcd_coverage(p.x, invscale.x, gap);
    float gy = lcd_coverage(p.y, invscale.y, gap);
    float cell_mask = gx * gy;

    /* Flat neutral-dark TFT gap color (no external paper texture) */
    const vec3 gap_color = vec3(0.05, 0.055, 0.05);
    vec3 out_rgb = mix(gap_color, color, mix(1.0, cell_mask, grid_strength));
    FragColor = vec4(clamp(out_rgb, 0.0, 1.0), 1.0);
}
