#ifndef LUMINA_LIGHT_CELLS_GLSL
#define LUMINA_LIGHT_CELLS_GLSL
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
#extension GL_EXT_shader_atomic_int64 : require
#extension GL_EXT_shader_atomic_float : require

#include "core/math.glsl"
#include "core/settings.glsl"

const uint CELL_BUCKETS = 8192u;
const uint CELL_BUCKET_SLOTS = 8u;
const uint CELL_BUCKET_MASK = (1u << CELL_BUCKET_SLOTS) - 1u;
const uint CELL_BUCKETS_PER_WORD_SHIFT = 2u;
const uint CELL_BUCKETS_PER_WORD_MASK = (1u << CELL_BUCKETS_PER_WORD_SHIFT) - 1u;
const uint CELLS = CELL_BUCKETS * CELL_BUCKET_SLOTS;
const uint CELL_BITSET_WORDS = CELLS / 32u;
const uint CELL_NONE = 0xFFFFFFFFu;
const uint64_t CELL_EMPTY = 0ul;

const uint MAX_CELL_LEVEL = 31u;
const uint MIN_CELL_LEVEL = 1u;
const float CELL_SCREEN_PIXELS = 32.0;
const float CELL_UNITS_PER_BLOCK = 4.0;
const int SECTION_CELL_UNITS = 16 * int(CELL_UNITS_PER_BLOCK);

bool cellTrainSlot(uint seed) {
    return (pcgHash(seed) & uint(lightParams.y)) == 0u;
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

struct SurfaceTile { ivec3 units; uint face, level; };

SurfaceTile tileAt(ivec3 section, vec3 at, uint face, vec3 eye, float pixelSpread) {
    ivec3 units = section * SECTION_CELL_UNITS + ivec3(floor(at * CELL_UNITS_PER_BLOCK));
    return SurfaceTile(units, face, leafLevelAt(section, units, face, at, eye, pixelSpread));
}

uint64_t tileKey(SurfaceTile tile, uint level) {
    return packCellKey(cellCoord(tile.units, level, tile.face), level, tile.face);
}

#endif
