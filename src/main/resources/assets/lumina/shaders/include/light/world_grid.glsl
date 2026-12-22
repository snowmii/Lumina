#ifndef LUMINA_LIGHT_WORLD_GRID_GLSL
#define LUMINA_LIGHT_WORLD_GRID_GLSL

#include "light/cells.glsl"

const uint CELL_LIGHTS = 16u;
const uint CELL_DISCOVER_LIGHTS = 8u;
const uint CELL_LIST_SLOT_NONE = 0xFFFFFFFFu;
const uint CELL_READ_VECS = 4u;
const uint CELL_ID_MASK = 0xFFFFFu;
const uint CELL_GEN_SHIFT = 20u;
const uint CELL_PROB_SHIFT = 20u;
const uint CELL_PROB_SCALE = 4095u;
const float LIST_MAX_N = 1024.0;

layout(std430, set = 0, binding = 23) buffer WorldGrid {
    uint64_t worldGridKeys[CELLS];
    uint worldGridVisited[CELL_BITSET_WORDS];
    uint worldGridOccupied[CELL_BITSET_WORDS];
    uint worldGridDirty[CELL_BITSET_WORDS];
    uint worldGridLastHit[CELLS];

    uvec4 cellLightRead[CELLS * CELL_READ_VECS];
    vec2 cellListMeta[CELLS];

    uint cellLightIds[CELLS * CELL_LIGHTS];
    float cellLightWeight[CELLS * CELL_LIGHTS];
    float cellLightInertia[CELLS * CELL_LIGHTS];
    vec2 cellUnlisted[CELLS];

    float stageListedSum[CELLS * CELL_LIGHTS];
    uint stageListedTries[CELLS * CELL_LIGHTS];
    uint stageDiscoverIds[CELLS * CELL_DISCOVER_LIGHTS];
    float stageDiscoverSum[CELLS * CELL_DISCOVER_LIGHTS];
    uint stageDiscoverCount[CELLS * CELL_DISCOVER_LIGHTS];
    float stageUnlistedSum[CELLS];
    uint stageUnlistedTries[CELLS];
    uint stageListSamples[CELLS];
};

bool listKnown(uint cell) {
    return cell != CELL_NONE && cellListMeta[cell].y > 0.0;
}

float cellListShare(uint cell) {
    return cell != CELL_NONE ? cellListMeta[cell].x : 0.0;
}

float cellListPdf(uint cell, uint light, out uint slot) {
    slot = CELL_LIST_SLOT_NONE;
    if (cell == CELL_NONE) return 0.0;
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
    if (cell == CELL_NONE) return;
    uint count = electedKeyCount(cell);
    if (count > 0u) {
        atomicAdd(stageListSamples[cell], count);
        markCellDirty(cell);
    }
}

void stageListedLightTry(uint cell, uint slot) {
    if (cell == CELL_NONE || slot >= CELL_LIGHTS) return;
    atomicAdd(stageListedTries[cell * CELL_LIGHTS + slot], 1u);
    markCellDirty(cell);
}

void stageListedLightHit(uint cell, uint slot, float y) {
    if (cell == CELL_NONE || slot >= CELL_LIGHTS || !(y > 0.0) || isinf(y)) return;
    atomicAdd(stageListedSum[cell * CELL_LIGHTS + slot], y);
    markCellDirty(cell);
}

void stageDiscoverLight(uint cell, uint packedId, float y) {
    if (cell == CELL_NONE || packedId == 0u || !(y > 0.0) || isinf(y)) return;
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
    if (cell == CELL_NONE) return;
    atomicAdd(stageUnlistedTries[cell], 1u);
    markCellDirty(cell);
}

void stageUnlistedHit(uint cell, float y) {
    if (cell == CELL_NONE || !(y > 0.0) || isinf(y)) return;
    atomicAdd(stageUnlistedSum[cell], y);
    markCellDirty(cell);
}

float listExploreFloor() {
    return globalDiscoveryFloor();
}

float listMaxInertia() {
    return 1.0 / listExploreFloor();
}

#define CELL_KEYS worldGridKeys
#define CELL_VISITED worldGridVisited
#define CELL_OCCUPIED worldGridOccupied
#define CELL_LAST_HIT worldGridLastHit
#define CELL_TOUCH touchCell
#define CELL_FIND findCellSlot
#define CELL_AGE_BUCKET ageCellBucket
#include "light/cell_table.glsl"

uint findCellAt(ivec3 section, vec3 at, uint face, vec3 eye, float pixelSpread, bool insert, out uint cellLevel) {
    return findCellSlot(cellKeyAt(section, at, face, eye, pixelSpread, cellLevel), insert, true);
}

void stageShadowHit(uint cell, bool listed, uint slot, uint packedLight, bool trainsUnlisted, float listY, float taughtY) {
    if (listed) {
        stageListedLightHit(cell, slot, listY);
        return;
    }
    stageDiscoverLight(cell, packedLight, listY);
    if (trainsUnlisted) stageUnlistedHit(cell, taughtY * (1.0 - cellListShare(cell)));
}

uint lookupCell(
    ivec3 section, vec3 pos, vec3 geomN, vec3 eye, float pixelSpread, bool train, bool jitter,
    inout uint seed, out uint exactCell, out uint cellLevel
) {
    uint face = cellFace(geomN);
    vec3 at = cellAnchor(pos, geomN);
    exactCell = findCellAt(section, at, face, eye, pixelSpread, train, cellLevel);
    if (exactCell != CELL_NONE || train || !jitter || debugView() == DEBUG_VIEW_WORLD_GRID) {
        return exactCell;
    }
    uint axis = face >> 1u;
    float edge = cellEdgeForLevel(cellLevel);
    vec3 jittered = at;
    jittered[axis == 0u ? 1u : 0u] += (nextFloat(seed) - 0.5) * edge;
    jittered[axis == 2u ? 1u : 2u] += (nextFloat(seed) - 0.5) * edge;
    uint neighbourLevel;
    uint neighbour = findCellAt(section, jittered, face, eye, pixelSpread, false, neighbourLevel);
    if (neighbour == CELL_NONE) return CELL_NONE;
    cellLevel = neighbourLevel;
    return neighbour;
}

#endif
