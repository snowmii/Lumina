#ifndef LUMINA_NORMAL_UNPACK_GLSL
#define LUMINA_NORMAL_UNPACK_GLSL

vec3 luminaUnpackNormal(ivec2 uv2) {
    int rawX = (uv2.x >> 8) & 0xFF;
    int rawY = (uv2.y >> 8) & 0xFF;
    if (rawX == 0 || rawY == 0) return vec3(0.0);
    vec2 p = (vec2(float(rawX), float(rawY)) - 1.0) / 254.0 * 2.0 - 1.0;
    vec3 v = vec3(p.xy, 1.0 - abs(p.x) - abs(p.y));
    if (v.z < 0.0) {
        vec2 s = vec2(p.x >= 0.0 ? 1.0 : -1.0, p.y >= 0.0 ? 1.0 : -1.0);
        v.xy = (1.0 - abs(v.yx)) * s;
    }
    return normalize(v);
}

vec3 luminaDecodeNormalXY(vec2 encoded) {
    vec2 xy = encoded * 2.0 - 1.0;
    // Deadband UNORM8 neutral (128, 128) quantization roundoff (|xy| <= 1/255 ~= 0.00392)
    if (dot(xy, xy) < 0.0001) xy = vec2(0.0);
    return normalize(vec3(xy, sqrt(max(1.0 - dot(xy, xy), 0.0))));
}

#endif
