#ifndef LUMINA_NORMAL_UNPACK_GLSL
#define LUMINA_NORMAL_UNPACK_GLSL

vec3 luminaDecodeNormalXY(vec2 encoded) {
    vec2 xy = encoded * 2.0 - 1.0;
    if (dot(xy, xy) < 0.0001) xy = vec2(0.0);
    return normalize(vec3(xy, sqrt(max(1.0 - dot(xy, xy), 0.0))));
}

#endif
