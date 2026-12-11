#ifndef LUMINA_LIGHT_SAMPLING_GLSL
#define LUMINA_LIGHT_SAMPLING_GLSL

#include "light/catalog.glsl"
#include "light/sky.glsl"
#include "light/world_grid.glsl"
#include "material/surface.glsl"
#include "path/step_timing.glsl"

// The catalog read 16 bytes at a time: light and quad records start on 4-word boundaries.
layout(std430, set = 0, binding = 25) readonly buffer NeeAtRecords { uvec4 at4[]; };

const float SHADOW_ENDPOINT_MARGIN = 10.0 * RAY_ORIGIN_EPSILON;

float atPatchDirectionPdf(uint light, uint patchIndex) {
    float power = atCelestialPower(light);
    return power > 0.0 ? atF(atSkyPatchBase(light) + patchIndex * AT_PATCH_WORDS + 1u) / power : 0.0;
}

float atSkyDirectionPdf(vec3 direction) {
    float azimuth = direction.x != 0.0
        ? atan(abs(direction.z), abs(direction.x))
        : (direction.z != 0.0 ? 0.5 * PI : 0.0);
    vec2 uv = vec2(clamp(1.0 - abs(direction.y), 0.0, 1.0), azimuth * (2.0 / PI));
    uvec2 patchIndex = min(uvec2(uv * vec2(AT_SKY_GRID)), AT_SKY_GRID - 1u);
    return atPatchDirectionPdf(atSkyOctant(direction), patchIndex.x + patchIndex.y * AT_SKY_GRID.x);
}

float atDiscPdf() {
    return 1.0 / sunDiskSolidAngle();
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

float atTotalCelestialPower() {
    return atF(at[AT_SKY] + AT_SKY_TOTAL);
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

struct LightPoint {
    vec3 direction;
    float distance;
    float radianceOverPdf;
    uint packedEmitted;
    float solidAnglePdf;
};

struct LightSample {
    uint light;
    vec3 direction;
    float distance;
    float pickPdf;
    vec3 emitted;
    float solidAnglePdf;
};

// Picks a quad of the light (alias table up to AT_ALIAS_CAPACITY quads, else a search of the running flux) and a
// glowing pixel on it (alias table up to AT_ALIAS_CAPACITY pixels, a block table then a table within the block up to
// AT_BLOCKED_PIXELS, else a search of the pool's running luminance).
bool atSampleBlockPoint(
    uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2, float exposure,
    out LightPoint point, inout uint seed
) {
    uint lb = atLightBase(light) >> 2u;
    uvec4 head = at4[lb];
    uvec4 tail = at4[lb + 1u];
    float flux = uintBitsToFloat(tail.y);
    if (!(flux > 0.0)) return false;
    vec3 local = position - vec3(ivec3(head.xyz) - sceneData.xyz * 16);
    uint first = head.w;
    uint count = tail.x >> 16u;
    uint quadIndex = count <= AT_ALIAS_CAPACITY
        ? atAliasPick(atQuadBase(first) + 9u, AT_QUAD_WORDS, count, nextFloat(seed))
        : atCdfSearch(atQuadBase(first) + 9u, AT_QUAD_WORDS, count,
            min(nextFloat(seed) * flux, uintBitsToFloat(floatBitsToUint(flux) - 1u)));
    uint qb = atQuadBase(first + quadIndex) >> 2u;
    uvec4 q0 = at4[qb], q1 = at4[qb + 1u], q2 = at4[qb + 2u], q3 = at4[qb + 3u];
    vec3 origin = uintBitsToFloat(q0.xyz);
    vec3 e1 = uintBitsToFloat(uvec3(q0.w, q1.xy));
    vec3 e2 = uintBitsToFloat(uvec3(q1.zw, q2.x));
    uint pool = at[AT_PIXELS] + q2.z * AT_PIXEL_WORDS;
    uint entries = pool + AT_PIXEL_WORDS;
    uint pixels = q2.w >> 16u;
    float pick = nextFloat(seed);
    uint entry;
    if (pixels <= AT_ALIAS_CAPACITY) {
        entry = atAliasPick(entries + 1u, AT_PIXEL_WORDS, pixels, pick);
    } else if (pixels <= AT_BLOCKED_PIXELS) {
        uint blocks = (pixels + AT_PIXEL_BLOCK - 1u) / AT_PIXEL_BLOCK;
        uint blockStart = atAliasPick(entries + pixels * AT_PIXEL_WORDS, AT_PIXEL_WORDS, blocks, pick) * AT_PIXEL_BLOCK;
        entry = blockStart + atAliasPick(
            entries + blockStart * AT_PIXEL_WORDS + 1u, AT_PIXEL_WORDS, min(AT_PIXEL_BLOCK, pixels - blockStart),
            nextFloat(seed)
        );
    } else {
        float poolTotal = atF(pool + 1u);
        if (!(poolTotal > 0.0)) return false;
        entry = atCdfSearch(entries + 1u, AT_PIXEL_WORDS, at[pool], pick * poolTotal);
    }
    uint pixelBits = at[entries + entry * AT_PIXEL_WORDS];
    vec2 pixel = vec2(pixelBits & 0xffffu, pixelBits >> 16u) + vec2(nextFloat(seed), nextFloat(seed));
    vec2 ds = unpackHalf2x16(q3.z), dt = unpackHalf2x16(q3.w);
    vec2 st0 = uintBitsToFloat(q3.xy);
    vec2 st = fma(vec2(pixel.x), vec2(ds.x, dt.x), fma(vec2(pixel.y), vec2(ds.y, dt.y), st0));
    if (any(lessThan(st, vec2(0.0))) || any(greaterThan(st, vec2(1.0)))) return false;
    if ((q2.w & AT_LONE) != 0u && st.x + st.y > 1.0) return false;

    vec3 d = origin + e1 * st.x + e2 * st.y - local;
    float distance2 = dot(d, d);
    if (distance2 <= 1.0e-8 || distance2 > maxDist2 || (!backSide && dot(geometricNormal, d) <= 0.0)) return false;
    float invDist = inversesqrt(distance2);
    point.direction = d * invDist;
    point.distance = distance2 * invDist;
    float cosLight = -dot(normalize(cross(e1, e2)), point.direction);
    if (!(cosLight > 0.0)) return false;
    uint packedRgb = at[entries + entry * AT_PIXEL_WORDS + 2u];
    float emittedLuminance = luminance(atUnpackRgb9e5(packedRgb));
    if (!(emittedLuminance > 0.0)) return false;
    point.packedEmitted = packedRgb;
    point.solidAnglePdf = emittedLuminance * distance2 / (flux * cosLight);
    point.radianceOverPdf = exposure * flux * cosLight / distance2;
    return point.radianceOverPdf > 0.0;
}

vec3 atCelestialRadiance(uint light, vec3 direction) {
    if (light == AT_SUN) return sunRadiance(direction);
    return light == AT_MOON ? moonRadiance(direction) : skyEnvironment(direction);
}

vec3 sampleDiskDirection(vec3 axis, inout uint seed) {
    float diskRadius = celestialParams.z;
    vec3 unitAxis = normalize(axis);
    if (diskRadius <= 1.0e-5) return unitAxis;
    float sinHalf = sin(0.5 * diskRadius);
    float delta = 2.0 * nextFloat(seed) * sinHalf * sinHalf;
    float sinTheta = sqrt(max(0.0, delta * (2.0 - delta)));
    float phi = 2.0 * PI * nextFloat(seed);
    vec3 t, b;
    orthonormalBasis(unitAxis, t, b);
    return normalize(t * (cos(phi) * sinTheta) + b * (sin(phi) * sinTheta) + unitAxis * (1.0 - delta));
}

bool atSamplePoint(
    uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2, float exposure,
    out LightPoint point, inout uint seed
) {
    if (light >= AT_FIRST_DYNAMIC) {
        return atSampleBlockPoint(light, position, geometricNormal, backSide, maxDist2, exposure, point, seed);
    }
    point.packedEmitted = 0u;
    point.distance = 0.0;
    if (light == AT_SUN || light == AT_MOON) {
        point.direction = sampleDiskDirection(light == AT_SUN ? sunDirection.xyz : -sunDirection.xyz, seed);
        point.solidAnglePdf = atDiscPdf();
        point.radianceOverPdf = luminance(atCelestialRadiance(light, point.direction)) / point.solidAnglePdf;
    } else {
        uint patchIndex = atAliasPick(atSkyPatchBase(light), AT_PATCH_WORDS, AT_PATCHES_PER_OCTANT, nextFloat(seed));
        point.direction = atSkyPatchDirection(light, patchIndex, vec2(nextFloat(seed), nextFloat(seed)));
        point.solidAnglePdf = atPatchDirectionPdf(light, patchIndex);
        point.radianceOverPdf = atCelestialPower(light);
    }
    return point.solidAnglePdf > 0.0 && point.radianceOverPdf > 0.0
        && (backSide || dot(geometricNormal, point.direction) > 0.0);
}

float cellListShare(uint cell) {
    return cell != WORLD_GRID_NONE ? clamp(cellShare[cell], 0.0, 1.0) : 0.0;
}

float pickLightPdf(uint cell, float listShare, uint light, float globalPdf) {
    float listPdf = listShare > 0.0 ? cellListPdf(cell, light) : 0.0;
    return listShare * listPdf + (1.0 - listShare) * globalPdf;
}

float globalLightPdf(uint light) {
    float celestialPower = atTotalCelestialPower();
    return atLightPdf(light, celestialPower, atCelestialShare(celestialPower));
}

bool chooseLight(
    uint cell, vec3 position, vec3 normal, vec3 geometricNormal, Material mat, float remaining,
    out LightSample chosen, inout uint seed
) {
    float exposure = max(cameraOffset.w, 0.0);
    float maxDist = remaining + 2.0 * RAY_ORIGIN_EPSILON;
    bool backSide = mat.transmissionWeight > 0.0;
    float celestialPower = atTotalCelestialPower();
    float celestialShare = atCelestialShare(celestialPower);
    float listShare = cellListShare(cell);
    STEP_LAP(STEP_CHOOSE_SETUP);

    float u = nextFloat(seed);
    bool fromCellList = u < listShare;
    float listPdf = 0.0;
    if (fromCellList) {
        cellListPick(cell, u / listShare, chosen.light, listPdf);
    } else {
        chosen.light = atSelectLight((u - listShare) / (1.0 - listShare), celestialPower, celestialShare);
    }
    STEP_LAP(STEP_CHOOSE_PICK);
    if (chosen.light == AT_NONE) return false;
    if (!fromCellList && listShare > 0.0) listPdf = cellListPdf(cell, chosen.light);
    chosen.pickPdf = listShare * listPdf + (1.0 - listShare) * atLightPdf(chosen.light, celestialPower, celestialShare);
    chosen.solidAnglePdf = 0.0;
    STEP_LAP(STEP_CHOOSE_PDF);
    if (!(chosen.pickPdf > 0.0)) return false;
    LightPoint point;
    bool sampled = atSamplePoint(chosen.light, position, geometricNormal, backSide, maxDist * maxDist, exposure, point, seed);
    if (!sampled) return false;
    STEP_LAP(STEP_CHOOSE_POINT);
    bool valid = bsdfDirectionValid(mat, normal, geometricNormal, point.direction);
    if (!valid) return false;
    STEP_LAP(STEP_CHOOSE_POINT_CHECK);
    chosen.direction = point.direction;
    chosen.distance = chosen.light >= AT_FIRST_DYNAMIC ? point.distance : remaining;
    chosen.emitted = chosen.light >= AT_FIRST_DYNAMIC
        ? atUnpackRgb9e5(point.packedEmitted) * exposure
        : atCelestialRadiance(chosen.light, point.direction);
    chosen.solidAnglePdf = point.solidAnglePdf;
    STEP_LAP(STEP_CHOOSE_EMITTED);
    return true;
}

bool cellLearnsLight(uint light) {
    return light < AT_FIRST_DYNAMIC || (light >= AT_FIRST_STATIC && light < at[AT_ID_END]);
}

uint packCellLightId(uint light) {
    if (!cellLearnsLight(light)) return 0u;
    uint id = light + 1u;
    if (light < AT_FIRST_DYNAMIC) return id;
    return id | (atLightGeneration(atLightBase(light)) << CELL_GEN_SHIFT);
}

float shadowDistance(float distance, float remaining) {
    return min(remaining, max(distance * (1.0 - SHADOW_ENDPOINT_MARGIN), distance - SHADOW_ENDPOINT_MARGIN));
}

vec3 lightContribution(
    LightSample chosen, Material mat, vec3 normal, vec3 outgoing,
    int diffuseRemaining, int bouncesRemaining, bool primarySurface, out float bsdfPdf
) {
    BsdfLobes lobes;
    BsdfDensity density = bsdfDensity(
        mat, normal, outgoing, chosen.direction, diffuseRemaining, bouncesRemaining, primarySurface, lobes
    );
    bsdfPdf = bsdfDensityTotal(density);
    float lightPdf = chosen.pickPdf * chosen.solidAnglePdf;
    vec3 scattering = lightScattering(lobes, density, lightPdf);
    float coefficient = 1.0 / max(lightPdf, 1.0e-30);
    float cosine = abs(dot(normal, chosen.direction));
    return chosen.emitted * scattering * (coefficient * cosine);
}

float hitLightPdf(
    uint cell, GeometryInfo geom, uint prim, vec2 bary, vec3 hitPosition, vec3 previous,
    vec2 blockAtlasSize, float maxBlockLod, MaterialAtlasInfo matAtlas, out uint hitLight
) {
    hitLight = AT_NONE;
    TriangleRecord rec = loadTriangleRecord(geom, prim);
    uint ordinal = rec.frame.w >> 16u;
    if (ordinal == 0u) return 0.0;
    uint light = geom.lightBase != 0u ? geom.lightBase + ordinal - 1u : ordinal;
    hitLight = light;
    float pickPdf = pickLightPdf(cell, cellListShare(cell), light, globalLightPdf(light));
    if (!(pickPdf > 0.0)) return 0.0;
    float flux = atLightFlux(atLightBase(light));
    vec3 toPrevious = previous - hitPosition;
    float distance2 = dot(toPrevious, toPrevious);
    float cosLight = dot(decodeOctDirection(rec.frame.x), toPrevious) * inversesqrt(distance2);
    if (!(flux > 0.0) || !(cosLight > 0.0)) return 0.0;
    bool submerged;
    float emittedLuminance = luminance(decodeEmissionOnly(
        geom, prim, bary, vec3(0.0), 0.0, blockAtlasSize, maxBlockLod, matAtlas, true, submerged
    )) / cameraOffset.w;
    return pickPdf * emittedLuminance / flux * distance2 / cosLight;
}

#endif
