#ifndef LUMINA_LIGHT_IRRADIANCE_CACHE_GLSL
#define LUMINA_LIGHT_IRRADIANCE_CACHE_GLSL

#include "light/cells.glsl"

const float IRR_MAX_N = 1024.0;

layout(std430, set = 0, binding = 24) buffer IrradianceCache {
    uint64_t irrKeys[CELLS];
    uint irrVisited[CELL_BITSET_WORDS];
    uint irrOccupied[CELL_BITSET_WORDS];
    uint irrLastHit[CELLS];
    uint irrStagedCount[CELLS];
    uvec2 irrRead[CELLS];
    vec2 irrWatchLong[CELLS];
    vec4 irrWatch[CELLS];
    vec4 irrMean[CELLS];
    float irrStagedSum[CELLS * 3u];
};

#define CELL_KEYS irrKeys
#define CELL_VISITED irrVisited
#define CELL_OCCUPIED irrOccupied
#define CELL_LAST_HIT irrLastHit
#define CELL_TOUCH touchIrrCell
#define CELL_FIND findIrrCell
#define CELL_AGE_BUCKET ageIrrBucket
#include "light/cell_table.glsl"

uint64_t irrKeyAt(vec3 pos, vec3 geomN, float pixelSpread, out uint level) {
    return cellKeyAt(sceneData.xyz, cellAnchor(pos, geomN), cellFace(geomN), cameraEye(), pixelSpread, level);
}

float irrWarmMin() {
    return ceil(1.0 / cacheTolerance());
}

float irrMinCap() {
    return max(cacheZeroRun(), irrWarmMin());
}

vec4 cellIrradiance(uint cell) {
    if (cell == CELL_NONE) return vec4(0.0);
    uvec2 w = irrRead[cell];
    return vec4(unpackHalf2x16(w.x), unpackHalf2x16(w.y));
}

vec4 irradianceAt(uint64_t key) {
    return cellIrradiance(findIrrCell(key, false, false));
}

bool irradianceKnown(vec4 cached) {
    return cached.a >= irrWarmMin();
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

#endif
