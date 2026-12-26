#ifndef LUMINA_LIGHT_CATALOG_GLSL
#define LUMINA_LIGHT_CATALOG_GLSL

#include "core/math.glsl"

#ifndef AT_STORAGE_ACCESS
#define AT_STORAGE_ACCESS readonly
#endif
layout(std430, set = 0, binding = 25) AT_STORAGE_ACCESS buffer NeeAtStorage { uint at[]; };

const uint AT_LIGHTS = 0u, AT_QUADS = 1u, AT_PIXELS = 2u, AT_BAKES = 3u;
const uint AT_ACTIVE = 4u, AT_DIRTY = 5u, AT_PREFIX = 6u, AT_GROUPS = 7u, AT_SKY = 8u, AT_SECTION_MAP = 9u;
const uint AT_SECTION_HASH = 10u, AT_SECTIONS = 11u, AT_SECTION_LIGHTS = 12u, AT_SECTION_PREFIX = 13u, AT_DIRTY_SECTIONS = 14u, AT_SIDES = 15u;
const uint AT_COUNT = 16u, AT_BAKE_COUNT = 17u, AT_DIRTY_COUNT = 18u, AT_ID_END = 19u;
const uint AT_SECTION_HASH_MASK = 21u, AT_WEIGHT_TOTAL = 22u, AT_DIRTY_SECTION_COUNT = 23u;

const uint AT_LIGHT_ID_MASK = 0xfffffu, AT_NONE = AT_LIGHT_ID_MASK;
const uint AT_SUN = 0u, AT_MOON = 1u, AT_SKY_FIRST = 2u, AT_OCTANTS = 8u;
const uvec2 AT_SKY_GRID = uvec2(4u, 8u);
const uint AT_PATCHES_PER_OCTANT = 32u, AT_FIRST_SURFACE = 10u;
const float AT_PATCH_SOLID_ANGLE = (4.0 * PI) / 256.0, AT_ALIAS_PROB_SCALE = 65535.0;
const uint AT_ALIAS_CAPACITY = 256u, AT_LIGHT_WORDS = 8u, AT_QUAD_WORDS = 16u, AT_SIDE_WORDS = 4u;
const uint AT_PIXEL_WORDS = 3u, AT_PIXEL_HEADER_WORDS = 2u * AT_PIXEL_WORDS;
const uint AT_BAKE_WORDS = 9u, AT_PATCH_WORDS = 2u, AT_SKY_TOTAL = 10u + 256u * 2u;
const uint AT_LONE = 1u << 4u, AT_HAS_PIXELS = 1u << 6u, AT_TILES_SHIFT = 7u, AT_TILES_MASK = 511u, AT_GENERATION_MASK = 0xfffu;

float atF(uint word) { return uintBitsToFloat(at[word]); }
const float AT_FLUX_EXPONENT = 0.8;

float atCelestialPower(uint light) { return atF(at[AT_SKY] + light); }
uint atQuadBase(uint quad) { return at[AT_QUADS] + quad * AT_QUAD_WORDS; }
uint atSideBase(uint side) { return at[AT_SIDES] + side * AT_SIDE_WORDS; }
float atLightFlux(uint lightBase) { return atF(lightBase + 5u); }
float atTypicalFlux() { return pow(atF(AT_WEIGHT_TOTAL) / float(at[AT_COUNT]), 1.0 / AT_FLUX_EXPONENT); }
float atQuadLevel(uint flags) { return unpackHalf2x16(flags).y; }
uint atQuadTiles(uint flags) { return ((flags >> AT_TILES_SHIFT) & AT_TILES_MASK) + 1u; }
uint atLightGeneration(uint lightBase) { return at[lightBase + 4u] & AT_GENERATION_MASK; }

uint atSkyOctant(vec3 d) {
    return AT_SKY_FIRST + (d.x < 0.0 ? 1u : 0u) + (d.y < 0.0 ? 2u : 0u) + (d.z < 0.0 ? 4u : 0u);
}

uint atSkyPatchBase(uint light) {
    return at[AT_SKY] + AT_FIRST_SURFACE + (light - AT_SKY_FIRST) * (AT_PATCHES_PER_OCTANT * AT_PATCH_WORDS);
}

vec3 atSkyPatchDirection(uint light, uint patchIndex, vec2 offset) {
    vec2 uv = (vec2(patchIndex & 3u, patchIndex >> 2u) + offset) / vec2(AT_SKY_GRID);
    uint signs = light - AT_SKY_FIRST;
    float sinT = sqrt(max(uv.x * (2.0 - uv.x), 0.0)), phi = uv.y * (PI * 0.5);
    return vec3(cos(phi) * sinT, 1.0 - uv.x, sin(phi) * sinT)
        * mix(vec3(1.0), vec3(-1.0), notEqual(uvec3(signs) & uvec3(1u, 2u, 4u), uvec3(0u)));
}

uint atLightBase(uint light) {
    return at[AT_LIGHTS] + (light - AT_FIRST_SURFACE) * AT_LIGHT_WORDS;
}

bool atLightInRange(uint light) {
    return light >= AT_FIRST_SURFACE && light < at[AT_ID_END];
}

vec3 atUnpackRgb9e5(uint rgb) {
    return vec3(rgb & 0x1ffu, (rgb >> 9u) & 0x1ffu, (rgb >> 18u) & 0x1ffu) * exp2(float(rgb >> 27u) - 24.0);
}

uint atPackAlias(float prob, uint target) {
    return uint(round(clamp(prob, 0.0, 1.0) * AT_ALIAS_PROB_SCALE)) | (target << 16u);
}

uint atAliasPick(uint tableBase, uint stride, uint count, float u) {
    float scaled = u * float(count);
    uint idx = min(uint(scaled), count - 1u), entry = at[tableBase + idx * stride];
    return (scaled - float(idx)) < float(entry & 0xffffu) * (1.0 / AT_ALIAS_PROB_SCALE) ? idx : (entry >> 16u);
}

uvec2 atPackSectionKey(ivec3 s) {
    uint x = uint(s.x) & 0x3FFFFFu;
    uint y = uint(s.y) & 0xFFFu;
    uint z = uint(s.z) & 0x3FFFFFu;
    return uvec2((x << 10u) | ((y & 0x1FFu) << 1u) | 1u, (z << 3u) | (y >> 9u));
}

#endif
