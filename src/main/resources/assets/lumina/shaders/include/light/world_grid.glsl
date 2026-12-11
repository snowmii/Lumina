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
const uint CELL_STAGE_LIGHTS = 24u;
const uint CELL_READ_VECS = 4u;
const uint CELL_ID_MASK = 0xFFFFFu;
const uint CELL_GEN_SHIFT = 20u;
const uint CELL_PROB_SHIFT = 20u;
const uint CELL_PROB_SCALE = 4095u;
const uint MAX_CELL_LEVEL = 31u;
const uint MIN_CELL_LEVEL = 1u;
const float CELL_SCREEN_PIXELS = 32.0;
const float CELL_UNITS_PER_BLOCK = 4.0;
const uint IRR_WORDS = 4u;
const int SECTION_CELL_UNITS = 16 * int(CELL_UNITS_PER_BLOCK);
const uint WORLD_GRID_EDITS = 4095u;

layout(std430, set = 0, binding = 23) buffer WorldGrid {
    uint64_t worldGridKeys[WORLD_GRID_CELLS];
    uint worldGridVisited[WORLD_GRID_VISITED_WORDS];
    uint worldGridOccupied[WORLD_GRID_VISITED_WORDS];
    uvec4 cellLightRead[WORLD_GRID_CELLS * CELL_READ_VECS];
    uvec2 cellIrrRead[WORLD_GRID_CELLS];
    float cellShare[WORLD_GRID_CELLS];
    uint stageLightIds[WORLD_GRID_CELLS * CELL_STAGE_LIGHTS];
    float stageLightSum[WORLD_GRID_CELLS * CELL_STAGE_LIGHTS];
    uint stageSamples[WORLD_GRID_CELLS];
    float stageDirectSum[WORLD_GRID_CELLS];
    uint worldGridLastHit[WORLD_GRID_CELLS];
    float cellHistSum[WORLD_GRID_CELLS * CELL_LIGHTS];
    float cellHistDirect[WORLD_GRID_CELLS];
    float cellHistN[WORLD_GRID_CELLS];
    float stageIrrSum[WORLD_GRID_CELLS * IRR_WORDS];
    float histIrrSum[WORLD_GRID_CELLS * IRR_WORDS];
    ivec4 editedSections[WORLD_GRID_EDITS + 1u];
};

bool cellTrainSlot(uint seed) {
    return (pcgHash(seed) & uint(lightParams.y)) == 0u;
}

float cellListPdf(uint cell, uint light) {
    if (cell == WORLD_GRID_NONE) return 0.0;
    uint target = light + 1u;
    uint base = cell * CELL_READ_VECS;
    for (uint v = 0u; v < CELL_READ_VECS; ++v) {
        uvec4 w = cellLightRead[base + v];
        for (uint i = 0u; i < 4u; ++i) {
            uint id = w[i] & CELL_ID_MASK;
            if (id == 0u) return 0.0;
            if (id == target) return float(w[i] >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
        }
    }
    return 0.0;
}

void cellListPick(uint cell, float u, out uint light, out float prob) {
    uint base = cell * CELL_READ_VECS;
    uint target = min(uint(clamp(u, 0.0, 1.0) * float(CELL_PROB_SCALE)), CELL_PROB_SCALE - 1u);
    uint last = cellLightRead[base].x;
    for (uint v = 0u; v < CELL_READ_VECS; ++v) {
        uvec4 w = cellLightRead[base + v];
        for (uint i = 0u; i < 4u; ++i) {
            uint e = w[i];
            uint id = e & CELL_ID_MASK;
            if (id == 0u) {
                light = (last & CELL_ID_MASK) - 1u;
                prob = float(last >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
                return;
            }
            last = e;
            uint pq = e >> CELL_PROB_SHIFT;
            if (target < pq) {
                light = id - 1u;
                prob = float(pq) * (1.0 / float(CELL_PROB_SCALE));
                return;
            }
            target -= pq;
        }
    }
    light = (last & CELL_ID_MASK) - 1u;
    prob = float(last >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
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

void countCellSample(uint cell) {
    if (cell == WORLD_GRID_NONE) return;
    uint count = electedKeyCount(cell);
    if (count != 0u) atomicAdd(stageSamples[cell], count);
}

void stageIrradiance(uint cell, vec3 e) {
    if (cell == WORLD_GRID_NONE || !finiteVec3(e) || !(max(max(e.r, e.g), e.b) > 0.0)) return;
    uint base = cell * IRR_WORDS;
    atomicAdd(stageIrrSum[base], e.r);
    atomicAdd(stageIrrSum[base + 1u], e.g);
    atomicAdd(stageIrrSum[base + 2u], e.b);
}

void closeIrradianceSample(uint cell, float y) {
    if (cell != WORLD_GRID_NONE && y > 0.0 && !isinf(y)) atomicAdd(stageIrrSum[cell * IRR_WORDS + 3u], y * y);
}

vec4 cellIrradiance(uint cell) {
    if (cell == WORLD_GRID_NONE) return vec4(0.0);
    uvec2 w = cellIrrRead[cell];
    return vec4(unpackHalf2x16(w.x), unpackHalf2x16(w.y));
}

bool irradianceKnown(vec4 cached) {
    return cached.a > 0.0;
}

void stageCellSample(uint cell, uint packedId, float deltaE) {
    if (cell == WORLD_GRID_NONE || packedId == 0u || !(deltaE > 0.0) || isinf(deltaE)) return;
    atomicAdd(stageDirectSum[cell], deltaE);
    uint base = cell * CELL_STAGE_LIGHTS;
    for (uint i = 0u; i < CELL_STAGE_LIGHTS; ++i) {
        uint cur = stageLightIds[base + i];
        if (cur == 0u) cur = atomicCompSwap(stageLightIds[base + i], 0u, packedId);
        if (cur == 0u || cur == packedId) {
            atomicAdd(stageLightSum[base + i], deltaE);
            return;
        }
    }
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

float cellEdge(uint cell) {
    return exp2(float(uint(worldGridKeys[cell] >> 4) & MAX_CELL_LEVEL)) / CELL_UNITS_PER_BLOCK;
}

float cellFaceCos(uint cell, vec3 dir) {
    uint face = uint((worldGridKeys[cell] >> 1) & 7ul);
    float c = dir[min(face >> 1u, 2u)];
    return max((face & 1u) != 0u ? -c : c, 0.0);
}

void touchCell(uint slot) {
    uint w = slot >> 5u;
    uint bit = 1u << (slot & 31u);
    if ((worldGridVisited[w] & bit) == 0u) atomicOr(worldGridVisited[w], bit);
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
            touchCell(slot);
            return slot;
        }
    }
    return WORLD_GRID_NONE;
}

float cellUnitsAt(vec3 behind, vec3 eye, float pixelSpread) {
    return distance(behind, eye) * pixelSpread * CELL_SCREEN_PIXELS * CELL_UNITS_PER_BLOCK;
}

float minCellEdgeAt(vec3 pos, vec3 geomN, vec3 eye, float pixelSpread) {
    float units = cellUnitsAt(pos - geomN * (1.0 / 32.0), eye, pixelSpread);
    return max(exp2(float(MIN_CELL_LEVEL)), 0.5 * units) / CELL_UNITS_PER_BLOCK;
}

uint lookupCell(ivec3 section, vec3 pos, vec3 geomN, vec3 eye, float pixelSpread, bool allowInsert, inout uint seed) {
    vec3 a = abs(geomN);
    uint axis = a.x >= a.y && a.x >= a.z ? 0u : (a.y >= a.z ? 1u : 2u);
    uint face = axis * 2u + (geomN[axis] < 0.0 ? 1u : 0u);
    vec3 behind = pos - geomN * (1.0 / 32.0);
    float cellUnits = cellUnitsAt(behind, eye, pixelSpread);
    uint level = min(uint(floor(log2(max(cellUnits, exp2(float(MIN_CELL_LEVEL)))) + nextFloat(seed))), MAX_CELL_LEVEL);

    vec3 t, b;
    orthonormalBasis(geomN, t, b);
    vec2 j = vec2(nextFloat(seed), nextFloat(seed)) - 0.5;
    vec3 jittered = behind + (j.x * t + j.y * b) * (exp2(float(level)) / CELL_UNITS_PER_BLOCK);
    ivec3 c = (section * SECTION_CELL_UNITS + ivec3(floor(jittered * CELL_UNITS_PER_BLOCK))) >> int(level);
    return findCellSlot(packCellKey(c, level, face), allowInsert, true);
}

#endif
