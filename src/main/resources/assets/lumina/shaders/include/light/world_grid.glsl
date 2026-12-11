#ifndef LUMINA_LIGHT_WORLD_GRID_GLSL
#define LUMINA_LIGHT_WORLD_GRID_GLSL
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
#extension GL_EXT_shader_atomic_int64 : require
#extension GL_EXT_shader_atomic_float : require

#include "core/math.glsl"

const uint WORLD_GRID_BUCKETS = 4096u;
const uint WORLD_GRID_BUCKET_SLOTS = 16u;
const uint WORLD_GRID_CELLS = WORLD_GRID_BUCKETS * WORLD_GRID_BUCKET_SLOTS;
const uint WORLD_GRID_NONE = 0xFFFFFFFFu;
const uint64_t WORLD_GRID_EMPTY = 0ul;

const int CELL_QUARTERS_PER_BLOCK = 4;
const int SECTION_BLOCKS = 16;
const float CELL_SCREEN_PIXELS = 128.0;
const float HALF_MODEL_PIXEL = 1.0 / 32.0;

const uint KEY_XZ_BITS = 22u;
const uint KEY_Y_BITS = 11u;
const uint KEY_LEVEL_BITS = 5u;
const uint KEY_FACE_BITS = 3u;
const uint MAX_CELL_LEVEL = (1u << KEY_LEVEL_BITS) - 1u;

const uint WORLD_GRID_VISITED_WORDS = WORLD_GRID_CELLS / 32u;
const uint CELL_LIGHTS = 16u;
const uint CELL_STAGE_LIGHTS = 24u;
const uint CELL_READ_VECS = 4u;
const uint CELL_ID_MASK = 0xFFFFFu;
const uint CELL_GEN_SHIFT = 20u;
const uint CELL_PROB_SHIFT = 20u;
const uint CELL_PROB_SCALE = 4095u;
const uint CELL_TRAIN_MASK = 7u;

layout(std430, set = 0, binding = 23) buffer WorldGrid {
    uint64_t worldGridKeys[WORLD_GRID_CELLS];
    uint worldGridVisited[WORLD_GRID_VISITED_WORDS];
    uint worldGridOccupied[WORLD_GRID_VISITED_WORDS];
    uvec4 cellLightRead[WORLD_GRID_CELLS * CELL_READ_VECS];
    float cellShare[WORLD_GRID_CELLS];
    uint stageLightIds[WORLD_GRID_CELLS * CELL_STAGE_LIGHTS];
    float stageLightSum[WORLD_GRID_CELLS * CELL_STAGE_LIGHTS];
    uint stageVisits[WORLD_GRID_CELLS];
    float stageTotalSum[WORLD_GRID_CELLS];
    uint worldGridLastHit[WORLD_GRID_CELLS];
    float cellHistSum[WORLD_GRID_CELLS * CELL_LIGHTS];
    float cellHistTotalSum[WORLD_GRID_CELLS];
    float cellHistW[WORLD_GRID_CELLS];
    float cellHistN[WORLD_GRID_CELLS];
};

struct CellLookup {
    uint readCell;
    uint writeCell;
};

bool cellHasList(uint cell) {
    return cell != WORLD_GRID_NONE && cellShare[cell] > 0.0;
}

bool cellTrainSlot(uint seed) {
    return (pcgHash(seed) & CELL_TRAIN_MASK) == 0u;
}

float cellListPdf(uint cell, uint light) {
    if (cell == WORLD_GRID_NONE) return 0.0;
    uint target = light + 1u;
    uint base = cell * CELL_READ_VECS;
    for (uint v = 0u; v < CELL_READ_VECS; ++v) {
        uvec4 word = cellLightRead[base + v];
        for (uint i = 0u; i < 4u; ++i) {
            uint entry = word[i];
            uint id = entry & CELL_ID_MASK;
            if (id == 0u) return 0.0;
            if (id == target) return float(entry >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
        }
    }
    return 0.0;
}

void cellListPick(uint cell, float u, out uint light, out float prob) {
    uint base = cell * CELL_READ_VECS;
    uint target = min(uint(clamp(u, 0.0, 1.0) * float(CELL_PROB_SCALE)), CELL_PROB_SCALE - 1u);
    uint lastEntry = cellLightRead[base].x;
    for (uint v = 0u; v < CELL_READ_VECS; ++v) {
        uvec4 word = cellLightRead[base + v];
        for (uint i = 0u; i < 4u; ++i) {
            uint entry = word[i];
            uint id = entry & CELL_ID_MASK;
            if (id == 0u) {
                light = (lastEntry & CELL_ID_MASK) - 1u;
                prob = float(lastEntry >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
                return;
            }
            lastEntry = entry;
            uint probQ = entry >> CELL_PROB_SHIFT;
            if (target < probQ) {
                light = id - 1u;
                prob = float(probQ) * (1.0 / float(CELL_PROB_SCALE));
                return;
            }
            target -= probQ;
        }
    }
    light = (lastEntry & CELL_ID_MASK) - 1u;
    prob = float(lastEntry >> CELL_PROB_SHIFT) * (1.0 / float(CELL_PROB_SCALE));
}

void recordCellVisit(uint cell, bool trainSlot) {
    if (cell == WORLD_GRID_NONE || !trainSlot) return;
#ifdef LUMINA_SUBGROUP_COALESCE
    for (;;) {
        uint leaderCell = subgroupBroadcastFirst(cell);
        if (leaderCell == cell) {
            uint count = subgroupBallotBitCount(subgroupBallot(true));
            if (subgroupElect()) atomicAdd(stageVisits[leaderCell], count);
            return;
        }
    }
#else
    atomicAdd(stageVisits[cell], 1u);
#endif
}

void stageCellSample(uint cell, uint packedId, float deltaE, bool trainSlot) {
    if (!trainSlot || cell == WORLD_GRID_NONE || !(deltaE > 0.0) || isnan(deltaE) || isinf(deltaE)) return;
    float weighted = min(deltaE, 1.0e12);
    atomicAdd(stageTotalSum[cell], weighted);
    if (packedId == 0u) return;
    uint base = cell * CELL_STAGE_LIGHTS;
    for (uint i = 0u; i < CELL_STAGE_LIGHTS; ++i) {
        uint current = stageLightIds[base + i];
        if (current == 0u) current = atomicCompSwap(stageLightIds[base + i], 0u, packedId);
        if (current == 0u || current == packedId) {
            atomicAdd(stageLightSum[base + i], weighted);
            return;
        }
    }
}

uint64_t keyField(int value, uint bits) {
    return uint64_t(uint(value) & ((1u << bits) - 1u));
}

uint64_t packCellKey(ivec3 cell, uint level, uint face) {
    uint64_t key = keyField(cell.x, KEY_XZ_BITS);
    key = (key << KEY_XZ_BITS) | keyField(cell.z, KEY_XZ_BITS);
    key = (key << KEY_Y_BITS) | keyField(cell.y, KEY_Y_BITS);
    key = (key << KEY_LEVEL_BITS) | uint64_t(level);
    key = (key << KEY_FACE_BITS) | uint64_t(face);
    return (key << 1) | 1ul;
}

void unpackCellKey(uint64_t key, out ivec3 cell, out uint level, out uint face) {
    face = uint((key >> 1) & ((1ul << KEY_FACE_BITS) - 1ul));
    level = uint((key >> 4) & ((1ul << KEY_LEVEL_BITS) - 1ul));
    cell.y = bitfieldExtract(int(key >> 9), 0, int(KEY_Y_BITS));
    cell.z = bitfieldExtract(int(key >> 20), 0, int(KEY_XZ_BITS));
    cell.x = bitfieldExtract(int(key >> 42), 0, int(KEY_XZ_BITS));
}

float cellFaceCos(uint cell, vec3 dir) {
    uint face = uint((worldGridKeys[cell] >> 1) & 7ul);
    uint axis = min(face >> 1u, 2u);
    return abs(dir[axis]);
}

uint cellFace(vec3 normal) {
    vec3 a = abs(normal);
    uint axis = a.x >= a.y && a.x >= a.z ? 0u : (a.y >= a.z ? 1u : 2u);
    return axis * 2u + (normal[axis] < 0.0 ? 1u : 0u);
}

uint cellLevel(float cameraDistance, float pixelSpread, inout uint seed) {
    float quarters = cameraDistance * pixelSpread * CELL_SCREEN_PIXELS * float(CELL_QUARTERS_PER_BLOCK);
    return min(uint(floor(log2(max(quarters, 1.0)) + nextFloat(seed))), MAX_CELL_LEVEL);
}

float cellEdgeBlocks(uint level) {
    return exp2(float(level)) / float(CELL_QUARTERS_PER_BLOCK);
}

ivec3 sectionQuarters(ivec3 section) {
    return section * (SECTION_BLOCKS * CELL_QUARTERS_PER_BLOCK);
}

ivec3 cellAt(ivec3 section, vec3 position, uint level) {
    return (sectionQuarters(section) + ivec3(floor(position * float(CELL_QUARTERS_PER_BLOCK)))) >> int(level);
}

uint cellBucketIndex(uint64_t key) {
    uint hash = pcgHash(uint(key) ^ pcgHash(uint(key >> 32)));
    return hash & (WORLD_GRID_BUCKETS - 1u);
}

void touchCell(uint slot) {
    uint word = slot >> 5u;
    uint bit = 1u << (slot & 31u);
    if ((worldGridVisited[word] & bit) == 0u) atomicOr(worldGridVisited[word], bit);
}

uint findCellReadOnly(uint64_t key) {
    uint bucket = cellBucketIndex(key);
    uint occMask = (worldGridOccupied[bucket >> 1u] >> ((bucket & 1u) * 16u)) & 0xFFFFu;
    uint base = bucket * WORLD_GRID_BUCKET_SLOTS;
    while (occMask != 0u) {
        uint i = uint(findLSB(occMask));
        occMask &= occMask - 1u;
        if (worldGridKeys[base + i] == key) return base + i;
    }
    return WORLD_GRID_NONE;
}

uint findCell(uint64_t key) {
    uint slot = findCellReadOnly(key);
    if (slot != WORLD_GRID_NONE) touchCell(slot);
    return slot;
}

uint findOrInsertCell(uint64_t key) {
    uint bucket = cellBucketIndex(key);
    uint occWord = bucket >> 1u;
    uint occShift = (bucket & 1u) * 16u;
    uint occMask = (worldGridOccupied[occWord] >> occShift) & 0xFFFFu;
    uint base = bucket * WORLD_GRID_BUCKET_SLOTS;
    uint scan = occMask;
    while (scan != 0u) {
        uint i = uint(findLSB(scan));
        scan &= scan - 1u;
        if (worldGridKeys[base + i] == key) {
            touchCell(base + i);
            return base + i;
        }
    }
    uint freeMask = (~occMask) & 0xFFFFu;
    while (freeMask != 0u) {
        uint i = uint(findLSB(freeMask));
        freeMask &= freeMask - 1u;
        uint64_t previous = atomicCompSwap(worldGridKeys[base + i], WORLD_GRID_EMPTY, key);
        if (previous == WORLD_GRID_EMPTY) {
            atomicOr(worldGridOccupied[occWord], 1u << (occShift + i));
            touchCell(base + i);
            return base + i;
        }
        if (previous == key) {
            touchCell(base + i);
            return base + i;
        }
    }
    return WORLD_GRID_NONE;
}

vec3 pointBehindFace(vec3 position, vec3 geometricNormal) {
    return position - geometricNormal * HALF_MODEL_PIXEL;
}

CellLookup lookupCell(
    ivec3 section, vec3 position, vec3 geometricNormal, vec3 eye, float pixelSpread,
    bool allowInsert, inout uint seed
) {
    uint face = cellFace(geometricNormal);
    vec3 behindFace = pointBehindFace(position, geometricNormal);
    uint level = cellLevel(distance(behindFace, eye), pixelSpread, seed);

    vec3 tangent, bitangent;
    orthonormalBasis(geometricNormal, tangent, bitangent);
    vec2 jitter = vec2(nextFloat(seed), nextFloat(seed)) - 0.5;
    vec3 jittered = behindFace + (jitter.x * tangent + jitter.y * bitangent) * cellEdgeBlocks(level);
    uint64_t ownKey = packCellKey(cellAt(section, jittered, level), level, face);
    uint own = allowInsert ? findOrInsertCell(ownKey) : findCell(ownKey);
    if (cellHasList(own) || level == MAX_CELL_LEVEL) return CellLookup(own, own);

    uint coarser = level + 1u;
    uint coarse = findCell(packCellKey(cellAt(section, behindFace, coarser), coarser, face));
    uint readCell = cellHasList(coarse) ? coarse : own;
    uint writeCell = own != WORLD_GRID_NONE ? own : coarse;
    return CellLookup(readCell, writeCell);
}

#endif
