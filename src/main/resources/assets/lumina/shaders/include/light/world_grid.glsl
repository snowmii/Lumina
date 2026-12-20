#ifndef LUMINA_LIGHT_WORLD_GRID_GLSL
#define LUMINA_LIGHT_WORLD_GRID_GLSL
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
#extension GL_EXT_shader_atomic_int64 : require
#extension GL_EXT_shader_atomic_float : require

#include "core/math.glsl"
#include "core/settings.glsl"

const uint WORLD_GRID_BUCKETS = 4096u;
const uint WORLD_GRID_BUCKET_SLOTS = 16u;
const uint WORLD_GRID_CELLS = 65536u;
const uint WORLD_GRID_NONE = 0xFFFFFFFFu;
const uint WORLD_GRID_VISITED_WORDS = 2048u;
const uint64_t WORLD_GRID_EMPTY = 0ul;

const uint CELL_LIGHTS = 16u;
const uint CELL_DISCOVER_LIGHTS = 8u;
const uint CELL_LIST_SLOT_NONE = 0xFFFFFFFFu;
const uint CELL_READ_VECS = 4u;
const uint CELL_ID_MASK = 0xFFFFFu;
const uint CELL_GEN_SHIFT = 20u;
const uint CELL_PROB_SHIFT = 20u;
const uint CELL_PROB_SCALE = 4095u;
const float LIST_MAX_N = 1024.0;
const float IRR_MAX_N = 1024.0;

const uint MAX_CELL_LEVEL = 31u;
const uint MIN_CELL_LEVEL = 1u;
const float CELL_SCREEN_PIXELS = 32.0;
const float CELL_UNITS_PER_BLOCK = 4.0;
const uint IRR_WORDS = 3u;
const int SECTION_CELL_UNITS = 16 * int(CELL_UNITS_PER_BLOCK);

layout(std430, set = 0, binding = 23) buffer WorldGrid {
    uint64_t worldGridKeys[WORLD_GRID_CELLS];
    uint worldGridVisited[WORLD_GRID_VISITED_WORDS];
    uint worldGridOccupied[WORLD_GRID_VISITED_WORDS];
    uint worldGridDirty[WORLD_GRID_VISITED_WORDS];
    uint worldGridLastHit[WORLD_GRID_CELLS];

    uvec4 cellLightRead[WORLD_GRID_CELLS * CELL_READ_VECS];
    vec2 cellListMeta[WORLD_GRID_CELLS];

    uint cellLightIds[WORLD_GRID_CELLS * CELL_LIGHTS];
    float cellLightWeight[WORLD_GRID_CELLS * CELL_LIGHTS];
    float cellLightInertia[WORLD_GRID_CELLS * CELL_LIGHTS];
    vec2 cellUnlisted[WORLD_GRID_CELLS];

    float stageListedSum[WORLD_GRID_CELLS * CELL_LIGHTS];
    uint stageListedTries[WORLD_GRID_CELLS * CELL_LIGHTS];
    uint stageDiscoverIds[WORLD_GRID_CELLS * CELL_DISCOVER_LIGHTS];
    float stageDiscoverSum[WORLD_GRID_CELLS * CELL_DISCOVER_LIGHTS];
    uint stageDiscoverCount[WORLD_GRID_CELLS * CELL_DISCOVER_LIGHTS];
    float stageUnlistedSum[WORLD_GRID_CELLS];
    uint stageUnlistedTries[WORLD_GRID_CELLS];
    uint stageListSamples[WORLD_GRID_CELLS];

    uvec2 cellIrrRead[WORLD_GRID_CELLS];
    float stageIrrSum[WORLD_GRID_CELLS * IRR_WORDS];
    uint stageIrrSamples[WORLD_GRID_CELLS];
    float cellIrrMean[WORLD_GRID_CELLS * IRR_WORDS];
    vec4 cellIrrStats[WORLD_GRID_CELLS];
};

bool cellTrainSlot(uint seed) {
    return (pcgHash(seed) & uint(lightParams.y)) == 0u;
}

bool listKnown(uint cell) {
    return cell != WORLD_GRID_NONE && cellListMeta[cell].y > 0.0;
}

float cellListShare(uint cell) {
    return cell != WORLD_GRID_NONE ? cellListMeta[cell].x : 0.0;
}

float cellListPdf(uint cell, uint light, out uint slot) {
    slot = CELL_LIST_SLOT_NONE;
    if (cell == WORLD_GRID_NONE) return 0.0;
    uint target = light + 1u;
    uint base = cell * CELL_READ_VECS;
    for (uint v = 0u; v < CELL_READ_VECS; ++v) {
        uvec4 w = cellLightRead[base + v];
        for (uint i = 0u; i < 4u; ++i) {
            uint id = w[i] & CELL_ID_MASK;
            if (id == 0u) return 0.0;
            if (id == target) {
                slot = v * 4u + i;
                return float(w[i] >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
            }
        }
    }
    return 0.0;
}

float cellListPdf(uint cell, uint light) {
    uint unusedSlot;
    return cellListPdf(cell, light, unusedSlot);
}

void cellListPick(uint cell, float u, out uint light, out float prob, out uint slot) {
    uint base = cell * CELL_READ_VECS;
    uint target = min(uint(clamp(u, 0.0, 1.0) * float(CELL_PROB_SCALE)), CELL_PROB_SCALE - 1u);
    uint last = cellLightRead[base].x;
    uint lastSlot = 0u;
    for (uint v = 0u; v < CELL_READ_VECS; ++v) {
        uvec4 w = cellLightRead[base + v];
        for (uint i = 0u; i < 4u; ++i) {
            uint e = w[i];
            uint id = e & CELL_ID_MASK;
            if (id == 0u) {
                light = (last & CELL_ID_MASK) - 1u;
                prob = float(last >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
                slot = lastSlot;
                return;
            }
            last = e;
            lastSlot = v * 4u + i;
            uint pq = e >> CELL_PROB_SHIFT;
            if (target < pq) {
                light = id - 1u;
                prob = float(pq) * (1.0 / float(CELL_PROB_SCALE));
                slot = lastSlot;
                return;
            }
            target -= pq;
        }
    }
    light = (last & CELL_ID_MASK) - 1u;
    prob = float(last >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
    slot = lastSlot;
}

uint electedKeyCount(uint key) {
#ifdef LUMINA_SUBGROUP_COALESCE
    for (;;) {
        if (subgroupBroadcastFirst(key) == key) {
            uint count = subgroupBallotBitCount(subgroupBallot(true));
            return subgroupElect() ? count : 0u;
        }
    }
#else
    return 1u;
#endif
}

void markCellDirty(uint cell) {
#ifdef LUMINA_SUBGROUP_COALESCE
    if (!subgroupAllEqual(cell) || subgroupElect())
#endif
    {
        uint w = cell >> 5u;
        uint bit = 1u << (cell & 31u);
        if ((worldGridDirty[w] & bit) == 0u) atomicOr(worldGridDirty[w], bit);
    }
}

void countListSample(uint cell) {
    if (cell == WORLD_GRID_NONE) return;
    uint count = electedKeyCount(cell);
    if (count > 0u) {
        atomicAdd(stageListSamples[cell], count);
        markCellDirty(cell);
    }
}

void stageListedLightTry(uint cell, uint slot) {
    if (cell == WORLD_GRID_NONE || slot >= CELL_LIGHTS) return;
    atomicAdd(stageListedTries[cell * CELL_LIGHTS + slot], 1u);
    markCellDirty(cell);
}

void stageListedLightHit(uint cell, uint slot, float y) {
    if (cell == WORLD_GRID_NONE || slot >= CELL_LIGHTS || !(y > 0.0) || isinf(y)) return;
    atomicAdd(stageListedSum[cell * CELL_LIGHTS + slot], y);
    markCellDirty(cell);
}

void stageDiscoverLight(uint cell, uint packedId, float y) {
    if (cell == WORLD_GRID_NONE || packedId == 0u || !(y > 0.0) || isinf(y)) return;
    uint base = cell * CELL_DISCOVER_LIGHTS;
    for (uint i = 0u; i < CELL_DISCOVER_LIGHTS; ++i) {
        uint cur = stageDiscoverIds[base + i];
        if (cur == 0u) cur = atomicCompSwap(stageDiscoverIds[base + i], 0u, packedId);
        if (cur == 0u || cur == packedId) {
            atomicAdd(stageDiscoverSum[base + i], y);
            atomicAdd(stageDiscoverCount[base + i], 1u);
            markCellDirty(cell);
            return;
        }
    }
}

void stageUnlistedTry(uint cell) {
    if (cell == WORLD_GRID_NONE) return;
    atomicAdd(stageUnlistedTries[cell], 1u);
    markCellDirty(cell);
}

void stageUnlistedHit(uint cell, float y) {
    if (cell == WORLD_GRID_NONE || !(y > 0.0) || isinf(y)) return;
    atomicAdd(stageUnlistedSum[cell], y);
    markCellDirty(cell);
}

void countIrrSample(uint cell) {
    if (cell == WORLD_GRID_NONE) return;
    uint count = electedKeyCount(cell);
    if (count > 0u) {
        atomicAdd(stageIrrSamples[cell], count);
        markCellDirty(cell);
    }
}

void stageIrradiance(uint cell, vec3 e) {
    if (cell == WORLD_GRID_NONE || !finiteVec3(e) || !(max(max(e.r, e.g), e.b) > 0.0)) return;
    uint base = cell * IRR_WORDS;
    atomicAdd(stageIrrSum[base], e.r);
    atomicAdd(stageIrrSum[base + 1u], e.g);
    atomicAdd(stageIrrSum[base + 2u], e.b);
    markCellDirty(cell);
}

float listExploreFloor() {
    return globalDiscoveryFloor();
}

float listMaxInertia() {
    return 1.0 / listExploreFloor();
}

float irrWarmMin() {
    return ceil(1.0 / cacheTolerance());
}

float irrMinCap() {
    return max(cacheZeroRun(), irrWarmMin());
}

vec4 cellIrradiance(uint cell) {
    if (cell == WORLD_GRID_NONE) return vec4(0.0);
    uvec2 w = cellIrrRead[cell];
    return vec4(unpackHalf2x16(w.x), unpackHalf2x16(w.y));
}

bool irradianceKnown(vec4 cached) {
    return cached.a >= irrWarmMin();
}

uint64_t packCellKey(ivec3 c, uint level, uint face) {
    uint64_t k = (uint64_t(uint(c.x) & 0x3FFFFFu) << 22) | uint64_t(uint(c.z) & 0x3FFFFFu);
    k = (((k << 11) | uint64_t(uint(c.y) & 0x7FFu)) << 5) | uint64_t(level);
    return (((k << 3) | uint64_t(face)) << 1) | 1ul;
}

ivec3 wrapCellCoord(ivec3 c) {
    return ivec3(bitfieldExtract(c.x, 0, 22), bitfieldExtract(c.y, 0, 11), bitfieldExtract(c.z, 0, 22));
}

void unpackCellKey(uint64_t k, out ivec3 c, out uint level, out uint face) {
    face = uint((k >> 1) & 7ul);
    level = uint((k >> 4) & 31ul);
    c = wrapCellCoord(ivec3(int(k >> 42), int(k >> 9), int(k >> 20)));
}

ivec3 cellCoord(ivec3 units, uint level, uint face) {
    uint axis = face >> 1u;
    ivec3 c = units >> int(level);
    c[axis] = units[axis] >> int(MIN_CELL_LEVEL);
    return c;
}

float cellEdgeForLevel(uint level) {
    return exp2(float(level)) / CELL_UNITS_PER_BLOCK;
}

void touchCell(uint slot) {
#ifdef LUMINA_SUBGROUP_COALESCE
    if (!subgroupAllEqual(slot) || subgroupElect())
#endif
    {
        uint w = slot >> 5u;
        uint bit = 1u << (slot & 31u);
        if ((worldGridVisited[w] & bit) == 0u) atomicOr(worldGridVisited[w], bit);
    }
}

uint findCellSlot(uint64_t key, bool insert, bool touch) {
    uint bucket = pcgHash(uint(key) ^ pcgHash(uint(key >> 32))) & (WORLD_GRID_BUCKETS - 1u);
    uint occWord = bucket >> 1u;
    uint occShift = (bucket & 1u) * 16u;
    uint occMask = (worldGridOccupied[occWord] >> occShift) & 0xFFFFu;
    uint base = bucket * WORLD_GRID_BUCKET_SLOTS;

    for (uint s = occMask; s != 0u; s &= s - 1u) {
        uint slot = base + uint(findLSB(s));
        if (worldGridKeys[slot] == key) {
            if (touch) touchCell(slot);
            return slot;
        }
    }
    if (!insert) return WORLD_GRID_NONE;

    for (uint f = (~occMask) & 0xFFFFu; f != 0u; f &= f - 1u) {
        uint i = uint(findLSB(f));
        uint slot = base + i;
        uint64_t prev = atomicCompSwap(worldGridKeys[slot], WORLD_GRID_EMPTY, key);
        if (prev == WORLD_GRID_EMPTY || prev == key) {
            if (prev == WORLD_GRID_EMPTY) atomicOr(worldGridOccupied[occWord], 1u << (occShift + i));
            if (touch) touchCell(slot);
            return slot;
        }
    }
    return WORLD_GRID_NONE;
}

vec3 cellAnchor(vec3 pos, vec3 geomN) {
    return pos - geomN * (1.0 / 32.0);
}

uint cellFace(vec3 geomN) {
    vec3 a = abs(geomN);
    uint axis = a.x >= a.y && a.x >= a.z ? 0u : (a.y >= a.z ? 1u : 2u);
    return axis * 2u + (geomN[axis] < 0.0 ? 1u : 0u);
}

uint levelAtDistance(float blocks, float pixelSpread) {
    float units = blocks * pixelSpread * CELL_SCREEN_PIXELS * CELL_UNITS_PER_BLOCK;
    return min(uint(round(log2(max(units, exp2(float(MIN_CELL_LEVEL)))))), MAX_CELL_LEVEL);
}

float cellEdgeAt(vec3 pos, vec3 geomN, vec3 eye, float pixelSpread) {
    return cellEdgeForLevel(levelAtDistance(distance(cellAnchor(pos, geomN), eye), pixelSpread));
}

ivec3 cellInPlane(uint face) {
    uint axis = face >> 1u;
    return ivec3(1) - ivec3(equal(ivec3(axis), ivec3(0, 1, 2)));
}

bool tileSplitsAt(ivec3 units, uint level, uint face, ivec3 eyeUnit, vec3 eyeFrac, float scaleSq) {
    if (level <= MIN_CELL_LEVEL) return false;
    uint axis = face >> 1u;
    int s = 1 << min(level, 20u);
    ivec3 size = ivec3(s);
    size[axis] = 1 << MIN_CELL_LEVEL;
    vec3 delta = vec3((units & ~(size - 1)) - eyeUnit) + vec3(size) * 0.5 - eyeFrac;
    float fs = float(s);
    return dot(delta, delta) * scaleSq < 0.5 * fs * fs;
}

uint leafLevelAt(ivec3 section, ivec3 units, uint face, vec3 at, vec3 eye, float pixelSpread) {
    vec3 eyeUnits = eye * CELL_UNITS_PER_BLOCK;
    ivec3 eyeUnit = section * SECTION_CELL_UNITS + ivec3(floor(eyeUnits));
    vec3 eyeFrac = fract(eyeUnits);
    float scale = pixelSpread * CELL_SCREEN_PIXELS;
    float scaleSq = scale * scale;
    uint level = levelAtDistance(distance(at, eye), pixelSpread);
    if (level < MAX_CELL_LEVEL && !tileSplitsAt(units, level + 1u, face, eyeUnit, eyeFrac, scaleSq)) return level + 1u;
    if (tileSplitsAt(units, level, face, eyeUnit, eyeFrac, scaleSq)) return level - 1u;
    return level;
}

uint findCellAt(ivec3 section, vec3 at, uint face, vec3 eye, float pixelSpread, bool insert, out uint cellLevel) {
    ivec3 units = section * SECTION_CELL_UNITS + ivec3(floor(at * CELL_UNITS_PER_BLOCK));
    cellLevel = leafLevelAt(section, units, face, at, eye, pixelSpread);
    return findCellSlot(packCellKey(cellCoord(units, cellLevel, face), cellLevel, face), insert, true);
}

uint lookupCell(
    ivec3 section, vec3 pos, vec3 geomN, vec3 eye, float pixelSpread, bool train, bool jitter,
    inout uint seed, out uint exactCell, out uint cellLevel
) {
    uint face = cellFace(geomN);
    vec3 at = cellAnchor(pos, geomN);
    exactCell = findCellAt(section, at, face, eye, pixelSpread, train, cellLevel);
    if (exactCell != WORLD_GRID_NONE || train || !jitter || debugView() == DEBUG_VIEW_WORLD_GRID) {
        return exactCell;
    }
    uint axis = face >> 1u;
    float edge = cellEdgeForLevel(cellLevel);
    vec3 jittered = at;
    jittered[axis == 0u ? 1u : 0u] += (nextFloat(seed) - 0.5) * edge;
    jittered[axis == 2u ? 1u : 2u] += (nextFloat(seed) - 0.5) * edge;
    uint neighbourLevel;
    uint neighbour = findCellAt(section, jittered, face, eye, pixelSpread, false, neighbourLevel);
    if (neighbour == WORLD_GRID_NONE) return WORLD_GRID_NONE;
    cellLevel = neighbourLevel;
    return neighbour;
}

#endif
