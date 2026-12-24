#ifndef LUMINA_LIGHT_IRRADIANCE_CACHE_GLSL
#define LUMINA_LIGHT_IRRADIANCE_CACHE_GLSL

#include "light/world_grid.glsl"

const float IRR_MIN_DIFFUSE_SHARE = 0.5;

layout(std430, set = 0, binding = 24) buffer IrradianceCache {
    uint irrLastTaught[CELLS];
    uint irrStagedCount[CELLS];
    uvec2 irrRead[CELLS];
    vec4 irrMean[CELLS];
    float irrStagedSum[CELLS * 3u];
};

float irrMemory() {
    return ceil(cacheZeroRun());
}

uint irrLifetime() {
    float teachChance = IRR_MIN_DIFFUSE_SHARE / float(lightParams.y + 1);
    return uint(ceil(log(irrMemory() / cacheTolerance()) / teachChance));
}

vec4 cellIrradiance(uint cell) {
    if (cell == CELL_NONE) return vec4(0.0);
    uvec2 w = irrRead[cell];
    return vec4(unpackHalf2x16(w.x), unpackHalf2x16(w.y));
}

bool irradianceKnown(vec4 cached) {
    return cached.a > 0.0;
}

void countIrrSample(uint cell) {
    uint count = electedKeyCount(cell);
    if (count > 0u) atomicAdd(irrStagedCount[cell], count);
}

void stageIrradiance(uint cell, vec3 e) {
    if (cell == CELL_NONE || !finiteVec3(e) || !(max(max(e.r, e.g), e.b) > 0.0)) return;
    uint base = cell * 3u;
    atomicAdd(irrStagedSum[base], e.r);
    atomicAdd(irrStagedSum[base + 1u], e.g);
    atomicAdd(irrStagedSum[base + 2u], e.b);
}

vec3 takeStagedIrradiance(uint cell) {
    vec3 sum;
    for (uint i = 0u; i < 3u; ++i) {
        float v = irrStagedSum[cell * 3u + i];
        sum[i] = v > 0.0 && !isinf(v) ? v : 0.0;
        irrStagedSum[cell * 3u + i] = 0.0;
    }
    irrStagedCount[cell] = 0u;
    return sum;
}

void publishIrradiance(uint cell, vec4 mean) {
    vec3 e = min(mean.rgb, vec3(HALF_MAX));
    irrRead[cell] = uvec2(packHalf2x16(e.rg), packHalf2x16(vec2(e.b, mean.a)));
}

void adoptIrradiance(uint cell, uint from, float share) {
    vec4 known = irrMean[from];
    float lessons = known.a * share;
    if (!(lessons > 0.0)) return;
    vec4 mean = irrMean[cell];
    mean = vec4((mean.rgb * mean.a + known.rgb * lessons) / (mean.a + lessons), mean.a + lessons);
    uint taught = irrLastTaught[cell];
    irrLastTaught[cell] = taught == 0u ? irrLastTaught[from] : min(taught, irrLastTaught[from]);
    irrMean[cell] = mean;
    publishIrradiance(cell, mean);
}

void forgetIrradiance(uint cell) {
    irrLastTaught[cell] = 0u;
    irrMean[cell] = vec4(0.0);
    publishIrradiance(cell, vec4(0.0));
    takeStagedIrradiance(cell);
}

#endif
