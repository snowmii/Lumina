#ifndef LUMINA_GIVER_TAKER_GI_GLSL
#define LUMINA_GIVER_TAKER_GI_GLSL

#include "primary_depth.glsl"
#include "gi_storage.glsl"

// Primary sun stays full rate; checkerboard neighbours contain only indirect transport.
layout(std430, set = 0, binding = 13) buffer LuminaGiverAccumulation {
    vec4 primarySunRadiance[];
};

bool luminaFinite(vec3 value) {
    return !any(isnan(value)) && !any(isinf(value));
}

bool luminaFinite(float value) {
    return !isnan(value) && !isinf(value);
}
#endif
