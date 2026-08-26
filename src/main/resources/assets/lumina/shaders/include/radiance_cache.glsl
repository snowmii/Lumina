#ifndef LUMINA_RADIANCE_CACHE_GLSL
#define LUMINA_RADIANCE_CACHE_GLSL

#define LUMINA_CACHE_CAPACITY 65536u
#define LUMINA_CACHE_CELL_SIZE 0.125
#define LUMINA_CACHE_PROBES 4u

// std430 stride: 64 bytes. Keep HardwareRadianceCache.ENTRY_BYTES equal to this.
struct LuminaRadianceEntry {
    ivec4 key;
    vec4 positionAge;
    vec4 normalConfidence;
    vec4 outgoingRadiance;
};

layout(std430, set = 0, binding = 10) readonly buffer LuminaRadianceCacheRead {
    LuminaRadianceEntry luminaCacheRead[];
};
layout(std430, set = 0, binding = 11) buffer LuminaRadianceCacheWrite {
    LuminaRadianceEntry luminaCacheWrite[];
};

ivec3 luminaCacheCell(vec3 worldPosition) {
    return ivec3(floor(worldPosition / LUMINA_CACHE_CELL_SIZE));
}

uint luminaCacheHash(ivec3 cell) {
    return (uint(cell.x) * 73856093u ^ uint(cell.y) * 19349663u ^ uint(cell.z) * 83492791u)
        % LUMINA_CACHE_CAPACITY;
}

void luminaCacheStore(
    vec3 worldPosition,
    vec3 geometricNormal,
    vec3 radiance,
    float currentFrame,
    float blasRevision,
    float maxAgeFrames
) {
    if (blasRevision <= 0.0 || dot(geometricNormal, geometricNormal) < 1.0e-8 ||
        any(isnan(radiance)) || any(isinf(radiance))) {
        return;
    }
    bool hasRadiance = dot(radiance, radiance) >= 1.0e-12;
    ivec3 cell = luminaCacheCell(worldPosition);
    vec3 normal = normalize(geometricNormal);
    uint base = luminaCacheHash(cell);
    uint oldestSlot = LUMINA_CACHE_CAPACITY;
    float oldestVisibleFrame = currentFrame;
    for (uint probe = 0u; probe < LUMINA_CACHE_PROBES; ++probe) {
        uint slot = (base + probe) % LUMINA_CACHE_CAPACITY;
        LuminaRadianceEntry previous = luminaCacheWrite[slot];
        ivec4 key = previous.key;
        bool sameCell = key.w != 0 && key.xyz == cell;
        bool alive = sameCell && previous.normalConfidence.w == blasRevision &&
            previous.positionAge.w + 2.0 < maxAgeFrames;
        bool replace = sameCell || (key.w == 1 && previous.positionAge.w >= maxAgeFrames);

        if (replace) {
            if (key.w == 2 || atomicCompSwap(luminaCacheWrite[slot].key.w, 1, 2) != 1) continue;
            if (!alive && !hasRadiance) {
                atomicExchange(luminaCacheWrite[slot].key.w, 0);
                return;
            }
            luminaCacheWrite[slot].key.xyz = cell;
            luminaCacheWrite[slot].positionAge = vec4(
                alive ? mix(previous.positionAge.xyz, worldPosition, 0.2) : worldPosition,
                alive ? previous.positionAge.w + 2.0 : 0.0
            );
            luminaCacheWrite[slot].normalConfidence = vec4(
                alive ? normalize(mix(previous.normalConfidence.xyz, normal, 0.2)) : normal,
                blasRevision
            );
            luminaCacheWrite[slot].outgoingRadiance = vec4(
                alive ? mix(previous.outgoingRadiance.rgb, radiance, 0.2) : radiance,
                currentFrame
            );
            memoryBarrierBuffer();
            atomicExchange(luminaCacheWrite[slot].key.w, 1);
            return;
        }

        if (key.w == 0) {
            if (!hasRadiance || atomicCompSwap(luminaCacheWrite[slot].key.w, 0, 2) != 0) continue;
            luminaCacheWrite[slot].key.xyz = cell;
            luminaCacheWrite[slot].positionAge = vec4(worldPosition, 0.0);
            luminaCacheWrite[slot].normalConfidence = vec4(normal, blasRevision);
            luminaCacheWrite[slot].outgoingRadiance = vec4(radiance, currentFrame);
            memoryBarrierBuffer();
            atomicExchange(luminaCacheWrite[slot].key.w, 1);
            return;
        }
        if (key.w == 1 && previous.outgoingRadiance.w <= oldestVisibleFrame) {
            oldestVisibleFrame = previous.outgoingRadiance.w;
            oldestSlot = slot;
        }
    }

    // Table is bounded: admit new visible cells by evicting least-recently-visible probe.
    if (!hasRadiance || oldestSlot == LUMINA_CACHE_CAPACITY ||
        atomicCompSwap(luminaCacheWrite[oldestSlot].key.w, 1, 2) != 1) return;
    luminaCacheWrite[oldestSlot].key.xyz = cell;
    luminaCacheWrite[oldestSlot].positionAge = vec4(worldPosition, 0.0);
    luminaCacheWrite[oldestSlot].normalConfidence = vec4(normal, blasRevision);
    luminaCacheWrite[oldestSlot].outgoingRadiance = vec4(radiance, currentFrame);
    memoryBarrierBuffer();
    atomicExchange(luminaCacheWrite[oldestSlot].key.w, 1);
}

bool luminaCacheLookup(
    vec3 worldPosition,
    vec3 geometricNormal,
    float blasRevision,
    float maxAgeFrames,
    out vec3 radiance
) {
    radiance = vec3(0.0);
    if (dot(geometricNormal, geometricNormal) < 1.0e-8) return false;

    vec3 normal = normalize(geometricNormal);
    float bestDistance = 0.09;
    bool found = false;
    ivec3 cell = luminaCacheCell(worldPosition);
    uint hash = luminaCacheHash(cell);
    for (uint probe = 0u; probe < LUMINA_CACHE_PROBES; ++probe) {
        LuminaRadianceEntry entry = luminaCacheRead[(hash + probe) % LUMINA_CACHE_CAPACITY];
        if (entry.key.w != 1 || entry.key.xyz != cell) continue;
        if (entry.positionAge.w >= maxAgeFrames || entry.normalConfidence.w != blasRevision) continue;
        if (dot(entry.normalConfidence.xyz, normal) < 0.995) continue;
        if (any(isnan(entry.outgoingRadiance.rgb)) || any(isinf(entry.outgoingRadiance.rgb))) continue;
        vec3 delta = entry.positionAge.xyz - worldPosition;
        if (abs(dot(delta, normal)) > 0.01) continue;
        float distanceToEntry = length(delta);
        if (distanceToEntry >= bestDistance) continue;
        bestDistance = distanceToEntry;
        radiance = entry.outgoingRadiance.rgb;
        found = true;
    }
    return found;
}

#endif
