#ifndef LUMINA_SHARC_GLSL
#define LUMINA_SHARC_GLSL
#extension GL_KHR_memory_scope_semantics : require

layout(std430, set = 0, binding = 26) buffer SharcStorage { uint sharc[]; };
layout(std430, set = 0, binding = 26) buffer SharcFloatStorage { float sharcFloat[]; };

const uint SHARC_CAPACITY = 1u << 18u;
const uint SHARC_NEW_ENTRY = SHARC_CAPACITY;
const uint SHARC_MAX_CHANGED = 15u;
const uint SHARC_PROBES = 8u;
const uint SHARC_NONE = 0xFFFFFFFFu;
const float SHARC_MIN_SAMPLES = 32.0;
const float SHARC_MIN_DARK_SAMPLES = 4096.0;
const float SHARC_EDIT_KEEP_SAMPLES = 4.0;
const uint SHARC_HISTORY_FRAMES = 256u;
const int SHARC_CHANGE_REACH = 15;
const float SHARC_MAX_SAMPLE_RADIANCE = 64.0;
const uint SHARC_CELL_WORDS = 16u;
const uint SHARC_TRUSTED = 0x80000000u;
const uint SHARC_OCCUPIED_KEY = 0x80000000u;
const uint SHARC_PENDING_KEY = 0x40000000u;
const uint SHARC_TOUCHED = 0x80000000u;
const uint SHARC_IDLE_MASK = 0x7FFF0000u;
const uint SHARC_TOUCH_IDLE = 8u;
const float SHARC_MAX_RELATIVE_VARIANCE = 0.0625;
const float SHARC_QUERY_FOOTPRINT_SCALE = 0.35;

uint sharcCell(uint entry) { return 64u + (entry << 4u); }

uint sharcLevel(float cameraDistance) { return uint(clamp(floor(log2(max(cameraDistance, 1.0) / 16.0)), 0.0, 3.0)); }

uvec2 sharcKey(vec3 position, vec3 geometricNormal, ivec3 section, float cameraDistance) {
    vec3 a = abs(geometricNormal);
    uint axis = a.x >= a.y && a.x >= a.z ? 0u : (a.y >= a.z ? 1u : 2u);
    uint face = axis * 2u + (geometricNormal[axis] > 0.0 ? 1u : 0u);
    uint level = sharcLevel(cameraDistance);
    ivec3 cell = (section * 16 + ivec3(floor(position + geometricNormal * 0.01))) >> int(level);
    return uvec2((uint(cell.x) & 0x3FFFFFu) | (face << 22u) | (level << 25u) | SHARC_OCCUPIED_KEY,
        (uint(cell.z) & 0x3FFFFFu) | ((uint(cell.y) & 0x3FFu) << 22u));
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
    if (!insert || vacant == SHARC_NONE) return SHARC_NONE;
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
        uint frameCount = atomicLoad(sharc[b + 6u], gl_ScopeDevice, gl_StorageSemanticsNone, gl_SemanticsRelaxed);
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
    float peak = max(max(safeRadiance.r, safeRadiance.g), safeRadiance.b);
    if (!(peak > 0.0)) return;
    if (peak > SHARC_MAX_SAMPLE_RADIANCE) {
        safeRadiance *= SHARC_MAX_SAMPLE_RADIANCE / peak;
    }
    atomicAdd(sharcFloat[b + 8u], safeRadiance.r);
    atomicAdd(sharcFloat[b + 9u], safeRadiance.g);
    atomicAdd(sharcFloat[b + 10u], safeRadiance.b);
    float radianceLuminance = luminaLuminance(safeRadiance);
    atomicAdd(sharcFloat[b + 7u], radianceLuminance * radianceLuminance);
}

uint sharcTileHash(uvec2 pixel, uint frame) {
    return luminaPcgHash(((pixel.x >> 3u) | ((pixel.y >> 2u) << 16u)) ^ luminaPcgHash(frame ^ 0x5A4Cu));
}

uvec2 sharcPackHalf3(vec3 v) {
    vec3 c = clamp(v, vec3(0.0), vec3(65504.0));
    return uvec2(packHalf2x16(c.xy), packHalf2x16(vec2(c.z, 0.0)));
}

vec3 sharcUnpackHalf3(uvec2 p) {
    return vec3(unpackHalf2x16(p.x), unpackHalf2x16(p.y).x);
}

#endif
