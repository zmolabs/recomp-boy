#version 450

/*
 * Recomp Boy - DMG Dot-Matrix LCD Shader
 * Pea-green reflective STN palette, crisp pixel dot grid,
 * subtle drop shadow, and 2-frame LCD response ghosting.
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
layout(set = 0, binding = 3) uniform sampler2D OriginalHistory1;

vec3 map_dmg_palette(float lum) {
    /* 4-stop DMG-style reflective olive-green ramp (0=darkest, 1=lightest) */
    const vec3 c0 = vec3(0.110, 0.185, 0.085); /* darkest pixel */
    const vec3 c1 = vec3(0.255, 0.375, 0.165);
    const vec3 c2 = vec3(0.495, 0.590, 0.250);
    const vec3 c3 = vec3(0.665, 0.725, 0.310); /* reflective backlight green */
    float t = clamp(lum, 0.0, 1.0) * 3.0;
    if (t < 1.0) return mix(c0, c1, t);
    if (t < 2.0) return mix(c1, c2, t - 1.0);
    return mix(c2, c3, t - 2.0);
}

void main() {
    vec3 curr = texture(Source, vTexCoord).rgb;
    vec3 prev = texture(OriginalHistory1, vTexCoord).rgb;

    /* 2-frame LCD response persistence (eliminates DMG sprite transparency flicker) */
    float ghost = (params.FrameCount > 1u) ? 0.28 : 0.0;
    vec3 blended = mix(curr, prev, ghost);

    float lum = dot(blended, vec3(0.299, 0.587, 0.114));
    vec3 lcd_color = map_dmg_palette(lum);

    /* Subtle reflective-surface gap color (brighter green between LCD dots) */
    const vec3 bg_green = vec3(0.695, 0.755, 0.335);

    /* Dot-matrix grid in source texel space */
    vec2 texel_pos = vTexCoord * params.SourceSize.xy;
    vec2 sub = fract(texel_pos);
    vec2 scale = params.OutputSize.xy * params.SourceSize.zw;
    float min_scale = min(scale.x, scale.y);

    /* Scale grid visibility smoothly so small viewports stay shimmer-free */
    float grid_strength = smoothstep(1.8, 3.5, min_scale) * 0.45;
    float border = max(0.11, 0.72 / max(min_scale, 1.0));
    float gx = smoothstep(0.0, border, sub.x) * (1.0 - smoothstep(1.0 - border, 1.0, sub.x));
    float gy = smoothstep(0.0, border, sub.y) * (1.0 - smoothstep(1.0 - border, 1.0, sub.y));
    float cell_mask = gx * gy;

    vec3 out_rgb = mix(bg_green, lcd_color, mix(1.0, cell_mask, grid_strength));

    /* Subtle LCD contrast shadow on darker pixels */
    vec2 shadow_uv = vTexCoord - vec2(0.22, 0.22) * params.SourceSize.zw;
    float shadow_lum = dot(texture(Source, shadow_uv).rgb, vec3(0.299, 0.587, 0.114));
    float shadow_darken = (1.0 - shadow_lum) * 0.07 * smoothstep(2.0, 4.0, min_scale);
    out_rgb *= (1.0 - shadow_darken);

    FragColor = vec4(clamp(out_rgb, 0.0, 1.0), 1.0);
}
