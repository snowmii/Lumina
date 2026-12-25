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
    uvec4 dirtyDispatchArgs;
    uint64_t worldGridKeys[CELLS];
    uint worldGridVisited[CELL_BITSET_WORDS];
    uint worldGridOccupied[CELL_BITSET_WORDS];
    uint worldGridDirty[CELL_BITSET_WORDS];
    uint worldGridLastHit[CELLS];
    uint dirtyCells[CELLS];

    uvec4 cellLightRead[CELLS * CELL_READ_VECS];
    vec2 cellListMeta[CELLS];

    uint cellLightIds[CELLS * CELL_LIGHTS];
    float cellLightSecondMoment[CELLS * CELL_LIGHTS];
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
    uint idx = cell * CELL_LIGHTS + slot;
    uint count = electedKeyCount(idx);
    if (count > 0u) {
        atomicAdd(stageListedTries[idx], count);
        markCellDirty(cell);
    }
}

void stageListedLightHit(uint cell, uint slot, float y) {
    float squared = y * y;
    if (cell == CELL_NONE || slot >= CELL_LIGHTS || !(squared > 0.0) || isinf(squared)) return;
    atomicAdd(stageListedSum[cell * CELL_LIGHTS + slot], squared);
    markCellDirty(cell);
}

void stageDiscoverLight(uint cell, uint packedId, float y) {
    float squared = y * y;
    if (cell == CELL_NONE || packedId == 0u || !(squared > 0.0) || isinf(squared)) return;
    uint base = cell * CELL_DISCOVER_LIGHTS;
    for (uint i = 0u; i < CELL_DISCOVER_LIGHTS; ++i) {
        uint cur = stageDiscoverIds[base + i];
        if (cur == 0u) cur = atomicCompSwap(stageDiscoverIds[base + i], 0u, packedId);
        if (cur == 0u || cur == packedId) {
            atomicAdd(stageDiscoverSum[base + i], squared);
            atomicAdd(stageDiscoverCount[base + i], 1u);
            markCellDirty(cell);
            return;
        }
    }
}

void stageUnlistedTry(uint cell) {
    if (cell == CELL_NONE) return;
    uint count = electedKeyCount(cell);
    if (count > 0u) {
        atomicAdd(stageUnlistedTries[cell], count);
        markCellDirty(cell);
    }
}

void stageUnlistedHit(uint cell, float y) {
    float squared = y * y;
    if (cell == CELL_NONE || !(squared > 0.0) || isinf(squared)) return;
    atomicAdd(stageUnlistedSum[cell], squared);
    markCellDirty(cell);
}

float listExploreFloor() {
    return globalDiscoveryFloor();
}

float listMaxInertia() {
    return 1.0 / (listExploreFloor() * listExploreFloor());
}

void touchCell(uint cell) {
#ifdef LUMINA_SUBGROUP_COALESCE
    if (!subgroupAllEqual(cell) || subgroupElect())
#endif
    {
        uint w = cell >> 5u;
        uint bit = 1u << (cell & 31u);
        if ((worldGridVisited[w] & bit) == 0u) atomicOr(worldGridVisited[w], bit);
    }
}

uint findCellSlot(uint64_t key, bool insert) {
    uint bucket = pcgHash(uint(key) ^ pcgHash(uint(key >> 32))) & (CELL_BUCKETS - 1u);
    uint occWord = bucket >> 1u;
    uint occShift = (bucket & 1u) * CELL_BUCKET_SLOTS;
    uint occMask = (worldGridOccupied[occWord] >> occShift) & 0xFFFFu;
    uint base = bucket * CELL_BUCKET_SLOTS;
    uint unnamed = ~occMask & 0xFFFFu;

    for (uint s = occMask; s != 0u; s &= s - 1u) {
        uint i = uint(findLSB(s));
        uint64_t named = worldGridKeys[base + i];
        if (named == key) return base + i;
        if (named == CELL_EMPTY) unnamed |= 1u << i;
    }
    if (!insert) return CELL_NONE;

    for (uint f = unnamed; f != 0u; f &= f - 1u) {
        uint i = uint(findLSB(f));
        uint slot = base + i;
        uint64_t prev = atomicCompSwap(worldGridKeys[slot], CELL_EMPTY, key);
        if (prev == CELL_EMPTY) atomicOr(worldGridOccupied[occWord], 1u << (occShift + i));
        if (prev == CELL_EMPTY || prev == key) return slot;
    }
    return CELL_NONE;
}

SurfaceTile tileOf(vec3 pos, vec3 geomN, float pixelSpread) {
    return tileAt(sceneData.xyz, cellAnchor(pos, geomN), cellFace(geomN), cameraEye(), pixelSpread);
}

bool cellReady(uint cell) {
    return cell != CELL_NONE && worldGridLastHit[cell] != 0u;
}

uint tileCell(SurfaceTile tile, bool insert) {
    uint own = findCellSlot(tileKey(tile, tile.level), insert);
    if (own != CELL_NONE) touchCell(own);
    if (cellReady(own)) return own;
    uint before = CELL_NONE;
    if (tile.level < MAX_CELL_LEVEL) before = findCellSlot(tileKey(tile, tile.level + 1u), false);
    if (!cellReady(before) && tile.level > MIN_CELL_LEVEL) before = findCellSlot(tileKey(tile, tile.level - 1u), false);
    if (!cellReady(before)) return own;
    touchCell(before);
    return before;
}

void stageShadowHit(uint cell, bool listed, uint slot, uint packedLight, bool trainsUnlisted, float listY, float taughtY) {
    if (listed) {
        stageListedLightHit(cell, slot, listY);
        return;
    }
    stageDiscoverLight(cell, packedLight, listY);
    if (trainsUnlisted) stageUnlistedHit(cell, taughtY * (1.0 - cellListShare(cell)));
}

#endif
