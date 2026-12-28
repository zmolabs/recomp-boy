#version 450

/*
 * Recomp Boy - Game Boy Pocket LCD Shader
 * High-contrast silver-gray monochrome reflective FSTN LCD + crisp pixel grid.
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

vec3 map_pocket_palette(float lum) {
    const vec3 c0 = vec3(0.085, 0.098, 0.082);
    const vec3 c1 = vec3(0.320, 0.352, 0.312);
    const vec3 c2 = vec3(0.615, 0.652, 0.602);
    const vec3 c3 = vec3(0.845, 0.872, 0.822);
    float t = clamp(lum, 0.0, 1.0) * 3.0;
    if (t < 1.0) return mix(c0, c1, t);
    if (t < 2.0) return mix(c1, c2, t - 1.0);
    return mix(c2, c3, t - 2.0);
}

void main() {
    vec3 curr = texture(Source, vTexCoord).rgb;
    vec3 prev = texture(OriginalHistory1, vTexCoord).rgb;

    float ghost = (params.FrameCount > 1u) ? 0.18 : 0.0;
    vec3 blended = mix(curr, prev, ghost);

    float lum = dot(blended, vec3(0.299, 0.587, 0.114));
    vec3 lcd_color = map_pocket_palette(lum);
    const vec3 gap_color = vec3(0.875, 0.900, 0.855);

    vec2 sub = fract(vTexCoord * params.SourceSize.xy);
    vec2 scale = params.OutputSize.xy * params.SourceSize.zw;
    float min_scale = min(scale.x, scale.y);

    float grid_strength = smoothstep(1.8, 3.5, min_scale) * 0.40;
    float border = max(0.10, 0.70 / max(min_scale, 1.0));
    float gx = smoothstep(0.0, border, sub.x) * (1.0 - smoothstep(1.0 - border, 1.0, sub.x));
    float gy = smoothstep(0.0, border, sub.y) * (1.0 - smoothstep(1.0 - border, 1.0, sub.y));

    vec3 out_rgb = mix(gap_color, lcd_color, mix(1.0, gx * gy, grid_strength));
    FragColor = vec4(clamp(out_rgb, 0.0, 1.0), 1.0);
}
