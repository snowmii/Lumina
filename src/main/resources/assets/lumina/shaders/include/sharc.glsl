#ifndef LUMINA_SHARC_GLSL
#define LUMINA_SHARC_GLSL
layout(std430, set = 0, binding = 26) buffer SharcStorage { uint sharc[]; };
layout(std430, set = 0, binding = 26) buffer SharcFloatStorage { float sharcFloat[]; };

const uint SHARC_CAPACITY = 1u << 18u;
const uint SHARC_MAX_CHANGED = 15u;
const uint SHARC_PROBES = 8u;
const uint SHARC_NONE = 0xFFFFFFFFu;
const uint SHARC_MIN_SAMPLES = 16u;
const uint SHARC_HISTORY_FRAMES = 256u;
const int SHARC_CHANGE_REACH = 15;

uint sharcCell(uint entry) { return 64u + entry * 16u; }

uint sharcLevel(float cameraDistance) { return uint(clamp(floor(log2(max(cameraDistance, 1.0) / 16.0)), 0.0, 3.0)); }

uvec2 sharcKey(vec3 position, vec3 geometricNormal, ivec3 section, float cameraDistance) {
    vec3 a = abs(geometricNormal);
    uint axis = a.x >= a.y && a.x >= a.z ? 0u : (a.y >= a.z ? 1u : 2u);
    uint face = axis * 2u + (geometricNormal[axis] > 0.0 ? 1u : 0u);
    uint level = sharcLevel(cameraDistance);
    ivec3 cell = (section * 16 + ivec3(floor(position + geometricNormal * 0.01))) >> int(level);
    return uvec2((uint(cell.x) & 0x3FFFFFu) | (face << 22u) | (level << 25u) | 0x80000000u,
        (uint(cell.z) & 0x3FFFFFu) | ((uint(cell.y) & 0x3FFu) << 22u));
}

uint sharcFind(uvec2 key, bool insert) {
    uint hash = luminaPcgHash(key.x ^ luminaPcgHash(key.y));
    uint vacant = SHARC_NONE;
    for (uint probe = 0u; probe < SHARC_PROBES; ++probe) {
        uint entry = (hash + probe) & (SHARC_CAPACITY - 1u);
        uint k0 = sharc[sharcCell(entry)];
        if (k0 == key.x && sharc[sharcCell(entry) + 1u] == key.y) return entry;
        if (k0 == 0u && vacant == SHARC_NONE) vacant = entry;
    }
    if (!insert || vacant == SHARC_NONE) return SHARC_NONE;
    if (atomicCompSwap(sharc[sharcCell(vacant)], 0u, key.x) != 0u) return SHARC_NONE;
    sharc[sharcCell(vacant) + 1u] = key.y;
    return vacant;
}

bool sharcWarm(uint entry) {
    if (entry == SHARC_NONE) return false;
    uint meta = sharc[sharcCell(entry) + 9u];
    if ((meta & 0xFFFFu) < SHARC_MIN_SAMPLES) return false;
    if (meta > 0xFFFFu) sharc[sharcCell(entry) + 9u] = meta & 0xFFFFu;
    return true;
}

vec3 sharcRatio(uint entry) {
    uint b = sharcCell(entry);
    vec3 r = vec3(sharcFloat[b + 10u], sharcFloat[b + 11u], sharcFloat[b + 12u]);
    vec3 t = vec3(sharcFloat[b + 13u], sharcFloat[b + 14u], sharcFloat[b + 15u]);
    return r / max(t, vec3(1e-6));
}

void sharcAddThroughput(uint entry, vec3 throughput) {
    uint b = sharcCell(entry);
    atomicAdd(sharcFloat[b + 5u], throughput.r);
    atomicAdd(sharcFloat[b + 6u], throughput.g);
    atomicAdd(sharcFloat[b + 7u], throughput.b);
    atomicAdd(sharc[b + 8u], 1u);
}

void sharcAddRadiance(uint entry, vec3 radiance) {
    if (entry >= SHARC_CAPACITY || !(max(max(radiance.r, radiance.g), radiance.b) > 0.0) || any(isinf(radiance))) return;
    uint b = sharcCell(entry);
    atomicAdd(sharcFloat[b + 2u], radiance.r);
    atomicAdd(sharcFloat[b + 3u], radiance.g);
    atomicAdd(sharcFloat[b + 4u], radiance.b);
}

bool sharcTrains(uvec2 pixel, uint frame) {
    return (luminaPcgHash(((pixel.x >> 3u) | ((pixel.y >> 2u) << 16u)) ^ luminaPcgHash(frame ^ 0x5A4Cu)) & 15u) == 0u;
}

#endif
