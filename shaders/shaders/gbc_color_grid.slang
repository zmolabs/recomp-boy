#version 450

/*
 * Recomp Boy - Game Boy Color Reflective TFT LCD Shader
 * GBC-style color mix + subtle RGB pixel grid.
 */

layout(push_constant) uniform Push {
    vec4 SourceSize;
    vec4 OriginalSize;
    vec4 OutputSize;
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

vec3 gbc_color_correct(vec3 c) {
    /* Blend channels in linear light. Each row sums to one to preserve neutral grays. */
    vec3 lin = pow(clamp(c, 0.0, 1.0), vec3(2.2));
    vec3 out_lin = vec3(
        lin.r * 0.8125 + lin.g * 0.15625 + lin.b * 0.03125,
        lin.r * 0.0625 + lin.g * 0.75000 + lin.b * 0.18750,
        lin.r * 0.03125 + lin.g * 0.18750 + lin.b * 0.78125
    );
    return pow(clamp(out_lin, 0.0, 1.0), vec3(1.0 / 2.2));
}

void main() {
    vec3 raw = texture(Source, vTexCoord).rgb;
    vec3 corrected = gbc_color_correct(raw);

    vec2 sub = fract(vTexCoord * params.SourceSize.xy);
    vec2 scale = params.OutputSize.xy * params.SourceSize.zw;
    float min_scale = min(scale.x, scale.y);

    /* Subtle dark LCD cell borders */
    float grid_strength = smoothstep(2.0, 4.0, min_scale) * 0.28;
    float border = max(0.10, 0.70 / max(min_scale, 1.0));
    float gx = smoothstep(0.0, border, sub.x) * (1.0 - smoothstep(1.0 - border, 1.0, sub.x));
    float gy = smoothstep(0.0, border, sub.y) * (1.0 - smoothstep(1.0 - border, 1.0, sub.y));
    float cell = mix(1.0 - grid_strength, 1.0, gx * gy);

    /* Gentle RGB subpixel accent when output scale >= 3x */
    float sub_strength = smoothstep(2.8, 5.0, min_scale) * 0.10;
    vec3 rgb_mask = vec3(1.0);
    if (sub.x < 0.3333) {
        rgb_mask = vec3(1.0 + sub_strength, 1.0 - 0.5 * sub_strength, 1.0 - 0.5 * sub_strength);
    } else if (sub.x < 0.6667) {
        rgb_mask = vec3(1.0 - 0.5 * sub_strength, 1.0 + sub_strength, 1.0 - 0.5 * sub_strength);
    } else {
        rgb_mask = vec3(1.0 - 0.5 * sub_strength, 1.0 - 0.5 * sub_strength, 1.0 + sub_strength);
    }

    vec3 out_rgb = corrected * cell * rgb_mask;
    FragColor = vec4(clamp(out_rgb, 0.0, 1.0), 1.0);
}
