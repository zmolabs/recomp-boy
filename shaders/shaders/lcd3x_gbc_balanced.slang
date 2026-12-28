#version 450

/*
 * Recomp Boy - Fractional-Scale LCD3x GBC Shader
 * Inspired by Gigaherz's handheld/lcd3x.slang + Sharp Shimmerless area balancing
 * + GBC-style color mixing.
 *
 * Uses exact analytic sinc(pi * h) area integration of the vertical scanline
 * and RGB-channel horizontal sinusoids so fractional scales (e.g. 4.5x on 720x720)
 * remain free of repeating moire bands and scrolling shimmer.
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

vec3 gbc_color_correct(vec3 c) {
    vec3 lin = pow(clamp(c, 0.0, 1.0), vec3(2.2));
    vec3 out_lin = vec3(
        lin.r * 0.8125 + lin.g * 0.15625 + lin.b * 0.03125,
        lin.r * 0.0625 + lin.g * 0.75000 + lin.b * 0.18750,
        lin.r * 0.03125 + lin.g * 0.18750 + lin.b * 0.78125
    );
    return pow(clamp(out_lin, 0.0, 1.0), vec3(1.0 / 2.2));
}

float sinc_pi(float x) {
    float px = PI * x;
    return (abs(px) < 1e-4) ? 1.0 : (sin(px) / px);
}

void main() {
    vec3 raw = balanced_sample(Source, sharp_shimmerless_uv(vTexCoord));
    vec3 color = gbc_color_correct(raw);

    vec2 scale = params.OutputSize.xy * params.OriginalSize.zw;
    vec2 invscale = params.OriginalSize.xy * params.OutputSize.zw;
    float min_scale = min(scale.x, scale.y);

    float fade = smoothstep(1.5, 2.5, min_scale);
    /* Keep RGB subpixel modulation gentle below 3x to prevent color fringing */
    float rgb_fade = smoothstep(2.5, 4.0, min_scale);

    vec2 angle = vTexCoord * TWO_PI * params.OriginalSize.xy;
    float sx = sinc_pi(invscale.x);
    float sy = sinc_pi(invscale.y);

    /* Exact area-integrated lcd3x vertical scanline modulation */
    const float brighten_scanlines = 12.0;
    float y_sin = sin(angle.y) * sy;
    float yfactor = mix(1.0, (brighten_scanlines + y_sin) / (brighten_scanlines + 1.0), fade);

    /* Exact area-integrated lcd3x horizontal RGB subpixel modulation */
    const float brighten_lcd = 5.5;
    const vec3 offsets = PI * vec3(0.5, 0.5 - 2.0 / 3.0, 0.5 - 4.0 / 3.0);
    vec3 x_sin = sin(vec3(angle.x) + offsets) * sx;
    vec3 xfactors = mix(vec3(1.0), (brighten_lcd + x_sin) / (brighten_lcd + 1.0), rgb_fade);

    /* Subtle horizontal cell-edge darkening even when RGB subpixel accent is faded */
    float x_cell = mix(1.0, (14.0 - cos(angle.x) * sx) / 15.0, fade * (1.0 - 0.6 * rgb_fade));

    vec3 out_rgb = color * yfactor * xfactors * x_cell * (1.0 + 0.08 * fade);
    FragColor = vec4(clamp(out_rgb, 0.0, 1.0), 1.0);
}
