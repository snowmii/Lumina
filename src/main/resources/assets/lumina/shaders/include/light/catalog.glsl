#ifndef LUMINA_LIGHT_CATALOG_GLSL
#define LUMINA_LIGHT_CATALOG_GLSL

#include "core/math.glsl"

// Light catalog: static and dynamic block emitters (quads with per-pixel emission tables), sky patches, sun and moon.
// Readers see it readonly; the passes that build it define AT_STORAGE_ACCESS as coherent.
#ifndef AT_STORAGE_ACCESS
#define AT_STORAGE_ACCESS readonly
#endif
layout(std430, set = 0, binding = 25) AT_STORAGE_ACCESS buffer NeeAtStorage { uint at[]; };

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
const uint AT_SKY = 11u;
const uint AT_COUNT = 12u;
const uint AT_BAKE_COUNT = 13u;
const uint AT_DIRTY_COUNT = 14u;
const uint AT_ID_END = 15u;
const uint AT_PROXY_TOTAL = 16u;

const uint AT_LIGHT_ID_MASK = 0xfffffu;
const uint AT_NONE = AT_LIGHT_ID_MASK;
const uint AT_SUN = 0u;
const uint AT_MOON = 1u;
const uint AT_SKY_FIRST = 2u;
const uint AT_OCTANTS = 1u << 3u;
const uvec2 AT_SKY_GRID = uvec2(4u, 8u);
const uint AT_PATCHES_PER_OCTANT = AT_SKY_GRID.x * AT_SKY_GRID.y;
const uint AT_FIRST_DYNAMIC = AT_SKY_FIRST + AT_OCTANTS;
const uint AT_FIRST_STATIC = 1u << 15u;
const float AT_PATCH_SOLID_ANGLE = (4.0 * PI) / float(AT_OCTANTS * AT_PATCHES_PER_OCTANT);
const uint AT_ALIAS_CAPACITY = 256u;
// Pixels per second-level alias table of a sprite too large for one table.
const uint AT_PIXEL_BLOCK = 64u;
const uint AT_BLOCKED_PIXELS = AT_ALIAS_CAPACITY * AT_PIXEL_BLOCK;
const float AT_ALIAS_PROB_SCALE = 65535.0;

const uint AT_LIGHT_WORDS = 8u;
const uint AT_QUAD_WORDS = 16u;
const uint AT_PIXEL_WORDS = 3u;
const uint AT_BAKE_WORDS = 9u;
const uint AT_PATCH_WORDS = 2u;
// Word after the sky patches holding the summed power of sun, moon and sky.
const uint AT_SKY_TOTAL = AT_FIRST_DYNAMIC + AT_OCTANTS * AT_PATCHES_PER_OCTANT * AT_PATCH_WORDS;
const uint AT_LONE = 1u << 4u;
const uint AT_HAS_PIXELS = 1u << 6u;
const uint AT_GENERATION_MASK = 0xfffu;
const uint AT_EXTRA_PROXIES = 8u;

float atF(uint word) { return uintBitsToFloat(at[word]); }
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
    float phi = uv.y * (PI * 0.5);
    return vec3(
        (signs & 1u) == 0u ? cos(phi) * sinTheta : -cos(phi) * sinTheta,
        (signs & 2u) == 0u ? y : -y,
        (signs & 4u) == 0u ? sin(phi) * sinTheta : -sin(phi) * sinTheta
    );
}

float atCelestialPower(uint light) { return atF(at[AT_SKY] + light); }

uint atLightBase(uint light) {
    return light >= AT_FIRST_STATIC ? at[AT_STATIC] + (light - AT_FIRST_STATIC) * AT_LIGHT_WORDS
        : at[AT_DYNAMIC] + (light - AT_FIRST_DYNAMIC) * AT_LIGHT_WORDS;
}
uint atQuadBase(uint quad) { return at[AT_QUADS] + quad * AT_QUAD_WORDS; }

float atLightFlux(uint lightBase) { return atF(lightBase + 5u); }
uint atLightGeneration(uint lightBase) { return at[lightBase + 4u] & AT_GENERATION_MASK; }

vec3 atUnpackRgb9e5(uint rgb) {
    const uint mantissaBits = 9u;
    const int exponentBias = 15;
    const uint mask = (1u << mantissaBits) - 1u;
    vec3 m = vec3(rgb & mask, (rgb >> mantissaBits) & mask, (rgb >> (2u * mantissaBits)) & mask);
    return m * exp2(float(rgb >> (3u * mantissaBits)) - float(exponentBias + int(mantissaBits)));
}

uint atPackAlias(float prob, uint target) {
    return uint(round(clamp(prob, 0.0, 1.0) * AT_ALIAS_PROB_SCALE)) | (target << 16u);
}

uint atAliasPick(uint tableBase, uint stride, uint count, float u) {
    float scaled = u * float(count);
    uint idx = min(uint(scaled), count - 1u);
    uint entry = at[tableBase + idx * stride];
    float prob = float(entry & 0xffffu) * (1.0 / AT_ALIAS_PROB_SCALE);
    return (scaled - float(idx)) < prob ? idx : (entry >> 16u);
}

#endif
