#ifndef LUMINA_WORLD_GRID_GLSL
#define LUMINA_WORLD_GRID_GLSL

layout(std430, set = 0, binding = 23) buffer WorldGridStorage { uint wg[]; };
layout(std430, set = 0, binding = 23) buffer WorldGridFloatStorage { float wgFloat[]; };
layout(std430, set = 0, binding = 24) readonly buffer WorldGridChanges { uint wgChanges[]; };

const uint WG_NONE = 0xFFFFFFFFu;

const uint WG_CAPACITY_MASK = 0u;
const uint WG_PROBES = 1u;
const uint WG_FRAME = 2u;
const uint WG_MAX_LEVEL = 3u;
const uint WG_ACTIVE_BASE = 4u;
const uint WG_ACTIVE_COUNT = 5u;
const uint WG_RESOLVE_GROUPS = 6u;
const uint WG_HEADER_WORDS = 16u;
const uint WG_RESOLVE_GROUP = 64u;

const uint WG_SPOT_STAMP = 3u;
const uint WG_SPOT_LAST_HIT = 4u;
const uint WG_SPOT_ACTIVE_FRAME = 5u;
const uint WG_SPOT_ENTRIES = 6u;
const uint WG_SPOT_HEADER = 7u;

// RTXPT LightingConfig.h: RTXPT_LIGHTING_SAMPLING_BUFFER_WINDOW_SIZE^2 feedback samples and
// RTXPT_LIGHTING_LOCAL_PROXY_COUNT proxies per local sampler; the 8-pixel tile sets the spot size.
const uint WG_SLOTS = 64u;
const uint WG_PROXIES = 128u;
const float WG_TILE_PIXELS = 8.0;
const uint WG_SLOT_WORDS = 3u;
const uint WG_ENTRY_WORDS = 2u;
const uint WG_SLOT_BASE = WG_SPOT_HEADER;
const uint WG_LIST_BASE = WG_SLOT_BASE + WG_SLOTS * WG_SLOT_WORDS;
const uint WG_SPOT_WORDS = WG_LIST_BASE + WG_SLOTS * WG_ENTRY_WORDS;

// RTXPT LightsBaker.h and LightSampler.hlsli: LocalToGlobalSampleRatio, ReservoirHistoryDropoff and the
// global-pdf exponent of InsertFeedbackFromNEE.
const float WG_LOCAL_RATIO = 0.65;
const float WG_HISTORY_DROPOFF = 0.005;
const float WG_FEEDBACK_PDF_POWER = 0.65;

const uint WG_SECTION_LEVEL = 4u;
const uint WG_OCCUPIED = 0x80000000u;
const uint WG_CHANGE_HEADER = 4u;
const uint WG_CHANGE_WORDS = 4u;
// Block models are authored on a 1/16 grid: half a model pixel moves a surface point into the block it faces.
const float WG_FACE_PUSH = 1.0 / 32.0;

const uint WG_KEY_MOVING = 1u << 16u;
const uint WG_KEY_BLOCK = 1u << 17u;
const uint WG_KEY_FIXED = 1u << 18u;
const uint WG_KEY_MASK = 0x00FFFFFFu;
const uint WG_COUNT_SHIFT = 24u;

struct WgPoint {
    vec3 position;
    uint face;
    vec2 jitter;
    uint level;
};

uint wgSpotBase(uint spot) { return WG_HEADER_WORDS + spot * WG_SPOT_WORDS; }
uint wgHash(uvec3 key) { return luminaPcgHash(key.x ^ luminaPcgHash(key.y ^ luminaPcgHash(key.z))); }

uint wgLevel(float footprint) {
    float width = WG_TILE_PIXELS * footprint;
    uint level = width > 1.0 ? uint(ceil(log2(width))) : 0u;
    return min(level, wg[WG_MAX_LEVEL]);
}

WgPoint wgPoint(vec3 position, vec3 geometricNormal, float footprint, inout uint seed) {
    vec3 a = abs(geometricNormal);
    uint axis = a.x >= a.y && a.x >= a.z ? 0u : (a.y >= a.z ? 1u : 2u);
    WgPoint p;
    p.face = axis * 2u + (geometricNormal[axis] > 0.0 ? 1u : 0u);
    p.position = position + geometricNormal * WG_FACE_PUSH;
    p.jitter = vec2(luminaNextFloat(seed), luminaNextFloat(seed)) - 0.5;
    p.level = wgLevel(footprint);
    return p;
}

uint wgTopLevel(WgPoint p) { return max(p.level, WG_SECTION_LEVEL); }

ivec3 wgCell(WgPoint p, uint level) {
    uint axis = p.face >> 1u;
    vec3 offset = vec3(0.0);
    offset[(axis + 1u) % 3u] = p.jitter.x;
    offset[(axis + 2u) % 3u] = p.jitter.y;
    return (sceneData.xyz * 16 + ivec3(floor(p.position + offset * float(1u << level)))) >> int(level);
}

uvec3 wgCubeKey(ivec3 cell, uint level, uint face) {
    return uvec3(uint(cell.x), uint(cell.z), (uint(cell.y) & 0xFFFFu) | (level << 16u) | (face << 21u) | WG_OCCUPIED);
}

uint wgChangeCount(ivec3 cell, uint level) {
    uint capacity = wgChanges[0];
    if (capacity == 0u) return 0u;
    uint cubeLevel = max(level, WG_SECTION_LEVEL);
    uvec3 key = wgCubeKey(cell >> int(cubeLevel - level), cubeLevel, 0u);
    uint hash = wgHash(key);
    for (uint probe = 0u; probe < capacity; ++probe) {
        uint e = WG_CHANGE_HEADER + ((hash + probe) & (capacity - 1u)) * WG_CHANGE_WORDS;
        uint k2 = wgChanges[e + 2u];
        if (k2 == 0u) return 0u;
        if (k2 == key.z && wgChanges[e] == key.x && wgChanges[e + 1u] == key.y) return wgChanges[e + 3u];
    }
    return 0u;
}

uint wgFind(uvec3 key) {
    uint hash = wgHash(key);
    uint probes = wg[WG_PROBES];
    for (uint probe = 0u; probe < probes; ++probe) {
        uint spot = (hash + probe) & wg[WG_CAPACITY_MASK];
        uint b = wgSpotBase(spot);
        uint k2 = wg[b + 2u];
        if (k2 == 0u) return WG_NONE;
        if (k2 == key.z && wg[b] == key.x && wg[b + 1u] == key.y) return spot;
    }
    return WG_NONE;
}

uint wgSamplingSpot(WgPoint p) {
    uint frame = wg[WG_FRAME];
    for (uint level = p.level; level <= wgTopLevel(p); ++level) {
        ivec3 cell = wgCell(p, level);
        uint spot = wgFind(wgCubeKey(cell, level, p.face));
        if (spot == WG_NONE) continue;
        uint b = wgSpotBase(spot);
        if (wg[b + WG_SPOT_ENTRIES] == 0u || wg[b + WG_SPOT_STAMP] != wgChangeCount(cell, level)) continue;
        if (wg[b + WG_SPOT_LAST_HIT] != frame) wg[b + WG_SPOT_LAST_HIT] = frame;
        return spot;
    }
    return WG_NONE;
}

void wgClearSlots(uint b, uint stamp) {
    wg[b + WG_SPOT_STAMP] = stamp;
    for (uint s = 0u; s < WG_SLOTS * WG_SLOT_WORDS; ++s) wg[b + WG_SLOT_BASE + s] = 0u;
}

void wgClaim(uint b, uvec3 key, uint stamp, uint frame) {
    wg[b] = key.x;
    wg[b + 1u] = key.y;
    wg[b + WG_SPOT_LAST_HIT] = frame;
    wg[b + WG_SPOT_ENTRIES] = 0u;
    wgClearSlots(b, stamp);
}

uint wgInsert(uvec3 key, uint stamp) {
    uint frame = wg[WG_FRAME];
    uint hash = wgHash(key);
    uint probes = wg[WG_PROBES];
    uint victim = WG_NONE, victimKey = 0u, victimHit = frame;
    for (uint probe = 0u; probe < probes; ++probe) {
        uint spot = (hash + probe) & wg[WG_CAPACITY_MASK];
        uint b = wgSpotBase(spot);
        uint k2 = wg[b + 2u];
        if (k2 == 0u) {
            if (atomicCompSwap(wg[b + 2u], 0u, key.z) != 0u) return WG_NONE;
            wgClaim(b, key, stamp, frame);
            return spot;
        }
        if (k2 == key.z && wg[b] == key.x && wg[b + 1u] == key.y) {
            if (wg[b + WG_SPOT_STAMP] != stamp) wgClearSlots(b, stamp);
            if (wg[b + WG_SPOT_LAST_HIT] != frame) wg[b + WG_SPOT_LAST_HIT] = frame;
            return spot;
        }
        uint hit = wg[b + WG_SPOT_LAST_HIT];
        if (hit < victimHit) {
            victim = spot;
            victimKey = k2;
            victimHit = hit;
        }
    }
    if (victim == WG_NONE) return WG_NONE;
    uint b = wgSpotBase(victim);
    if (atomicCompSwap(wg[b + 2u], victimKey, key.z) != victimKey) return WG_NONE;
    wgClaim(b, key, stamp, frame);
    return victim;
}

uint wgEntryCount(uint spot) { return wg[wgSpotBase(spot) + WG_SPOT_ENTRIES]; }
uint wgEntryEnd(uint list, uint entry) { return wg[list + entry * WG_ENTRY_WORDS + 1u] >> WG_COUNT_SHIFT; }

uvec2 wgSampleLocal(uint spot, float u, out float pdf) {
    uint list = wgSpotBase(spot) + WG_LIST_BASE;
    uint proxy = min(uint(u * float(WG_PROXIES)), WG_PROXIES - 1u);
    uint lo = 0u, hi = wgEntryCount(spot) - 1u;
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        if (wgEntryEnd(list, mid) <= proxy) lo = mid + 1u;
        else hi = mid;
    }
    uint start = lo > 0u ? wgEntryEnd(list, lo - 1u) : 0u;
    pdf = float(wgEntryEnd(list, lo) - start) / float(WG_PROXIES);
    uint e = list + lo * WG_ENTRY_WORDS;
    return uvec2(wg[e], wg[e + 1u] & WG_KEY_MASK);
}

bool wgKeyLess(uvec2 a, uvec2 b) { return a.y < b.y || (a.y == b.y && a.x < b.x); }

float wgLocalPdf(uint spot, uvec2 key) {
    uint list = wgSpotBase(spot) + WG_LIST_BASE;
    uint lo = 0u, hi = wgEntryCount(spot);
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        uint e = list + mid * WG_ENTRY_WORDS;
        if (wgKeyLess(uvec2(wg[e], wg[e + 1u] & WG_KEY_MASK), key)) lo = mid + 1u;
        else hi = mid;
    }
    if (lo >= wgEntryCount(spot)) return 0.0;
    uint e = list + lo * WG_ENTRY_WORDS;
    if (wg[e] != key.x || (wg[e + 1u] & WG_KEY_MASK) != key.y) return 0.0;
    uint start = lo > 0u ? wgEntryEnd(list, lo - 1u) : 0u;
    return float(wgEntryEnd(list, lo) - start) / float(WG_PROXIES);
}

void wgMarkActive(uint spot, uint b, uint frame) {
    if (atomicExchange(wg[b + WG_SPOT_ACTIVE_FRAME], frame) == frame) return;
    uint index = atomicAdd(wg[WG_ACTIVE_COUNT], 1u);
    if ((index % WG_RESOLVE_GROUP) == 0u) atomicAdd(wg[WG_RESOLVE_GROUPS], 1u);
    wg[wg[WG_ACTIVE_BASE] + index] = spot;
}

void wgFeedback(WgPoint p, uvec2 lightKey, float weight, inout uint seed) {
    if (!(weight > 0.0) || isinf(weight)) return;
    uint frame = wg[WG_FRAME];
    uint slot = min(uint(luminaNextFloat(seed) * float(WG_SLOTS)), WG_SLOTS - 1u);
    float pick = luminaNextFloat(seed);
    for (uint level = p.level; level <= wgTopLevel(p); ++level) {
        ivec3 cell = wgCell(p, level);
        uint spot = wgInsert(wgCubeKey(cell, level, p.face), wgChangeCount(cell, level));
        if (spot == WG_NONE) continue;
        uint b = wgSpotBase(spot);
        uint s = b + WG_SLOT_BASE + slot * WG_SLOT_WORDS;
        float total = atomicAdd(wgFloat[s + 2u], weight) + weight;
        if (pick * total < weight) {
            wg[s] = lightKey.x;
            wg[s + 1u] = lightKey.y;
        }
        wgMarkActive(spot, b, frame);
    }
}

#endif
