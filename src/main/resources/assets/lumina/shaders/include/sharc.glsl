#ifndef LUMINA_SHARC_GLSL
#define LUMINA_SHARC_GLSL
#extension GL_KHR_memory_scope_semantics : require

layout(std430, set = 0, binding = 26) buffer SharcStorage { uint sharc[]; };
layout(std430, set = 0, binding = 26) buffer SharcFloatStorage { float sharcFloat[]; };

const uint SHARC_CAPACITY = 1u << 18u;
const uint SHARC_NEW_ENTRY = SHARC_CAPACITY;
const uint SHARC_ALL_CHANGED = 0xFFFFFFFFu;
const uint SHARC_HEADER_WORDS = 16384u;
const float SHARC_TILE_PIXELS = 8.0;
const uint SHARC_SECTION_LEVEL = 4u;
const uint SHARC_PROBES = 8u;
const uint SHARC_NONE = 0xFFFFFFFFu;
const float SHARC_MIN_SAMPLES = 64.0;
const float SHARC_MAX_HISTORY_SAMPLES = 1024.0;
const float SHARC_MAX_SAMPLE_RADIANCE = 16.0;
const int SHARC_CHANGE_REACH = 15;
const uint SHARC_CELL_WORDS = 16u;
const uint SHARC_TRUSTED = 0x80000000u;
const uint SHARC_OCCUPIED_KEY = 0x80000000u;
const uint SHARC_PENDING_KEY = 0x40000000u;
const uint SHARC_TOUCHED = 0x80000000u;
const uint SHARC_EVICT = 0x40000000u;
const uint SHARC_IDLE_MASK = 0x3FFF0000u;
const uint SHARC_IDLE_MAX = SHARC_IDLE_MASK >> 16u;
const uint SHARC_TOUCH_IDLE = 8u;

uint sharcCell(uint entry) { return SHARC_HEADER_WORDS + (entry << 4u); }

uvec2 sharcKey(vec3 position, vec3 geometricNormal, ivec3 section, uint level) {
    vec3 a = abs(geometricNormal);
    uint axis = a.x >= a.y && a.x >= a.z ? 0u : (a.y >= a.z ? 1u : 2u);
    uint face = axis * 2u + (geometricNormal[axis] > 0.0 ? 1u : 0u);
    ivec3 cell = (section * 16 + ivec3(floor(position + geometricNormal * 0.01))) >> int(level);
    return uvec2((uint(cell.x) & 0x3FFFFFu) | (face << 22u) | (level << 25u) | SHARC_OCCUPIED_KEY,
        (uint(cell.z) & 0x3FFFFFu) | ((uint(cell.y) & 0x3FFu) << 22u));
}

void sharcMarkLeastRecent(uint hash) {
    uint victim = SHARC_NONE;
    uint oldest = 0u;
    for (uint probe = 0u; probe < SHARC_PROBES; ++probe) {
        uint entry = (hash + probe) & (SHARC_CAPACITY - 1u);
        uint b = sharcCell(entry);
        if (sharc[b] == 0u) return;
        uint idle = sharc[b + 2u] & SHARC_IDLE_MASK;
        if (victim == SHARC_NONE || idle > oldest) {
            victim = entry;
            oldest = idle;
        }
    }
    atomicOr(sharc[sharcCell(victim) + 2u], SHARC_EVICT);
}

uint sharcFind(uvec2 key, bool insert) {
    uint hash = luminaPcgHash(key.x ^ luminaPcgHash(key.y));
    uint vacant = SHARC_NONE;
    for (uint probe = 0u; probe < SHARC_PROBES; ++probe) {
        uint entry = (hash + probe) & (SHARC_CAPACITY - 1u);
        uint b = sharcCell(entry);
        uint k0 = sharc[b];
        if (k0 == key.x && sharc[b + 1u] == key.y) return entry;
        if (k0 == 0u && vacant == SHARC_NONE) vacant = entry;
    }
    if (!insert) return SHARC_NONE;
    if (vacant == SHARC_NONE) {
        sharcMarkLeastRecent(hash);
        return SHARC_NONE;
    }
    uint b = sharcCell(vacant);
    // Resolve publishes k0 after the compute barrier; concurrent lookups never observe a half-written key.
    uint pending = (key.x & ~SHARC_OCCUPIED_KEY) | SHARC_PENDING_KEY;
    if (atomicCompSwap(sharc[b + 2u], 0u, pending) != 0u) return SHARC_NONE;
    sharc[b + 1u] = key.y;
    return vacant | SHARC_NEW_ENTRY;
}

bool sharcWarm(uint entry) {
    if (entry >= SHARC_CAPACITY) return false;
    uint b = sharcCell(entry);
    uint meta = sharc[b + 2u];
    if ((meta & SHARC_TRUSTED) == 0u) return false;
    if ((meta & SHARC_IDLE_MASK) >= (SHARC_TOUCH_IDLE << 16u)) {
        uint frameCount = sharc[b + 6u];
        if ((frameCount & SHARC_TOUCHED) == 0u) atomicOr(sharc[b + 6u], SHARC_TOUCHED);
    }
    return true;
}

vec3 sharcRadiance(uint entry) {
    uint b = sharcCell(entry);
    return vec3(sharcFloat[b + 3u], sharcFloat[b + 4u], sharcFloat[b + 5u]);
}

void sharcAddSample(uint entry, vec3 radiance) {
    entry &= ~SHARC_NEW_ENTRY;
    if (entry >= SHARC_CAPACITY) return;
    if (any(isnan(radiance)) || any(isinf(radiance))) return;
    uint b = sharcCell(entry);
    atomicAdd(sharc[b + 6u], 1u);
    vec3 safeRadiance = max(radiance, vec3(0.0));
    if (safeRadiance == vec3(0.0)) return;
    float radianceLuminance = luminaLuminance(safeRadiance);
    if (radianceLuminance > SHARC_MAX_SAMPLE_RADIANCE) {
        safeRadiance *= SHARC_MAX_SAMPLE_RADIANCE / radianceLuminance;
    }
    atomicAdd(sharcFloat[b + 8u], safeRadiance.r);
    atomicAdd(sharcFloat[b + 9u], safeRadiance.g);
    atomicAdd(sharcFloat[b + 10u], safeRadiance.b);
}

#endif
