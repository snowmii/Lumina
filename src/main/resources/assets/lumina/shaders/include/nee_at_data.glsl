#ifndef LUMINA_NEE_AT_DATA_GLSL
#define LUMINA_NEE_AT_DATA_GLSL

#ifdef LUMINA_NEE_AT_PREP
layout(std430, set = 0, binding = 25) coherent buffer NeeAtStorage { uint at[]; };
#elif defined(LUMINA_NEE_AT_WRITE_FEEDBACK)
layout(std430, set = 0, binding = 25) buffer NeeAtStorage { uint at[]; };
#else
layout(std430, set = 0, binding = 25) readonly buffer NeeAtStorage { uint at[]; };
#endif

const uint AT_STATIC = 0u;
const uint AT_DYNAMIC = 1u;
const uint AT_QUADS = 2u;
const uint AT_PIXELS = 3u;
const uint AT_BAKES = 4u;
const uint AT_ACTIVE = 5u;
const uint AT_DIRTY = 6u;
const uint AT_MULTIPLICITY = 7u;
const uint AT_PREFIX = 8u;
const uint AT_PROXIES = 9u;
const uint AT_GROUPS = 10u;
const uint AT_ALIAS_LINKS = 11u;
const uint AT_SKY = 12u;
const uint AT_FEEDBACK_PREV = 13u;
const uint AT_FEEDBACK_CURR = 14u;
const uint AT_LOW_FEEDBACK = 15u;
const uint AT_TILES = 16u;
const uint AT_COUNT = 17u;
const uint AT_BAKE_COUNT = 18u;
const uint AT_DIRTY_COUNT = 19u;
const uint AT_ID_END = 20u;
const uint AT_WIDTH = 21u;
const uint AT_HEIGHT = 22u;
const uint AT_TILES_X = 23u;
const uint AT_HISTORY_VALID = 24u;
const uint AT_PROXY_TOTAL = 25u;

const uint AT_LIGHT_ID_MASK = 0xfffffu;
const uint AT_TILE_COUNT_SHIFT = 20u;
const uint AT_FEEDBACK_GEN_SHIFT = 20u;
const uint AT_NONE = AT_LIGHT_ID_MASK;
const float AT_HISTORY_DROPOFF = 0.005;
const float AT_MIN_FEEDBACK_WEIGHT = 1e-12;
const float AT_LOCAL_RATIO = 0.60;
const uint AT_SUN = 0u;
const uint AT_MOON = 1u;
const uint AT_SKY_FIRST = 2u;
const uint AT_OCTANTS = 1u << 3u;
const uvec2 AT_SKY_GRID = uvec2(4u, 8u);
const uint AT_PATCHES_PER_OCTANT = AT_SKY_GRID.x * AT_SKY_GRID.y;
const uint AT_FIRST_DYNAMIC = AT_SKY_FIRST + AT_OCTANTS;
const uint AT_FIRST_STATIC = 1u << 15u;
const float AT_PI = 3.141592653589793;
const float AT_PATCH_SOLID_ANGLE = (4.0 * AT_PI) / float(AT_OCTANTS * AT_PATCHES_PER_OCTANT);
const uint AT_ALIAS_CAPACITY = 256u;
const float AT_ALIAS_PROB_SCALE = 65535.0;

const uint AT_LIGHT_WORDS = 16u;
const uint AT_QUAD_WORDS = 16u;
const uint AT_PIXEL_WORDS = 3u;
const uint AT_BAKE_WORDS = 9u;
const uint AT_PATCH_WORDS = 2u;
const uint AT_OTHER = 6u;
const uint AT_CLASS_COUNT = AT_OTHER + 1u;
const uint AT_TILE_MASK = 3u;
const uint AT_LONE = 1u << 4u;
const uint AT_CUTOUT = 1u << 5u;
const uint AT_HAS_PIXELS = 1u << 6u;
const uint AT_GENERATION_MASK = 0xfffu;
const uint AT_LIGHT_DYNAMIC_MOVING = 1u << 12u;
const uint AT_EXTRA_PROXIES = 8u;

const uint AT_TEX_GRAYSCALE = 1u << 24u;
const uint AT_TEX_PARTICLE = 1u << 25u;
const uint AT_TEX_MATERIAL_TEXTURES = 1u << 26u;
const uint AT_TEX_BLOCK_ATLAS_MATERIAL = 1u << 27u;
const uint AT_TEX_CUTOUT = 1u << 28u;
const uint AT_TEX_INDEX_MASK = AT_TEX_GRAYSCALE - 1u;

bool atEnabled() {
#ifdef LUMINA_NEE_AT_SPECIALIZED
    return (atMode & 1u) != 0u;
#else
    return (lightParams.x & 1) != 0;
#endif
}

float atF(uint word) { return uintBitsToFloat(at[word]); }
vec3 atVec(uint base) { return vec3(atF(base), atF(base + 1u), atF(base + 2u)); }
vec2 atVec2(uint base) { return vec2(atF(base), atF(base + 1u)); }

uint atSkyOctant(vec3 direction) {
    return AT_SKY_FIRST + (direction.x < 0.0 ? 1u : 0u) + (direction.y < 0.0 ? 2u : 0u)
        + (direction.z < 0.0 ? 4u : 0u);
}

uint atSkyPatchBase(uint light) {
    return at[AT_SKY] + AT_FIRST_DYNAMIC + (light - AT_SKY_FIRST) * AT_PATCHES_PER_OCTANT * AT_PATCH_WORDS;
}

vec3 atSkyPatchDirection(uint light, uint patchIndex, vec2 offset) {
    vec2 uv = (vec2(patchIndex % AT_SKY_GRID.x, patchIndex / AT_SKY_GRID.x) + offset) / vec2(AT_SKY_GRID);
    uint signs = light - AT_SKY_FIRST;
    float y = 1.0 - uv.x;
    float sinTheta = sqrt(max(uv.x * (2.0 - uv.x), 0.0));
    float phi = uv.y * (AT_PI * 0.5);
    return vec3(
        (signs & 1u) == 0u ? cos(phi) * sinTheta : -cos(phi) * sinTheta,
        (signs & 2u) == 0u ? y : -y,
        (signs & 4u) == 0u ? sin(phi) * sinTheta : -sin(phi) * sinTheta
    );
}

float atCelestialPower(uint light) { return atF(at[AT_SKY] + light); }

float atPatchDirectionPdf(uint light, uint patchIndex) {
    float power = atCelestialPower(light);
    return power > 0.0 ? atF(atSkyPatchBase(light) + patchIndex * AT_PATCH_WORDS + 1u) / power : 0.0;
}

float atSkyDirectionPdf(vec3 direction) {
    float azimuth = direction.x != 0.0 ? atan(abs(direction.z), abs(direction.x)) : (direction.z != 0.0 ? AT_PI / 2.0 : 0.0);
    vec2 uv = vec2(clamp(1.0 - abs(direction.y), 0.0, 1.0), azimuth * (2.0 / AT_PI));
    uvec2 patchIndex = min(uvec2(uv * vec2(AT_SKY_GRID)), AT_SKY_GRID - 1u);
    return atPatchDirectionPdf(atSkyOctant(direction), patchIndex.x + patchIndex.y * AT_SKY_GRID.x);
}

uint atLightBase(uint light) {
    return light >= AT_FIRST_STATIC ? at[AT_STATIC] + (light - AT_FIRST_STATIC) * AT_LIGHT_WORDS
        : at[AT_DYNAMIC] + (light - AT_FIRST_DYNAMIC) * AT_LIGHT_WORDS;
}
uint atQuadBase(uint quad) { return at[AT_QUADS] + quad * AT_QUAD_WORDS; }
uint atPoolBase(uint quadBase) { return at[AT_PIXELS] + at[quadBase + 10u] * AT_PIXEL_WORDS; }
bool atHasPixels(uint quadBase) { return (at[quadBase + 11u] & AT_HAS_PIXELS) != 0u; }

uint atLightByte(uint base, uint index) {
    return (at[base + 12u + index / 4u] >> (8u * (index % 4u))) & 0xffu;
}

uint atClassCount(uint base, uint face) { return atLightByte(base, AT_OTHER + face); }
float atClassFlux(uint base, uint face) { return atF(base + 5u + face); }
uint atLightGeneration(uint base) { return at[base + 4u] & AT_GENERATION_MASK; }
bool atLightDynamicMoving(uint base) { return (at[base + 4u] & AT_LIGHT_DYNAMIC_MOVING) != 0u; }

vec3 atBlockCorner(uint base) {
    return vec3(ivec3(at[base], at[base + 1u], at[base + 2u]) - sceneData.xyz * 16);
}

float atVisibleClassFlux(uint base, uint face, vec3 local) {
    if (face == AT_OTHER) return atClassFlux(base, face);
    float plane = float(atLightByte(base, face)) * (1.0 / 32.0);
    bool visible = (face & 1u) == 0u ? local[face / 2u] > plane : local[face / 2u] < plane;
    return visible ? atClassFlux(base, face) : 0.0;
}

float atFrontWeight(uint base, vec3 local) {
    float sum = 0.0;
    for (uint face = 0u; face < AT_CLASS_COUNT; ++face) sum += atVisibleClassFlux(base, face, local);
    return sum;
}

uint atPackRgb9e5(vec3 rgb) {
    const int mantissaBits = 9;
    const int exponentBias = 15;
    const float mantissaScale = float(1 << mantissaBits);
    const float maxValue = (mantissaScale - 1.0) * exp2(31.0 - float(exponentBias + mantissaBits));
    rgb = clamp(rgb, vec3(0.0), vec3(maxValue));
    float peak = max(rgb.r, max(rgb.g, rgb.b));
    int exponent = max(0, int((floatBitsToUint(peak) >> 23u) & 0xffu) - 127 + exponentBias + 1);
    float scale = exp2(float(exponent - exponentBias - mantissaBits));
    if (floor(peak / scale + 0.5) == mantissaScale) {
        ++exponent;
        scale *= 2.0;
    }
    uvec3 m = uvec3(floor(rgb / scale + 0.5));
    return m.r | (m.g << mantissaBits) | (m.b << (2 * mantissaBits)) | (uint(exponent) << (3 * mantissaBits));
}

vec3 atUnpackRgb9e5(uint rgb) {
    const uint mantissaBits = 9u;
    const uint mask = (1u << mantissaBits) - 1u;
    vec3 m = vec3(rgb & mask, (rgb >> mantissaBits) & mask, (rgb >> (2u * mantissaBits)) & mask);
    return m * exp2(float(rgb >> (3u * mantissaBits)) - (15.0 + float(mantissaBits)));
}

vec3 atSky(vec3 direction) {
    return luminaCachedSkyRadiance(direction, sunDirection.xyz);
}

float atDiscTarget(vec3 discDirection, float intensity) {
    float elevation = asin(clamp(discDirection.y, -1.0, 1.0));
    return intensity * luminaSunHorizonOverlap(elevation, LUMINA_HORIZON_OFFSET, celestialParams.z);
}

float atSunTarget() { return atDiscTarget(sunDirection.xyz, celestialParams.x); }
float atMoonTarget() { return atDiscTarget(-sunDirection.xyz, celestialParams.y); }

vec3 atMoonRadiance(vec3 direction) {
    vec3 d = normalize(direction);
    float target = atMoonTarget();
    if (!(target > 0.0) || dot(d, -sunDirection.xyz) < cos(celestialParams.z)) return vec3(0.0);
    return luminaCachedCelestialTransmittance(true) * (target * luminaDiskHorizonFade(d.y)) * LUMINA_MOON_DISK_RADIANCE;
}

float atDiscPdf() {
    float h = sin(max(celestialParams.z, 1e-5) * 0.5);
    return 1.0 / max(4.0 * AT_PI * h * h, 1e-12);
}

int atCandidateCount() {
#ifdef LUMINA_MAX_NEE_CANDIDATES
    return clamp(min(lightParams.y, LUMINA_MAX_NEE_CANDIDATES), 1, 32);
#else
    return clamp(lightParams.y, 1, 32);
#endif
}

int atLocalCount(int count) {
    return (at[AT_HISTORY_VALID] & 1u) != 0u ? clamp(int(round(float(count) * AT_LOCAL_RATIO)), 0, count - 1) : 0;
}

uvec2 atSize() { return uvec2(at[AT_WIDTH], at[AT_HEIGHT]); }
uint atPixel(ivec2 p) { return uint(p.y) * at[AT_WIDTH] + uint(p.x); }

float atTotalCelestialPower() {
    float total = 0.0;
    for (uint light = AT_SUN; light < AT_FIRST_DYNAMIC; ++light) total += atCelestialPower(light);
    return total;
}

float atCelestialShare(float total) {
    bool surface = at[AT_PROXY_TOTAL] > 0u && cameraOffset.w > 0.0;
    return total > 0.0 ? (surface ? 0.5 : 1.0) : 0.0;
}

uint atSelectLight(float u, float total, float celestial) {
    if (u < celestial) {
        float target = min((u / celestial) * total, uintBitsToFloat(floatBitsToUint(total) - 1u));
        float sum = 0.0;
        for (uint light = AT_SUN; light < AT_FIRST_DYNAMIC; ++light) {
            sum += atCelestialPower(light);
            if (target < sum) return light;
        }
        return AT_NONE;
    }
    uint count = at[AT_PROXY_TOTAL];
    if (count == 0u || cameraOffset.w <= 0.0) return AT_NONE;
    uint index = min(uint(((u - celestial) / (1.0 - celestial)) * float(count)), count - 1u);
    return at[at[AT_PROXIES] + index];
}

float atLightPdf(uint light, float total, float celestial) {
    if (light == AT_NONE) return 0.0;
    if (light < AT_FIRST_DYNAMIC) return total > 0.0 ? celestial * atCelestialPower(light) / total : 0.0;
    if (light >= at[AT_ID_END]) return 0.0;
    uint count = at[AT_PROXY_TOTAL];
    return count > 0u && cameraOffset.w > 0.0
        ? (1.0 - celestial) * float(at[at[AT_MULTIPLICITY] + light - AT_FIRST_DYNAMIC]) / float(count) : 0.0;
}

uint atPackFeedbackLight(uint light) {
    if (light == AT_NONE) return AT_NONE;
    if (light < AT_FIRST_DYNAMIC) return light;
    return light | (atLightGeneration(atLightBase(light)) << AT_FEEDBACK_GEN_SHIFT);
}

uint atValidateFeedbackLight(uint packedLight) {
    uint light = packedLight & AT_LIGHT_ID_MASK;
    if (light == AT_NONE) return AT_NONE;
    if (light < AT_FIRST_DYNAMIC) return atCelestialPower(light) > 0.0 ? packedLight : AT_NONE;
    if (cameraOffset.w <= 0.0) return AT_NONE;
    if ((at[AT_HISTORY_VALID] & 2u) == 0u) return packedLight;
    if (light >= at[AT_ID_END]) return AT_NONE;
    if (at[at[AT_MULTIPLICITY] + light - AT_FIRST_DYNAMIC] == 0u) return AT_NONE;
    uint gen = packedLight >> AT_FEEDBACK_GEN_SHIFT;
    return atLightGeneration(atLightBase(light)) == gen ? packedLight : AT_NONE;
}

ivec2 atJitter() {
    uint h = luminaPcgHash(uint(samplingInfo.y) ^ 0xefa917u);
    return ivec2(h & 7u, (h >> 3u) & 7u);
}

uint atTile(ivec2 pixel) {
    uvec2 tiles = uvec2(at[AT_TILES_X], (at[AT_HEIGHT] + 7u) >> 3u);
    uvec2 p = min(uvec2(max(pixel + atJitter(), ivec2(0))) >> 3u, tiles - 1u);
    return at[AT_TILES] + (p.y * tiles.x + p.x) * 64u;
}

float atLocalPdf(uint tile, uint light) {
    if (light == AT_NONE) return 0.0;
    int lo = 0, hi = 63;
    while (lo <= hi) {
        int m = (lo + hi) >> 1;
        uint value = at[tile + uint(m)];
        uint index = value & AT_LIGHT_ID_MASK;
        if (index == light) return float(value >> AT_TILE_COUNT_SHIFT) * (1.0 / 64.0);
        if (index < light) lo = m + 1; else hi = m - 1;
    }
    return 0.0;
}

uint atSampleLocal(uint tile, float rnd, out float pdf) {
    uint value = at[tile + min(uint(rnd * 64.0), 63u)];
    uint light = value & AT_LIGHT_ID_MASK;
    pdf = light != AT_NONE ? float(value >> AT_TILE_COUNT_SHIFT) * (1.0 / 64.0) : 0.0;
    return light;
}

struct AtFeedback { uint light; float weight; };
AtFeedback atEmptyFeedback() { return AtFeedback(AT_NONE, 0.0); }

void atFeedbackAdd(inout AtFeedback r, uint packedLight, float weight, inout uint seed) {
    if ((packedLight & AT_LIGHT_ID_MASK) == AT_NONE || !(weight > 0.0) || isnan(weight) || isinf(weight)) return;
    weight = min(weight, 1e12);
    float total = r.weight + weight;
    if (luminaNextFloat(seed) < weight / total) r.light = packedLight;
    r.weight = min(total, 1e12);
}

AtFeedback atReadFeedback(uint base, uint index, uint stride, bool validate) {
    uint raw = at[base + index * stride];
    uint packedLight = validate ? atValidateFeedbackLight(raw) : raw;
    float weight = uintBitsToFloat(at[base + index * stride + 1u]);
    return (packedLight & AT_LIGHT_ID_MASK) != AT_NONE && !isnan(weight) && !isinf(weight) && weight > 0.0
        ? AtFeedback(packedLight, weight) : atEmptyFeedback();
}

#if defined(LUMINA_NEE_AT_PREP) || defined(LUMINA_NEE_AT_WRITE_FEEDBACK)
void atWriteFeedback(uint base, uint index, uint stride, AtFeedback r) {
    at[base + index * stride] = r.light;
    at[base + index * stride + 1u] = floatBitsToUint(r.weight);
}
#endif

bool atReprojectFeedback(ivec2 pixel, float depth, out uint previousIndex) {
    previousIndex = atPixel(pixel);
    if ((at[AT_HISTORY_VALID] & 1u) == 0u || !(depth > 0.0)) return false;
    vec2 ndc = (vec2(pixel) + 0.5) / vec2(atSize()) * 2.0 - 1.0;
    vec4 previous = feedbackReprojection * vec4(ndc, depth, 1.0);
    if (previous.w <= 0.0) return false;
    vec3 clip = previous.xyz / previous.w;
    ivec2 p = ivec2(floor((clip.xy * 0.5 + 0.5) * vec2(atSize())));
    if (any(lessThan(p, ivec2(0))) || any(greaterThanEqual(p, ivec2(atSize())))) return false;
    previousIndex = atPixel(p);
    float historicDepth = atF(at[AT_FEEDBACK_PREV] + previousIndex * 3u + 2u);
    return historicDepth > 0.0 && clip.z > 0.0 && max(historicDepth / clip.z, clip.z / historicDepth) <= 1.5;
}

AtFeedback atReadReprojectedFeedback(ivec2 pixel, float depth, inout uint seed) {
    AtFeedback r = atEmptyFeedback();
    if ((at[AT_HISTORY_VALID] & 1u) == 0u) return r;
    uint previousIndex;
    if (atReprojectFeedback(pixel, depth, previousIndex)) r = atReadFeedback(at[AT_FEEDBACK_PREV], previousIndex, 3u, true);
    uint lowWidth = (at[AT_WIDTH] + 1u) >> 1u;
    AtFeedback low = atReadFeedback(at[AT_LOW_FEEDBACK], uint(pixel.y / 2) * lowWidth + uint(pixel.x / 2), 2u, false);
    atFeedbackAdd(r, low.light, low.weight * AT_HISTORY_DROPOFF, seed);
    r.weight *= AT_HISTORY_DROPOFF;
    return r.weight < AT_MIN_FEEDBACK_WEIGHT ? atEmptyFeedback() : r;
}

uint atTableMaterialTexture(uint texInfo) {
    if ((texInfo & AT_TEX_MATERIAL_TEXTURES) != 0u) return (texInfo & 0x00ffffffu) + 1u;
    return (texInfo & AT_TEX_BLOCK_ATLAS_MATERIAL) != 0u ? LUMINA_BLOCK_ATLAS_TEXTURE_INDEX : LUMINA_NO_MATERIAL_TEXTURE;
}

vec3 atTexelEmission(vec4 texel, vec3 tint, uint materialTexture, vec2 uv, float rawLevel) {
    float level = luminaCombineEmission(rawLevel, luminaSampleHitAtlasEmission(materialTexture, uv, 0.0));
    return luminaHasBrightness(level) ? luminaBlockEmission(texel, tint, level) : vec3(0.0);
}

vec2 atPixelCentreUv(uvec2 pixel, vec2 size) { return (vec2(pixel) + 0.5) / size; }

uint atPackAlias(float prob, uint target) {
    return uint(round(clamp(prob, 0.0, 1.0) * AT_ALIAS_PROB_SCALE)) | (target << 16u);
}

uint atAliasPick(uint tableBase, uint stride, uint count, float u) {
    float scaled = u * float(count);
    uint idx = min(uint(scaled), count - 1u);
    uint packed = at[tableBase + idx * stride];
    float prob = float(packed & 0xffffu) * (1.0 / AT_ALIAS_PROB_SCALE);
    return (scaled - float(idx)) < prob ? idx : (packed >> 16u);
}

uint atCdfSearch(uint base, uint stride, uint count, float target) {
    uint lo = 0u, hi = count - 1u;
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        if (atF(base + mid * stride) <= target) lo = mid + 1u;
        else hi = mid;
    }
    return lo;
}


#endif
