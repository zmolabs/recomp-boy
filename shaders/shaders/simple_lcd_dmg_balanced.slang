#version 450

/*
 * Recomp Boy - Fractional-Scale Simple LCD (DMG) Shader
 * Texture-free LCD grid computed from pixel coverage,
 * paired with Sharp Shimmerless area balancing, DMG-style olive-green palette,
 * 2-frame LCD response persistence, and exact analytic 2D cell-gap integration.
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
layout(set = 0, binding = 3) uniform sampler2D OriginalHistory1;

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

vec3 map_dmg_palette(float lum) {
    const vec3 c0 = vec3(0.110, 0.185, 0.085);
    const vec3 c1 = vec3(0.255, 0.375, 0.165);
    const vec3 c2 = vec3(0.495, 0.590, 0.250);
    const vec3 c3 = vec3(0.665, 0.725, 0.310);
    float t = clamp(lum, 0.0, 1.0) * 3.0;
    if (t < 1.0) return mix(c0, c1, t);
    if (t < 2.0) return mix(c1, c2, t - 1.0);
    return mix(c2, c3, t - 2.0);
}

#include "cell_coverage.inc"

void main() {
    vec2 sample_uv = sharp_shimmerless_uv(vTexCoord);
    vec3 curr = balanced_sample(Source, sample_uv);
    vec3 prev = balanced_sample(OriginalHistory1, sample_uv);

    float ghost = (params.FrameCount > 1u) ? 0.26 : 0.0;
    vec3 blended = mix(curr, prev, ghost);

    float lum = dot(blended, vec3(0.299, 0.587, 0.114));
    vec3 lcd_color = map_dmg_palette(lum);

    /* Flat reflective DMG surface gap color (no external paper texture) */
    const vec3 gap_color = vec3(0.695, 0.755, 0.335);

    vec2 scale = params.OutputSize.xy * params.OriginalSize.zw;
    vec2 invscale = params.OriginalSize.xy * params.OutputSize.zw;
    float min_scale = min(scale.x, scale.y);

    float grid_strength = smoothstep(1.5, 2.5, min_scale) * 0.52;
    const float gap = 0.18;
    vec2 p = vTexCoord * params.OriginalSize.xy;
    float gx = lcd_coverage(p.x, invscale.x, gap);
    float gy = lcd_coverage(p.y, invscale.y, gap);
    float cell_mask = gx * gy;

    vec3 out_rgb = mix(gap_color, lcd_color, mix(1.0, cell_mask, grid_strength));
    FragColor = vec4(clamp(out_rgb, 0.0, 1.0), 1.0);
}
