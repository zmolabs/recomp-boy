#version 450

/*
 * Recomp Boy - Pure LCD Motion Ghosting Shader
 * 2-frame LCD response persistence without color tinting or pixel grid.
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

void main() {
    vec3 curr = texture(Source, vTexCoord).rgb;
    vec3 prev = texture(OriginalHistory1, vTexCoord).rgb;
    float blend = (params.FrameCount > 1u) ? 0.45 : 0.0;
    FragColor = vec4(mix(curr, prev, blend), 1.0);
}
