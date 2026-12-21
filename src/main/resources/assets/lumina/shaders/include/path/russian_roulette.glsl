#ifndef LUMINA_PATH_RUSSIAN_ROULETTE_GLSL
#define LUMINA_PATH_RUSSIAN_ROULETTE_GLSL

#include "core/math.glsl"

bool survivesRussianRoulette(bool enabled, inout vec3 tp, inout uint seed) {
    float s = max(max(tp.r, tp.g), tp.b);
    float surv = max(s, 0.05);
    if (!enabled || s >= 1.0) return true;
    if (nextFloat(seed) >= surv) return false;
    tp /= surv;
    return true;
}

#endif
