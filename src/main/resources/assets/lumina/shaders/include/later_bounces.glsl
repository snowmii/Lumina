#ifndef LUMINA_LATER_BOUNCES_GLSL
#define LUMINA_LATER_BOUNCES_GLSL

#include "gi_storage.glsl"

// Half resolution uses only even/even pixels; checkerboard publishes traced pixels.
layout(std430, set = 0, binding = 23) buffer LuminaLaterBounces {
    vec4 laterBounceRadiance[];
};

bool luminaHalfResolutionBounces(int flags) { return (flags & 4) != 0; }
bool luminaLaterBounceSample(ivec2 pixel) { return all(equal(pixel & 1, ivec2(0))); }
bool luminaTraceBounce(int step, ivec2 pixel, int flags) {
    return step == 0 || !luminaHalfResolutionBounces(flags) || luminaLaterBounceSample(pixel);
}
uint luminaLaterBounceIndex(ivec2 pixel, ivec2 size) {
    return luminaScratchRow(uint(pixel.y * size.x + pixel.x));
}

#endif
