#ifndef LUMINA_PATH_STATE_GLSL
#define LUMINA_PATH_STATE_GLSL

const uint PATH_FLAGS = 0u;
const uint PATH_SEED = 1u;
const uint PATH_CONE = 2u;
const uint PATH_POSITION = 3u;
const uint PATH_THROUGHPUT = 6u;
const uint PATH_AUX = 8u;
const uint PATH_HIT_CODE = 9u;
const uint PATH_HIT_PRIM = 10u;
const uint PATH_HIT_BARY = 11u;
const uint PATH_HIT_T = 13u;
const uint PATH_RADIANCE = 14u;
const uint PATH_CAMERA_DIRECTION = PATH_RADIANCE;

const uint PATH_WALK_PIXEL_ROW = 17u;

const uint PATH_REFL_ROW = 18u;
const uint REFL_PIXEL = 0u;
const uint REFL_FLAGS = 1u;
const uint REFL_SEED = 2u;
const uint REFL_ORIGIN = 3u;
const uint REFL_DIRECTION = 6u;
const uint REFL_CONE = 7u;
const uint REFL_THROUGHPUT = 8u;
const uint REFL_MIS_PDF = 10u;
const uint REFL_UNFOLDED = 11u;
const uint REFL_MIS_SPOT = 12u;

const uint PATH_INDIRECT_ROW = 31u;
const uint IND_PIXEL = 0u;
const uint IND_FLAGS = 1u;
const uint IND_SEED = 2u;
const uint IND_ORIGIN = 3u;
const uint IND_DIRECTION = 6u;
const uint IND_CONE = 7u;
const uint IND_THROUGHPUT = 8u;
const uint IND_MIS_PDF = 10u;
const uint IND_MIS_SPOT = 11u;

const uint PATH_STATE_WORDS = 43u;
const uint PATH_LIST_COUNT = 3u;

const uint PATH_CODE_MISS = 0xFFFFFFFFu;
const uint PATH_CODE_PROXY = 0xFFFFFFFEu;

const uint PATH_ALIVE = 1u;
const uint PATH_IN_MEDIUM = 2u;
const uint PATH_LIGHT_LIST_MIS = 64u;
const uint PATH_MIRROR_GUIDES = 512u;
const uint PATH_CAMERA_DIELECTRIC = 1024u;
const uint PATH_REFL_DIELECTRIC = 2048u;
const uint PATH_REFL_NO_GUIDE = 4096u;
const uint PATH_PRIM_DIELECTRIC = 1u << 31u;
const uint PATH_PRIM_BACK = 1u << 30u;
const uint PATH_DIFFUSE_EVENTS_SHIFT = 16u;
const uint PATH_COUNTER_MASK = 31u;

uint pathPixel;
uint pathPixels;
uint pathGroupsPerRow;

// Vulkan requires maxComputeWorkGroupCount to be at least (65535, 65535, 65535).
// https://docs.vulkan.org/spec/latest/chapters/limits.html#limits-minmax
const uint PATH_MIN_MAX_GROUPS = 65535u;

uint pathTileIndex(ivec2 pixel, ivec2 size) {
    uvec2 tiles = (uvec2(size) + 7u) >> 3u;
    uvec2 tile = uvec2(pixel) >> 3u;
    uvec2 local = uvec2(pixel) & 7u;
    return ((tile.y * tiles.x + tile.x) << 6u) | (local.y << 3u) | local.x;
}

void pathBindSize(ivec2 size) {
    uvec2 tiles = (uvec2(size) + 7u) >> 3u;
    uint groups = tiles.x * tiles.y;
    pathPixels = groups << 6u;
    uint minRowWidth = (groups + PATH_MIN_MAX_GROUPS - 1u) / PATH_MIN_MAX_GROUPS;
    pathGroupsPerRow = clamp(tiles.x, minRowWidth, PATH_MIN_MAX_GROUPS);
}

void pathBindPixel(ivec2 pixel, ivec2 size) {
    pathBindSize(size);
    pathPixel = pathTileIndex(pixel, size);
}

ivec2 pathTilePixel(uint index, ivec2 size) {
    uint tilesX = (uint(size.x) + 7u) >> 3u;
    uint tile = index >> 6u;
    return ivec2(((tile % tilesX) << 3u) | (index & 7u), ((tile / tilesX) << 3u) | ((index >> 3u) & 7u));
}

uint pathWalkArgs() { return PATH_STATE_WORDS * pathPixels + 0u; }
uint pathReflArgs() { return PATH_STATE_WORDS * pathPixels + 8u; }
uint pathIndirectArgs() { return PATH_STATE_WORDS * pathPixels + 16u; }
uint pathGuideArgs() { return PATH_STATE_WORDS * pathPixels + 24u; }

void pathResetEmptyHeader(uint header) {
    primaryHits[header] = 0u;
    primaryHits[header + 1u] = 1u;
    primaryHits[header + PATH_LIST_COUNT] = 0u;
}

uint pathIndex(uint word) { return word * pathPixels + pathPixel; }
uint pathLoad(uint word) { return primaryHits[pathIndex(word)]; }
void pathStore(uint word, uint value) { primaryHits[pathIndex(word)] = value; }
uint pathPackPixel(ivec2 pixel) { return uint(pixel.x) | (uint(pixel.y) << 16u); }
ivec2 pathUnpackPixel(uint packed) { return ivec2(packed & 0xFFFFu, packed >> 16u); }
float pathLoadFloat(uint word) { return uintBitsToFloat(pathLoad(word)); }
void pathStoreFloat(uint word, float value) { pathStore(word, floatBitsToUint(value)); }
vec3 pathLoadVec3(uint word) { return vec3(pathLoadFloat(word), pathLoadFloat(word + 1u), pathLoadFloat(word + 2u)); }
void pathStoreVec3(uint word, vec3 value) {
    pathStoreFloat(word, value.x);
    pathStoreFloat(word + 1u, value.y);
    pathStoreFloat(word + 2u, value.z);
}
void pathAtomicAddRadiance(vec3 value) {
    atomicAdd(primaryHitsFloat[pathIndex(PATH_RADIANCE)], value.x);
    atomicAdd(primaryHitsFloat[pathIndex(PATH_RADIANCE + 1u)], value.y);
    atomicAdd(primaryHitsFloat[pathIndex(PATH_RADIANCE + 2u)], value.z);
}
vec3 pathLoadHalf3(uint word) { return vec3(unpackHalf2x16(pathLoad(word)), unpackHalf2x16(pathLoad(word + 1u)).x); }
void pathStoreHalf3(uint word, vec3 value) {
    vec3 clamped = clamp(value, vec3(-65504.0), vec3(65504.0));
    pathStore(word, packHalf2x16(clamped.xy));
    pathStore(word + 1u, packHalf2x16(vec2(clamped.z, 0.0)));
}

vec2 pathOctWrap(vec2 v) { return (1.0 - abs(v.yx)) * vec2(v.x >= 0.0 ? 1.0 : -1.0, v.y >= 0.0 ? 1.0 : -1.0); }
uint pathPackDirection(vec3 n) {
    n /= abs(n.x) + abs(n.y) + abs(n.z);
    return packSnorm2x16(n.z >= 0.0 ? n.xy : pathOctWrap(n.xy));
}
vec3 pathUnpackDirection(uint packed) {
    vec2 f = unpackSnorm2x16(packed);
    vec3 n = vec3(f, 1.0 - abs(f.x) - abs(f.y));
    float t = max(-n.z, 0.0);
    n.xy += vec2(n.x >= 0.0 ? -t : t, n.y >= 0.0 ? -t : t);
    return normalize(n);
}

uint pathCounter(uint flags, uint shift) { return (flags >> shift) & PATH_COUNTER_MASK; }

uint pathReflIndex(uint word, uint slot) { return (PATH_REFL_ROW + word) * pathPixels + slot; }
uint pathGuideSlot(uint index) { return pathPixels - 1u - index; }
vec3 pathLoadReflOrigin(uint slot) {
    return vec3(
        uintBitsToFloat(primaryHits[pathReflIndex(REFL_ORIGIN, slot)]),
        uintBitsToFloat(primaryHits[pathReflIndex(REFL_ORIGIN + 1u, slot)]),
        uintBitsToFloat(primaryHits[pathReflIndex(REFL_ORIGIN + 2u, slot)])
    );
}
uint pathIndirectIndex(uint word, uint slot) { return (PATH_INDIRECT_ROW + word) * pathPixels + slot; }
uint pathWalkPixel(uint slot) { return primaryHits[PATH_WALK_PIXEL_ROW * pathPixels + slot]; }

#if defined(GL_KHR_shader_subgroup_ballot) && !defined(LUMINA_RT_RAYGEN)
uint pathQueueInvocation() {
    return gl_GlobalInvocationID.x + gl_WorkGroupID.y * gl_NumWorkGroups.x * gl_WorkGroupSize.x;
}

uint pathListReserve(bool emit, uint header) {
    uvec4 ballot = subgroupBallot(emit);
    uint total = subgroupBallotBitCount(ballot);
    if (total == 0u) return 0u;
    uint base = 0u;
    if (subgroupElect()) {
        base = atomicAdd(primaryHits[header + PATH_LIST_COUNT], total);
        uint rowSize = pathGroupsPerRow * 64u;
        uint end = base + total;
        if (base < rowSize) {
            atomicMax(primaryHits[header], min((end + 63u) / 64u, pathGroupsPerRow));
        }
        uint previousRows = (max(base, 1u) - 1u) / rowSize + 1u;
        if (end > previousRows * rowSize) {
            atomicMax(primaryHits[header + 1u], (end - 1u) / rowSize + 1u);
        }
    }
    return subgroupBroadcastFirst(base) + subgroupBallotExclusiveBitCount(ballot);
}

void pathAppendWalk(bool pending) {
    uint slot = pathListReserve(pending, pathWalkArgs());
    if (pending) primaryHits[PATH_WALK_PIXEL_ROW * pathPixels + slot] = pathPixel;
}

void pathStoreReflRay(uint slot, ivec2 coord, uint flags, vec3 origin, vec3 dir, float unfolded) {
    primaryHits[pathReflIndex(REFL_PIXEL, slot)] = pathPackPixel(coord);
    primaryHits[pathReflIndex(REFL_FLAGS, slot)] = flags;
    primaryHits[pathReflIndex(REFL_ORIGIN, slot)] = floatBitsToUint(origin.x);
    primaryHits[pathReflIndex(REFL_ORIGIN + 1u, slot)] = floatBitsToUint(origin.y);
    primaryHits[pathReflIndex(REFL_ORIGIN + 2u, slot)] = floatBitsToUint(origin.z);
    primaryHits[pathReflIndex(REFL_DIRECTION, slot)] = pathPackDirection(dir);
    primaryHits[pathReflIndex(REFL_UNFOLDED, slot)] = floatBitsToUint(unfolded);
}

void pathAppendRefl(bool emit, ivec2 coord, uint flags, uint seed, vec3 origin, vec3 dir, vec2 cone,
    vec3 throughput, float misPdf, uint misSpot, float unfolded) {
    uint slot = pathListReserve(emit, pathReflArgs());
    if (!emit) return;
    vec3 clampedThroughput = min(throughput, vec3(65504.0));
    pathStoreReflRay(slot, coord, flags, origin, dir, unfolded);
    primaryHits[pathReflIndex(REFL_SEED, slot)] = seed;
    primaryHits[pathReflIndex(REFL_CONE, slot)] = packHalf2x16(cone);
    primaryHits[pathReflIndex(REFL_THROUGHPUT, slot)] = packHalf2x16(clampedThroughput.xy);
    primaryHits[pathReflIndex(REFL_THROUGHPUT + 1u, slot)] =
        packHalf2x16(vec2(clampedThroughput.z, 0.0));
    primaryHits[pathReflIndex(REFL_MIS_PDF, slot)] = floatBitsToUint(misPdf);
    primaryHits[pathReflIndex(REFL_MIS_SPOT, slot)] = misSpot;
}

void pathAppendReflGuide(bool emit, ivec2 coord, uint flags, vec3 origin, vec3 dir, float unfolded) {
    uint index = pathListReserve(emit, pathGuideArgs());
    if (emit) pathStoreReflRay(pathGuideSlot(index), coord, flags, origin, dir, unfolded);
}

void pathAppendIndirect(bool emit, ivec2 coord, uint flags, uint seed, vec3 origin, vec3 dir, vec2 cone,
    vec3 throughput, float misPdf, uint misSpot) {
    uint slot = pathListReserve(emit, pathIndirectArgs());
    if (!emit) return;
    vec3 clampedThroughput = min(throughput, vec3(65504.0));
    primaryHits[pathIndirectIndex(IND_PIXEL, slot)] = pathPackPixel(coord);
    primaryHits[pathIndirectIndex(IND_FLAGS, slot)] = flags;
    primaryHits[pathIndirectIndex(IND_SEED, slot)] = seed;
    primaryHits[pathIndirectIndex(IND_ORIGIN, slot)] = floatBitsToUint(origin.x);
    primaryHits[pathIndirectIndex(IND_ORIGIN + 1u, slot)] = floatBitsToUint(origin.y);
    primaryHits[pathIndirectIndex(IND_ORIGIN + 2u, slot)] = floatBitsToUint(origin.z);
    primaryHits[pathIndirectIndex(IND_DIRECTION, slot)] = pathPackDirection(dir);
    primaryHits[pathIndirectIndex(IND_CONE, slot)] = packHalf2x16(cone);
    primaryHits[pathIndirectIndex(IND_THROUGHPUT, slot)] = packHalf2x16(clampedThroughput.xy);
    primaryHits[pathIndirectIndex(IND_THROUGHPUT + 1u, slot)] =
        packHalf2x16(vec2(clampedThroughput.z, 0.0));
    primaryHits[pathIndirectIndex(IND_MIS_PDF, slot)] = floatBitsToUint(misPdf);
    primaryHits[pathIndirectIndex(IND_MIS_SPOT, slot)] = misSpot;
}
#endif

#endif
