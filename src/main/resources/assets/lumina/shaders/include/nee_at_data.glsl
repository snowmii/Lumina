#ifndef LUMINA_NEE_AT_DATA_GLSL
#define LUMINA_NEE_AT_DATA_GLSL

layout(std430, set = 0, binding = 25) buffer NeeAtStorage { uint at[]; };

const uint AT_NONE = 0x7fffffffu;
const uint AT_SUN = 0u;
const uint AT_MOON = 1u;
const uint AT_ENV_FIRST = 2u;
const uint AT_ENV_SIDE = 16u;
const uint AT_ENV_COUNT = AT_ENV_SIDE * AT_ENV_SIDE;
const uint AT_DISTANT = AT_ENV_FIRST + AT_ENV_COUNT;
const uint AT_ENV_PATCH_WORDS = 2u;
const float AT_PI = 3.141592653589793;
const float AT_ENV_PATCH_PDF = float(AT_ENV_COUNT) / (4.0 * AT_PI);
const uint AT_TRI_ALIAS_MAX = 256u;
const float AT_ALIAS_PROB_SCALE = 65535.0;

const uint AT_LIGHT_WORDS = 4u;
const uint AT_GROUP_WORDS = 10u;
const uint AT_QUAD_WORDS = 17u;
const uint AT_TABLE_WORDS = 11u;
const uint AT_PIXEL_WORDS = 2u;
const uint AT_AXIS_OTHER = 6u;
const uint AT_LONE_QUAD = 0x80000000u;

const uint AT_TEX_GRAYSCALE = 1u << 24u;
const uint AT_TEX_PARTICLE = 1u << 25u;
const uint AT_TEX_MATERIAL_TEXTURES = 1u << 26u;
const uint AT_TEX_BLOCK_ATLAS_MATERIAL = 1u << 27u;

uint atHdr(uint i) { return at[i]; }
uint atCount() { return atHdr(0); }
bool atEnabled() {
#ifdef LUMINA_NEE_AT_SPECIALIZED
    return (atMode & 1u) != 0u;
#else
    return (lightParams.x & 1) != 0;
#endif
}

uint atEnvPatchBase(uint light) { return atHdr(21) + (light - AT_ENV_FIRST) * AT_ENV_PATCH_WORDS; }
float atEnvPatchWeight(uint light) { return uintBitsToFloat(at[atEnvPatchBase(light)]); }
float atEnvPatchMaxRadiance(uint light) { return uintBitsToFloat(at[atEnvPatchBase(light) + 1u]); }

vec3 atSquareToSphere(vec2 uv) {
    vec2 p = 2.0 * uv - 1.0;
    float sd = 1.0 - abs(p.x) - abs(p.y);
    float r = 1.0 - abs(sd);
    float phi = (r > 0.0 ? (abs(p.y) - abs(p.x)) / r + 1.0 : 1.0) * (AT_PI / 4.0);
    float f = r * sqrt(max(2.0 - r * r, 0.0));
    return vec3((p.x < 0.0 ? -1.0 : 1.0) * cos(phi) * f,
        (sd < 0.0 ? -1.0 : 1.0) * (1.0 - r * r),
        (p.y < 0.0 ? -1.0 : 1.0) * sin(phi) * f);
}

vec2 atSphereToSquare(vec3 d) {
    d = normalize(d);
    float r = sqrt(max(1.0 - abs(d.y), 0.0));
    float phi = atan(abs(d.z), max(abs(d.x), 1e-30));
    float v = r * phi * (2.0 / AT_PI);
    float u = r - v;
    if (d.y < 0.0) { float oldU = u; u = 1.0 - v; v = 1.0 - oldU; }
    return 0.5 + 0.5 * vec2(d.x < 0.0 ? -u : u, d.z < 0.0 ? -v : v);
}

vec2 atEnvPatchUv(uint light, vec2 offset) {
    uint index = light - AT_ENV_FIRST;
    return (vec2(index % AT_ENV_SIDE, index / AT_ENV_SIDE) + offset) / float(AT_ENV_SIDE);
}

uint atEnvironmentLight(vec3 direction) {
    uvec2 p = min(uvec2(atSphereToSquare(direction) * float(AT_ENV_SIDE)), uvec2(AT_ENV_SIDE - 1u));
    return AT_ENV_FIRST + p.x + p.y * AT_ENV_SIDE;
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
    return clamp(lightParams.y, 1, 32);
}

float atF(uint word) { return uintBitsToFloat(at[word]); }
vec3 atVec(uint b) { return vec3(atF(b), atF(b + 1u), atF(b + 2u)); }
vec2 atVec2(uint b) { return vec2(atF(b), atF(b + 1u)); }
uint atHash(ivec3 c) { return uint(c.x) * 73856093u ^ uint(c.y) * 19349663u ^ uint(c.z) * 83492791u; }

uint atLightBase(uint light) { return atHdr(2) + (light - AT_DISTANT) * AT_LIGHT_WORDS; }
uint atGroupBase(uint group) { return atHdr(3) + group * AT_GROUP_WORDS; }
uint atQuadBase(uint quad) { return atHdr(4) + quad * AT_QUAD_WORDS; }
uint atTableBase(uint table) { return atHdr(5) + table * AT_TABLE_WORDS; }
uint atGroupCount(uint lightBase) { return at[lightBase + 3u] >> 29u; }
uint atGroupFirst(uint lightBase) { return at[lightBase + 3u] & 0x1fffffffu; }

vec3 atBlockCorner(uint lightBase) {
    return vec3(ivec3(at[lightBase], at[lightBase + 1u], at[lightBase + 2u]) - sceneData.xyz * 16);
}

float atLightPdf(uint light) {
    return light < atCount() ? max(atF(atHdr(13) + light), 0.0) : 0.0;
}

bool atGroupFaces(uint groupBase, vec3 local) {
    uint axis = at[groupBase + 2u] >> 24u;
    if (axis == AT_AXIS_OTHER) return true;
    uint a = axis >> 1u;
    return (axis & 1u) == 0u ? local[a] > atF(groupBase + 4u + a) : local[a] < atF(groupBase + 7u + a);
}

float atFrontWeight(uint lightBase, vec3 local) {
    float sum = 0.0;
    uint first = atGroupFirst(lightBase);
    for (uint g = 0u; g < atGroupCount(lightBase); ++g) {
        uint gb = atGroupBase(first + g);
        if (atGroupFaces(gb, local)) sum += max(atF(gb + 3u), 0.0);
    }
    return sum;
}

uint atTableMaterialTexture(uint texInfo) {
    if ((texInfo & AT_TEX_MATERIAL_TEXTURES) != 0u) return (texInfo & 0x00ffffffu) + 1u;
    return (texInfo & AT_TEX_BLOCK_ATLAS_MATERIAL) != 0u ? LUMINA_BLOCK_ATLAS_TEXTURE_INDEX : LUMINA_NO_MATERIAL_TEXTURE;
}

vec3 atTexelEmission(vec4 texel, vec3 tint, uint materialTexture, vec2 uv, float rawLevel) {
    float level = luminaCombineEmission(rawLevel, luminaSampleHitAtlasEmission(materialTexture, uv, 0.0));
    return luminaHasBrightness(level) ? luminaBlockEmission(texel, tint, level) : vec3(0.0);
}

vec2 atTableTextureSize(uint tableBase) {
    uint texIndex = at[tableBase] & 0x00ffffffu;
    return vec2(textureSize(sampler2D(textures[nonuniformEXT(texIndex)], tracerTextureSampler), 0));
}

vec3 atTableEmission(uint tableBase, vec2 uv) {
    uint texInfo = at[tableBase];
    vec4 texel = textureLod(sampler2D(textures[nonuniformEXT(texInfo & 0x00ffffffu)], tracerTextureSampler), uv, 0.0);
    if ((texInfo & AT_TEX_GRAYSCALE) != 0u) texel = vec4(vec3(1.0), texel.r);
    vec4 tint = unpackUnorm4x8(at[tableBase + 5u]);
    if ((texInfo & AT_TEX_PARTICLE) != 0u) texel.a *= tint.a;
    if (at[tableBase + 7u] != 0u && !luminaCutoutCovered(texel.a)) return vec3(0.0);
    return atTexelEmission(texel, tint.rgb, atTableMaterialTexture(texInfo), uv, atF(tableBase + 6u));
}

vec2 atPixelCentreUv(uvec2 pixel, vec2 size) { return (vec2(pixel) + 0.5) / size; }

uint atPackAlias(float prob, uint target) {
    return (uint(round(clamp(prob, 0.0, 1.0) * AT_ALIAS_PROB_SCALE)) << 16u) | (target & 0xFFFFu);
}

uint atAliasPick(uint tableBase, uint stride, uint count, float u) {
    float scaled = u * float(count);
    uint idx = min(uint(scaled), count - 1u);
    uint packed = at[tableBase + idx * stride];
    float prob = float(packed >> 16u) * (1.0 / AT_ALIAS_PROB_SCALE);
    return (scaled - float(idx)) < prob ? idx : (packed & 0xFFFFu);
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

uint atSampleProxy(float u) {
    uint total = atHdr(14);
    if (total == 0u) return AT_NONE;
    return at[atHdr(15) + min(uint(u * float(total)), total - 1u)];
}

#endif
