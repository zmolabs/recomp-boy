// Sharp Shimmerless UVs already encode pixel coverage as bilinear weights.
// For Pixellate, blend the same four texels in linear light instead.
#pragma parameter PIXELLATE "Pixellate" 0.0 0.0 1.0 1.0
vec3 balanced_sample(sampler2D image, vec2 uv) {
    if (global.PIXELLATE < 0.5) return texture(image, uv).rgb;
    vec2 pos = uv * params.SourceSize.xy - 0.5;
    vec2 weight = fract(pos);
    ivec2 limit = ivec2(params.SourceSize.xy) - 1;
    ivec2 lo = clamp(ivec2(floor(pos)), ivec2(0), limit);
    ivec2 hi = clamp(ivec2(floor(pos)) + 1, ivec2(0), limit);
    vec3 a = pow(texelFetch(image, lo, 0).rgb, vec3(2.2));
    vec3 b = pow(texelFetch(image, ivec2(hi.x, lo.y), 0).rgb, vec3(2.2));
    vec3 c = pow(texelFetch(image, ivec2(lo.x, hi.y), 0).rgb, vec3(2.2));
    vec3 d = pow(texelFetch(image, hi, 0).rgb, vec3(2.2));
    return pow(mix(mix(a, b, weight.x), mix(c, d, weight.x), weight.y), vec3(1.0 / 2.2));
}
