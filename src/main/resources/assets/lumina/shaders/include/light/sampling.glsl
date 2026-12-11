#ifndef LUMINA_LIGHT_SAMPLING_GLSL
#define LUMINA_LIGHT_SAMPLING_GLSL

#include "light/catalog.glsl"
#include "light/sky.glsl"
#include "light/world_grid.glsl"
#include "material/surface.glsl"
#include "path/step_timing.glsl"

layout(std430, set = 0, binding = 25) readonly buffer NeeAtRecords { uvec4 at4[]; };

struct LightSample {
    uint light;
    vec3 direction;
    vec3 emitted;
    float distance;
    float pickPdf;
    float solidAnglePdf;
};

float atPatchDirectionPdf(uint light, uint patchIdx) {
    float p = atCelestialPower(light);
    return p > 0.0 ? atF(atSkyPatchBase(light) + patchIdx * AT_PATCH_WORDS + 1u) / p : 0.0;
}

float atSkyDirectionPdf(vec3 d) {
    float az = (d.x == 0.0 && d.z == 0.0) ? 0.0 : atan(abs(d.z), abs(d.x));
    uvec2 idx = min(uvec2(vec2(clamp(1.0 - abs(d.y), 0.0, 1.0), az * (2.0 / PI)) * vec2(AT_SKY_GRID)), AT_SKY_GRID - 1u);
    return atPatchDirectionPdf(atSkyOctant(d), idx.x + idx.y * AT_SKY_GRID.x);
}

float atDiscPdf() {
    return 1.0 / sunDiskSolidAngle();
}

float atTotalCelestialPower() {
    return atF(at[AT_SKY] + AT_SKY_TOTAL);
}

float cellListShare(uint cell) {
    return cell != WORLD_GRID_NONE ? cellShare[cell] : 0.0;
}

float atCelestialShare(float total) {
    if (!(total > 0.0)) return 0.0;
    return at[AT_COUNT] > 0u && atF(AT_WEIGHT_TOTAL) > 0.0 && cameraOffset.w > 0.0 ? 0.5 : 1.0;
}

uint atCdfSearch(uint base, uint stride, uint count, float target) {
    uint lo = 0u;
    uint hi = count - 1u;
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        if (atF(base + mid * stride) <= target) lo = mid + 1u;
        else hi = mid;
    }
    return lo;
}

float atLightPdf(uint light, float total, float celestial) {
    if (light == AT_NONE) return 0.0;
    if (light < AT_FIRST_DYNAMIC) return total > 0.0 ? celestial * atCelestialPower(light) / total : 0.0;
    if (light >= at[AT_ID_END]) return 0.0;
    float wTotal = atF(AT_WEIGHT_TOTAL);
    return wTotal > 0.0 && cameraOffset.w > 0.0 ? (1.0 - celestial) * atF(atLightBase(light) + 6u) / wTotal : 0.0;
}

float pickLightPdf(uint cell, float listShare, uint light, float globalPdf) {
    return listShare * (listShare > 0.0 ? cellListPdf(cell, light) : 0.0) + (1.0 - listShare) * globalPdf;
}

vec3 sampleDiskDirection(vec3 axis, inout uint seed) {
    vec3 u = normalize(axis);
    if (celestialParams.z <= 1.0e-5) return u;
    float sh = sin(0.5 * celestialParams.z);
    float delta = 2.0 * nextFloat(seed) * sh * sh;
    float sinT = sqrt(max(0.0, delta * (2.0 - delta)));
    float phi = 2.0 * PI * nextFloat(seed);
    vec3 t, b;
    orthonormalBasis(u, t, b);
    return normalize(t * (cos(phi) * sinT) + b * (sin(phi) * sinT) + u * (1.0 - delta));
}

bool atSampleBlockPoint(
    uint light, vec3 pos, vec3 geomN, bool backSide, float maxDist2, float exposure,
    inout LightSample s, inout uint seed
) {
    uint lb = atLightBase(light) >> 2u;
    uvec4 head = at4[lb];
    uvec4 tail = at4[lb + 1u];
    float flux = uintBitsToFloat(tail.y);
    if (!(flux > 0.0)) return false;

    vec3 local = pos - vec3(ivec3(head.xyz) - sceneData.xyz * 16);
    uint first = head.w;
    uint count = tail.x >> 16u;
    uint qIdx = count <= AT_ALIAS_CAPACITY
        ? atAliasPick(atQuadBase(first) + 9u, AT_QUAD_WORDS, count, nextFloat(seed))
        : atCdfSearch(atQuadBase(first) + 9u, AT_QUAD_WORDS, count, nextFloat(seed) * flux);

    uint qb = atQuadBase(first + qIdx) >> 2u;
    uvec4 q0 = at4[qb];
    uvec4 q1 = at4[qb + 1u];
    uvec4 q2 = at4[qb + 2u];
    uvec4 q3 = at4[qb + 3u];
    vec3 e1 = uintBitsToFloat(uvec3(q0.w, q1.xy));
    vec3 e2 = uintBitsToFloat(uvec3(q1.zw, q2.x));

    uint pool = at[AT_PIXELS] + q2.z * AT_PIXEL_WORDS;
    uint entries = pool + AT_PIXEL_WORDS;
    uint pixels = q2.w >> 16u;
    float pick = nextFloat(seed);
    uint entry;
    if (pixels <= AT_ALIAS_CAPACITY) {
        entry = atAliasPick(entries + 1u, AT_PIXEL_WORDS, pixels, pick);
    } else {
        float pt = atF(pool + 1u);
        if (!(pt > 0.0)) return false;
        entry = atCdfSearch(entries + 1u, AT_PIXEL_WORDS, at[pool], pick * pt);
    }

    uint pxBits = at[entries + entry * AT_PIXEL_WORDS];
    vec2 px = vec2(pxBits & 0xffffu, pxBits >> 16u) + vec2(nextFloat(seed), nextFloat(seed));
    vec2 ds = unpackHalf2x16(q3.z);
    vec2 dt = unpackHalf2x16(q3.w);
    vec2 st = fma(vec2(px.x), vec2(ds.x, dt.x), fma(vec2(px.y), vec2(ds.y, dt.y), uintBitsToFloat(q3.xy)));
    if (any(lessThan(st, vec2(0.0))) || any(greaterThan(st, vec2(1.0))) || ((q2.w & AT_LONE) != 0u && st.x + st.y > 1.0)) {
        return false;
    }

    vec3 d = uintBitsToFloat(q0.xyz) + e1 * st.x + e2 * st.y - local;
    float dist2 = dot(d, d);
    if (dist2 <= 1.0e-8 || dist2 > maxDist2 || (!backSide && dot(geomN, d) <= 0.0)) return false;

    float invD = inversesqrt(dist2);
    s.direction = d * invD;
    s.distance = dist2 * invD;
    float cosL = -dot(normalize(cross(e1, e2)), s.direction);
    vec3 rawEm = atUnpackRgb9e5(at[entries + entry * AT_PIXEL_WORDS + 2u]);
    float emLum = luminance(rawEm);
    if (!(cosL > 0.0) || !(emLum > 0.0) || !(exposure > 0.0)) return false;

    s.emitted = rawEm * exposure;
    s.solidAnglePdf = emLum * dist2 / (flux * cosL);
    return s.solidAnglePdf > 0.0 && !isinf(s.solidAnglePdf);
}

bool chooseLight(
    uint cell, vec3 pos, vec3 normal, vec3 geomN, Material mat, float remaining,
    out LightSample chosen, inout uint seed
) {
    float exposure = max(cameraOffset.w, 0.0);
    float maxDist = remaining + 2.0 * RAY_ORIGIN_EPSILON;
    bool backSide = mat.transmissionWeight > 0.0;
    float cPower = atTotalCelestialPower();
    float cShare = atCelestialShare(cPower);
    float lShare = cellListShare(cell);
    STEP_LAP(STEP_CHOOSE_SETUP);

    float u = nextFloat(seed);
    float listPdf = 0.0;
    bool fromCell = u < lShare;
    if (fromCell) {
        cellListPick(cell, u / lShare, chosen.light, listPdf);
    } else {
        float ug = (u - lShare) / (1.0 - lShare);
        chosen.light = AT_NONE;
        if (ug < cShare) {
            float target = (ug / cShare) * cPower;
            float sum = 0.0;
            for (uint l = AT_SUN; l < AT_FIRST_DYNAMIC; ++l) {
                float p = atCelestialPower(l);
                if (p > 0.0) {
                    chosen.light = l;
                    sum += p;
                    if (target < sum) break;
                }
            }
        } else {
            uint count = at[AT_COUNT];
            float wTotal = atF(AT_WEIGHT_TOTAL);
            if (count > 0u && wTotal > 0.0 && exposure > 0.0) {
                float target = ((ug - cShare) / (1.0 - cShare)) * wTotal;
                chosen.light = at[at[AT_ACTIVE] + atCdfSearch(at[AT_PREFIX], 1u, count, target)];
            }
        }
    }
    STEP_LAP(STEP_CHOOSE_PICK);
    if (chosen.light == AT_NONE) return false;

    if (!fromCell && lShare > 0.0) listPdf = cellListPdf(cell, chosen.light);
    chosen.pickPdf = lShare * listPdf + (1.0 - lShare) * atLightPdf(chosen.light, cPower, cShare);
    STEP_LAP(STEP_CHOOSE_PDF);
    if (!(chosen.pickPdf > 0.0)) return false;

    bool ok;
    if (chosen.light >= AT_FIRST_DYNAMIC) {
        ok = atSampleBlockPoint(chosen.light, pos, geomN, backSide, maxDist * maxDist, exposure, chosen, seed);
    } else {
        chosen.distance = remaining;
        if (chosen.light <= AT_MOON) {
            chosen.direction = sampleDiskDirection(chosen.light == AT_SUN ? sunDirection.xyz : -sunDirection.xyz, seed);
            chosen.solidAnglePdf = atDiscPdf();
            chosen.emitted = chosen.light == AT_SUN ? sunRadiance(chosen.direction) : moonRadiance(chosen.direction);
            ok = chosen.solidAnglePdf > 0.0 && any(greaterThan(chosen.emitted, vec3(0.0)));
        } else {
            uint pi = atAliasPick(atSkyPatchBase(chosen.light), AT_PATCH_WORDS, AT_PATCHES_PER_OCTANT, nextFloat(seed));
            chosen.direction = atSkyPatchDirection(chosen.light, pi, vec2(nextFloat(seed), nextFloat(seed)));
            chosen.solidAnglePdf = atPatchDirectionPdf(chosen.light, pi);
            chosen.emitted = skyEnvironment(chosen.direction);
            ok = chosen.solidAnglePdf > 0.0 && atCelestialPower(chosen.light) > 0.0;
        }
        ok = ok && (backSide || dot(geomN, chosen.direction) > 0.0);
    }
    if (!ok) return false;
    STEP_LAP(STEP_CHOOSE_POINT);
    if (!bsdfDirectionValid(mat, normal, geomN, chosen.direction)) return false;
    STEP_LAP(STEP_CHOOSE_POINT_CHECK);
    STEP_LAP(STEP_CHOOSE_EMITTED);
    return true;
}

uint packCellLightId(uint light) {
    if (light < AT_FIRST_DYNAMIC) return light + 1u;
    if (!atLightInRange(light)) return 0u;
    return (light + 1u) | (atLightGeneration(atLightBase(light)) << CELL_GEN_SHIFT);
}

float hitLightPdf(
    uint cell, GeometryInfo geom, uint prim, vec2 bary, vec3 hitPos, vec3 prev,
    vec2 blockAtlasSize, float maxBlockLod, MaterialAtlasInfo matAtlas, out uint hitLight
) {
    hitLight = AT_NONE;
    TriangleRecord rec = loadTriangleRecord(geom, prim);
    uint ordinal = rec.frame.w >> 16u;
    if (ordinal == 0u) return 0.0;

    uint light = geom.lightBase != 0u ? geom.lightBase + ordinal - 1u : ordinal;
    hitLight = light;
    float cPower = atTotalCelestialPower();
    float flux = atLightFlux(atLightBase(light));
    float pickPdf = pickLightPdf(cell, cellListShare(cell), light, atLightPdf(light, cPower, atCelestialShare(cPower)));
    vec3 toPrev = prev - hitPos;
    float dist2 = dot(toPrev, toPrev);
    float cosL = dot(decodeOctDirection(rec.frame.x), toPrev) * inversesqrt(dist2);
    if (!(pickPdf > 0.0) || !(flux > 0.0) || !(cosL > 0.0)) return 0.0;

    bool submerged;
    vec3 em = decodeEmissionOnly(geom, prim, bary, vec3(0.0), 0.0, blockAtlasSize, maxBlockLod, matAtlas, true, submerged);
    float emLum = luminance(em) / cameraOffset.w;
    return pickPdf * emLum / flux * dist2 / cosL;
}

#endif
