#ifndef LUMINA_NEE_AT_DATA_GLSL
#define LUMINA_NEE_AT_DATA_GLSL

// NEE-AT: RTXPT's discrete sampling proxies, not a radiance or world-space light-list cache.
// Header offsets match NeeAtLights; triangle records match NeeAtCatalog.
layout(std430, set = 0, binding = 25) buffer NeeAtStorage { uint at[]; };
#ifdef LUMINA_NEE_AT_PACK_SAMPLES
layout(std430, set = 0, binding = 23) writeonly buffer NeeAtSamples { vec4 atSamples[]; };
#else
layout(std430, set = 0, binding = 23) readonly restrict buffer NeeAtSamples { vec4 atSamples[]; };
#endif
const uint AT_NONE = 0x7fffffffu;
const uint AT_COHERENT = 0x80000000u;
const uint AT_ENV_COUNT = 88u;
const uint AT_DISTANT = AT_ENV_COUNT + 1u;
const float AT_PI = 3.141592653589793;
const float AT_SUN_FLOOR = 0.15; // minimum baseline share of the sun while it is up
const float AT_SKY_FLOOR = 0.10; // minimum baseline share of all sky quads together

#ifdef LUMINA_TAKER_SHARED_AT_CACHE
shared uint atHeaderShared[32];
shared uvec2 atEnvLeafShared[AT_ENV_COUNT];
shared vec2 atSunShared; // x: sun candidate target, y: sun cone PDF; both frame constant
// The (jittered) 8x8 light tiles an 8x8 workgroup touches: at most 2x2, 128 entries each.
// atLocalPdf's binary search otherwise chains seven dependent global loads per BSDF-hit MIS weight.
shared uint atTileShared[512];
float atSunPdfDirect();
float atSunTargetDirect();
ivec2 atJitter();
bool atTilesShared(); // false in a pass whose workgroups hold scattered pixels
uvec2 atTileBase() {
    return uvec2(max(ivec2(gl_WorkGroupID.xy * gl_WorkGroupSize.xy) + atJitter(), ivec2(0))) / 8u;
}
void atInitSharedCache(uint lane) {
    if (lane < 32u) {
        atHeaderShared[lane] = at[lane];
    }
    if (lane == 32u) {
        atSunShared = vec2(atSunTargetDirect(), atSunPdfDirect());
    }
    uint envBase = at[21];
    if (lane < AT_ENV_COUNT) {
        uint b0 = envBase + lane * 8u;
        atEnvLeafShared[lane] = uvec2(at[b0], at[b0 + 5u]);
    }
    if (lane + 64u < AT_ENV_COUNT) {
        uint idx = lane + 64u;
        uint b1 = envBase + idx * 8u;
        atEnvLeafShared[idx] = uvec2(at[b1], at[b1 + 5u]);
    }
    uvec2 base = atTileBase(), last = (uvec2(at[16], at[17]) + 6u) / 8u;
    for (uint i = lane; atTilesShared() && i < 512u; i += gl_WorkGroupSize.x * gl_WorkGroupSize.y) {
        uvec2 p = min(base + uvec2((i >> 7u) & 1u, i >> 8u), last);
        atTileShared[i] = at[at[14] + (p.y * at[15] + p.x) * 128u + (i & 127u)];
    }
    barrier();
}
uint atHdr(uint i) { return atHeaderShared[i]; }
uvec2 atEnvLeaf(uint envIndex) { return atEnvLeafShared[envIndex]; }
float atSunTarget() { return atSunShared.x; }
float atSunPdf() { return atSunShared.y; }
#else
uint atHdr(uint i) { return at[i]; }
uvec2 atEnvLeaf(uint envIndex) {
    uint b = at[21] + envIndex * 8u;
    return uvec2(at[b], at[b + 5u]);
}
#endif

uint atCount() { return atHdr(0); }
uvec2 atSize() { return uvec2(atHdr(16), atHdr(17)); }
uint atPixel(ivec2 p) { return uint(p.y) * atHdr(16) + uint(p.x); }
float atDropoff() { return uintBitsToFloat(uint(lightParams.w)); }
bool atEnabled() {
#ifdef LUMINA_NEE_AT_SPECIALIZED
    return (atMode & 1u) != 0u;
#else
    return (lightParams.x & 1) != 0;
#endif
}
float atLocalRatio() { return float(uint(lightParams.z) & 255u) / 100.0; }
float atGlobalFeedback() { return float((uint(lightParams.z) >> 8u) & 255u) / 100.0; }

// Equal-area octahedral mapping, the same measure RTXPT uses for its environment quads.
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

uvec3 atNode(uint nodeBits) { return uvec3(1u << (nodeBits >> 28u), (nodeBits >> 14u) & 16383u, nodeBits & 16383u); }
uint atPackNode(uvec3 n) { return (uint(findMSB(n.x)) << 28u) | (n.y << 14u) | n.z; }
uint atEnvironmentLight(vec3 direction) {
    uvec2 p = min(uvec2(atSphereToSquare(direction) * 64.0), uvec2(63));
    return at[atHdr(22) + p.y * 64u + p.x];
}

vec3 atSky(vec3 direction) {
    vec3 scattering = luminaCachedSkyRadiance(direction, sunDirection.xyz);
    vec3 moon = luminaAtmosphereDisks(direction, sunDirection.xyz, 0.0, -sunDirection.xyz,
        celestialParams.y, celestialParams.z);
    return scattering + moon;
}

float atSunPdfDirect() {
    float h = sin(max(celestialParams.z, 1e-5) * 0.5);
    return 1.0 / max(4.0 * AT_PI * h * h, 1e-12);
}
#ifndef LUMINA_TAKER_SHARED_AT_CACHE
float atSunPdf() { return atSunPdfDirect(); }
#endif
float atGlobalPdf(uint light) {
    uint total = atHdr(7);
    return light < atCount() && total > 0u ? float(at[atHdr(4) + light]) / float(total) : 0.0;
}
// Proxy entries are (light, proxy count) pairs, so a pick and its PDF are two adjacent loads.
uvec2 atSampleGlobalProxy(float rnd) {
    uint total = atHdr(7);
    uint b = atHdr(6) + min(uint(rnd * float(total)), total - 1u) * 2u;
    return uvec2(at[b], at[b + 1u]);
}
uint atSampleGlobal(float rnd) { return atSampleGlobalProxy(rnd).x; }

// A new sky partition remaps old quad indices by the old quad's centre, as in RTXPT's environment history map.
// On the frame a rebuilt catalog arrives, at[28] maps old triangle indices to new ones (NeeAtCatalog.remap).
uint atRemap(uint raw) {
    uint light = raw & ~AT_COHERENT;
    if (light >= AT_DISTANT && atHdr(28) != 0u) {
        uint old = light - AT_DISTANT;
        light = old < atHdr(29) ? at[atHdr(28) + old] : AT_NONE;
    }
    if (light >= atCount()) return AT_NONE;
    if (light > 0u && light < AT_DISTANT) {
        uvec3 n = atNode(at[atHdr(23) + light - 1u]);
        light = atEnvironmentLight(atSquareToSphere((vec2(n.yz) + 0.5) / float(n.x)));
    }
    return light | (raw & AT_COHERENT);
}

ivec2 atJitter() {
    uint h = luminaWangHash(uint(samplingInfo.y) ^ 0xefa917u);
    return ivec2(h & 7u, (h >> 3u) & 7u);
}
#ifdef LUMINA_TAKER_SHARED_AT_CACHE
// A tile is its offset in atTileShared.
uint atTile(ivec2 pixel) {
    uvec2 p = uvec2(max(pixel + atJitter(), ivec2(0))) / 8u;
    if (!atTilesShared()) return atHdr(14) + (p.y * atHdr(15) + p.x) * 128u;
    uvec2 d = p - atTileBase();
    return (d.y * 2u + d.x) * 128u;
}
uint atTileEntry(uint tile, uint i) { return atTilesShared() ? atTileShared[tile + i] : at[tile + i]; }
#else
uint atTile(ivec2 pixel) {
    uvec2 p = uvec2(max(pixel + atJitter(), ivec2(0))) / 8u;
    return atHdr(14) + (p.y * atHdr(15) + p.x) * 128u;
}
uint atTileEntry(uint tile, uint i) { return at[tile + i]; }
#endif
float atLocalPdf(uint tile, uint light) {
    // Sorted 23-bit light indices and exact 9-bit multiplicities: O(log 128), two scalar loads per pick.
    int lo = 0, hi = 127;
    while (lo <= hi) {
        int m = (lo + hi) >> 1;
        uint value = atTileEntry(tile, uint(m));
        uint index = value & 0x7fffffu;
        if (index == light) return float(value >> 23u) * (1.0 / 128.0);
        if (index < light) lo = m + 1; else hi = m - 1;
    }
    return 0.0;
}
uint atSampleLocal(uint tile, float rnd, out float pdf) {
    uint value = atTileEntry(tile, min(uint(rnd * 128.0), 127u));
    pdf = float(value >> 23u) * (1.0 / 128.0);
    return value & 0x7fffffu;
}

int atLocalCount(bool screenCoherent) {
    int count = clamp(lightParams.y, 1, 32);
    return screenCoherent && atHdr(9) != 0u ? clamp(int(round(float(count) * atLocalRatio())), 0, count - 1) : 0;
}
float atSelectionSum(uint light, uint tile, bool localAvailable) {
    return atGlobalPdf(light) + (localAvailable ? atLocalPdf(tile, light) : 0.0);
}

struct AtFeedback { uint light; float weight; };
AtFeedback atEmptyFeedback() { return AtFeedback(AT_NONE, 0.0); }
void atFeedbackAdd(inout AtFeedback r, uint light, float weight, inout uint seed) {
    if (!(weight > 0.0) || isnan(weight) || isinf(weight) || (light & ~AT_COHERENT) >= atCount()) return;
    weight = min(weight, 1e12);
    float total = r.weight + weight;
    if (luminaNextFloat(seed) < weight / total) r.light = light;
    r.weight = min(total, 1e12);
}
AtFeedback atReadFeedback(uint base, uint index, uint stride, bool remap) {
    uint raw = at[base + index * stride];
    return AtFeedback(remap ? atRemap(raw) : raw, uintBitsToFloat(at[base + index * stride + 1u]));
}
void atWriteFeedback(uint base, uint index, uint stride, AtFeedback r) {
    at[base + index * stride] = r.light;
    at[base + index * stride + 1u] = floatBitsToUint(r.weight);
}

uint atHash(ivec3 c) { return uint(c.x) * 73856093u ^ uint(c.y) * 19349663u ^ uint(c.z) * 83492791u; }
uint atTriangleBase(uint light) { return atHdr(1) + (light - AT_DISTANT) * 28u; }
vec3 atVec(uint b) { return vec3(uintBitsToFloat(at[b]), uintBitsToFloat(at[b + 1u]), uintBitsToFloat(at[b + 2u])); }
// Radiance at a triangle point before block-light intensity: the same per-texel evaluation as a BSDF hit,
// so NEE, its MIS partner and the power bake agree. Barycentric weights uv1 by x and uv2 by y.
vec3 atEmitterRadiance(uint light, vec2 barycentric) {
    uint b = atTriangleBase(light);
    vec2 uv0 = vec2(uintBitsToFloat(at[b + 16u]), uintBitsToFloat(at[b + 17u]));
    vec2 uv1 = vec2(uintBitsToFloat(at[b + 18u]), uintBitsToFloat(at[b + 19u]));
    vec2 uv2 = vec2(uintBitsToFloat(at[b + 20u]), uintBitsToFloat(at[b + 21u]));
    vec2 uv = uv0 * (1.0 - barycentric.x - barycentric.y) + uv1 * barycentric.x + uv2 * barycentric.y;
    float level = luminaResolveEmissionLevel(uintBitsToFloat(at[b + 7u]), uv);
    return luminaBlockEmission(textureLod(blockAtlas, uv, 0.0), unpackUnorm4x8(at[b + 11u]).rgb, level);
}
// Solid-angle pdf of a uniform point on triangle `b` (any-length `normal`), seen along `direction`.
float atTrianglePdf(uint b, vec3 normal, vec3 direction, float distance2) {
    float cosine = -dot(normalize(normal), direction);
    return cosine > 0.0 ? distance2 / max(uintBitsToFloat(at[b + 15u]) * cosine, 1e-20) : 0.0;
}
vec3 atTriangleOrigin(uint b) {
    return vec3(ivec3(at[b], at[b + 1u], at[b + 2u]) - sceneData.xyz) * 16.0 + atVec(b + 4u);
}

// Return the exact light and solid-angle PDF for a BSDF endpoint. Non-catalogued hits retain full emission.
// The cell hash lists every triangle under each block its hits resolve to (NeeAtCatalog.build).
uint atHitLight(LuminaBounceHit hit, vec3 previous, out float solidAnglePdf) {
    solidAnglePdf = 0.0;
    if (!hit.blockMaterial) return AT_NONE;
    ivec3 cell = ivec3(floor(hit.position - normalize(hit.geometricNormal) * 0.01)) + sceneData.xyz * 16;
    vec3 d = hit.position - previous;
    float dist2 = dot(d, d);
    uint entries = atHdr(2) + atHdr(3) + 1u;
    uint link = at[atHdr(2) + (atHash(cell) & atHdr(3))];
    // A block holds a few emissive faces; the bound only guards a corrupt chain.
    for (uint probe = 0u; link != 0u && probe < 64u; ++probe) {
        uint e = entries + (link - 1u) * 2u;
        uint light = AT_DISTANT + at[e] - 1u;
        link = at[e + 1u];
        uint b = atTriangleBase(light);
        vec3 e1 = atVec(b + 8u), e2 = atVec(b + 12u);
        vec3 n = cross(e1, e2);
        vec3 p = hit.position - atTriangleOrigin(b);
        float nn = dot(n, n);
        if (abs(dot(p, n)) > sqrt(nn) * 0.0002) continue;
        float u = dot(cross(p, e2), n) / nn;
        float v = dot(cross(e1, p), n) / nn;
        if (u < -1e-5 || v < -1e-5 || u + v > 1.00001) continue;
        float pdf = atTrianglePdf(b, n, normalize(d), dist2);
        if (pdf <= 0.0) continue;
        solidAnglePdf = pdf;
        return light;
    }
    return AT_NONE;
}

#endif
