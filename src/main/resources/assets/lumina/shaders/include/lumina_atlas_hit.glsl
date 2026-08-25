#ifndef LUMINA_ATLAS_HIT_GLSL
#define LUMINA_ATLAS_HIT_GLSL

// Hit flags:
//   brightness (lightLevel) — independent; direct radiance when > 0
//   opaque / transmits     — mutually exclusive opacity

bool luminaHasBrightness(float lightLevel) {
    return lightLevel > 0.001;
}

vec3 luminaDirectBrightness(vec4 texel, float lightLevel, float intensityScale) {
    if (!luminaHasBrightness(lightLevel)) return vec3(0.0);
    return texel.rgb * texel.a * (lightLevel / 15.0) * intensityScale;
}

void luminaHitOpacity(vec4 texel, bool translucentLayer, out bool opaque, out bool transmits) {
    opaque = !translucentLayer && texel.a > 0.99;
    transmits = !opaque && texel.a >= 0.01;
}

#endif
