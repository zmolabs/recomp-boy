#version 450

/*
 * sharp-shimmerless
 * Author: zadpos (Woohyun-Kang/Sharp-Shimmerless-Shader, commit 2a74e7af)
 * License: Public domain / CC0-1.0
 *
 * Area-balanced sharp pixel scaling with a single hardware-bilinear lookup.
 * Eliminates uneven pixel widths and scrolling shimmer at fractional scales
 * (e.g. 4.5x on 720x720) while remaining bit-exact sharp at integer scales.
 */

layout(push_constant) uniform Push {
    vec4 OutputSize;
    vec4 OriginalSize;
    vec4 SourceSize;
    uint FrameCount;
} params;

layout(std140, set = 0, binding = 0) uniform UBO {
    mat4 MVP;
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

void main() {
    vec2 pixel = vTexCoord * params.OutputSize.xy * params.SourceSize.xy * params.OriginalSize.zw;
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

    FragColor = vec4(texture(Source, mod_texel * params.SourceSize.zw).rgb, 1.0);
}
