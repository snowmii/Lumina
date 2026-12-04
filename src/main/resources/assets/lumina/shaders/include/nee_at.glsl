#ifndef LUMINA_NEE_AT_GLSL
#define LUMINA_NEE_AT_GLSL

#include "nee_at_data.glsl"
#include "nee_at_visibility.glsl"

struct AtLightSample {
    uint light;
    vec3 direction;
    float distance;
    float effectivePdf;
    float misBasePdf;
    float globalPdf;
    vec3 emitted;
    float solidAnglePdf;
};

struct AtPoint {
    vec3 direction;
    float distance;
    float radianceOverPdf;
    uint packedEmitted;
    float solidAnglePdf;
};

float atEndpointWeight(uint light, float solidAnglePdf, float bsdfPdf, uint tile, float localShare) {
    if (!(bsdfPdf > 0.0) || !(solidAnglePdf > 0.0) || !atEnabled()) return 1.0;
    float total = atTotalCelestialPower();
    float pGlobal = atLightPdf(light, total, atCelestialShare(total));
    float pMix = localShare > 0.0
        ? mix(pGlobal, atLocalPdf(tile, light), localShare)
        : pGlobal;
    float q = pMix * solidAnglePdf;
    return bsdfPdf / max(bsdfPdf + q, 1e-30);
}

bool atSampleBlockPoint(uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2,
    float exposure, out AtPoint point, inout uint seed) {
    uint lb = atLightBase(light);
    vec3 corner = atBlockCorner(lb);
    vec3 local = position - corner;
    uint w12 = at[lb + 12u];
    uint w13 = at[lb + 13u];
    uint w14 = at[lb + 14u];
    uint visMask = 64u;
    if (local.x > float(w12 & 0xffu) * (1.0 / 32.0)) visMask |= 1u;
    if (local.x < float((w12 >> 8u) & 0xffu) * (1.0 / 32.0)) visMask |= 2u;
    if (local.y > float((w12 >> 16u) & 0xffu) * (1.0 / 32.0)) visMask |= 4u;
    if (local.y < float(w12 >> 24u) * (1.0 / 32.0)) visMask |= 8u;
    if (local.z > float(w13 & 0xffu) * (1.0 / 32.0)) visMask |= 16u;
    if (local.z < float((w13 >> 8u) & 0xffu) * (1.0 / 32.0)) visMask |= 32u;

    uint first = at[lb + 3u];
    uint remaining = at[lb + 4u] >> 16u;
    float front = 0.0;
    float classFluxes[AT_CLASS_COUNT];
    uint classStarts[AT_CLASS_COUNT];
    uint classCounts[AT_CLASS_COUNT];
    for (uint face = 0u; face < AT_CLASS_COUNT; ++face) {
        uint count;
        if (face == AT_OTHER) count = remaining;
        else if (face == 0u) count = (w13 >> 16u) & 0xffu;
        else if (face == 1u) count = w13 >> 24u;
        else count = (w14 >> ((face - 2u) * 8u)) & 0xffu;
        float flux = ((visMask & (1u << face)) != 0u && count > 0u) ? atClassFlux(lb, face) : 0.0;
        classFluxes[face] = flux;
        classStarts[face] = first;
        classCounts[face] = count;
        front += flux;
        first += count;
        remaining -= count;
    }
    if (!(front > 0.0)) return false;
    float target = min(luminaNextFloat(seed) * front, uintBitsToFloat(floatBitsToUint(front) - 1u));
    float cumulative = 0.0;
    uint chosenFirst = 0u;
    uint chosenCount = 0u;
    for (uint face = 0u; face < AT_CLASS_COUNT; ++face) {
        cumulative += classFluxes[face];
        if (target < cumulative) {
            chosenFirst = classStarts[face];
            chosenCount = classCounts[face];
            break;
        }
    }
    if (chosenCount == 0u) return false;
    uint qb = chosenCount == 1u
        ? atQuadBase(chosenFirst)
        : atQuadBase(chosenFirst + atAliasPick(atQuadBase(chosenFirst) + 9u, AT_QUAD_WORDS, chosenCount, luminaNextFloat(seed)));
    if (!atHasPixels(qb)) return false;
    uint pool = atPoolBase(qb);
    uint count = at[pool];
    float total = atF(pool + 1u);
    if (!(total > 0.0)) return false;
    uint entries = pool + AT_PIXEL_WORDS;
    float pick = luminaNextFloat(seed);
    uint entry = count <= AT_ALIAS_CAPACITY
        ? atAliasPick(entries + 1u, AT_PIXEL_WORDS, count, pick)
        : atCdfSearch(entries + 1u, AT_PIXEL_WORDS, count, pick * total);
    uint packed = at[entries + entry * AT_PIXEL_WORDS];
    vec2 pixel = vec2(packed & 0xffffu, packed >> 16u) + vec2(luminaNextFloat(seed), luminaNextFloat(seed));
    vec2 ds = unpackHalf2x16(at[qb + 14u]), dt = unpackHalf2x16(at[qb + 15u]);
    vec2 st0 = atVec2(qb + 12u);
    vec2 st = fma(vec2(pixel.x), vec2(ds.x, dt.x), fma(vec2(pixel.y), vec2(ds.y, dt.y), st0));
    if (any(lessThan(st, vec2(0.0))) || any(greaterThan(st, vec2(1.0)))) return false;
    uint flags = at[qb + 11u];
    if ((flags & AT_LONE) != 0u && st.x + st.y > 1.0) return false;
    uvec2 tile = uvec2(flags & AT_TILE_MASK, (flags >> 2u) & AT_TILE_MASK) + 1u;
    if (any(greaterThan(tile, uvec2(1u)))) {
        uvec2 cell = uvec2(luminaNextFloat(seed) * float(tile.x), luminaNextFloat(seed) * float(tile.y));
        st = (vec2(cell) + st) / vec2(tile);
    }

    vec3 e1 = atVec(qb + 3u), e2 = atVec(qb + 6u);
    vec3 d = atVec(qb) + e1 * st.x + e2 * st.y - local;
    float distance2 = dot(d, d);
    if (distance2 <= 1e-8 || distance2 > maxDist2 || (!backSide && dot(geometricNormal, d) <= 0.0)) return false;
    float invDist = inversesqrt(distance2);
    point.direction = d * invDist;
    point.distance = distance2 * invDist;
    float cosLight = -dot(normalize(cross(e1, e2)), point.direction);
    if (!(cosLight > 0.0)) return false;
    uint packedRgb = at[entries + entry * AT_PIXEL_WORDS + 2u];
    float luminance = luminaLuminance(atUnpackRgb9e5(packedRgb));
    if (!(luminance > 0.0)) return false;
    point.packedEmitted = packedRgb;
    point.solidAnglePdf = luminance * distance2 / (front * cosLight);
    point.radianceOverPdf = exposure * front * cosLight / distance2;
    return point.radianceOverPdf > 0.0;
}

vec3 atCelestialRadiance(uint light, vec3 direction, float sunTarget) {
    if (light == AT_SUN) {
        return luminaSunDiskRadiance(direction, sunDirection.xyz, sunTarget, celestialParams.z)
            * luminaCachedCelestialTransmittance(false);
    }
    return light == AT_MOON ? atMoonRadiance(direction) : atSky(direction);
}

bool atSamplePoint(uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2,
    float exposure, float sunTarget, out AtPoint point, inout uint seed) {
    if (light >= AT_FIRST_DYNAMIC) {
        return atSampleBlockPoint(light, position, geometricNormal, backSide, maxDist2, exposure, point, seed);
    }
    point.packedEmitted = 0u;
    point.distance = 0.0;
    if (light == AT_SUN) {
        point.direction = luminaSampleSunDirection(sunDirection.xyz, celestialParams.z, seed);
        point.solidAnglePdf = atDiscPdf();
        point.radianceOverPdf = luminaLuminance(atCelestialRadiance(AT_SUN, point.direction, sunTarget)) / point.solidAnglePdf;
    } else if (light == AT_MOON) {
        point.direction = luminaSampleSunDirection(-sunDirection.xyz, celestialParams.z, seed);
        point.solidAnglePdf = atDiscPdf();
        point.radianceOverPdf = luminaLuminance(atMoonRadiance(point.direction)) / point.solidAnglePdf;
    } else {
        uint patchIndex = atAliasPick(atSkyPatchBase(light), AT_PATCH_WORDS, AT_PATCHES_PER_OCTANT, luminaNextFloat(seed));
        point.direction = atSkyPatchDirection(light, patchIndex, vec2(luminaNextFloat(seed), luminaNextFloat(seed)));
        point.solidAnglePdf = atPatchDirectionPdf(light, patchIndex);
        point.radianceOverPdf = atCelestialPower(light);
    }
    return point.solidAnglePdf > 0.0 && point.radianceOverPdf > 0.0 && (backSide || dot(geometricNormal, point.direction) > 0.0);
}

bool atChooseLight(vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    uint tile, float remaining, int count, int localCount, out AtLightSample chosen, out float ratio, inout uint seed) {
    chosen.light = AT_NONE;
    chosen.direction = vec3(0.0);
    chosen.distance = 0.0;
    chosen.effectivePdf = 0.0;
    chosen.misBasePdf = 0.0;
    chosen.globalPdf = 0.0;
    chosen.emitted = vec3(0.0);
    chosen.solidAnglePdf = 0.0;
    ratio = 0.0;
    if (!atEnabled() || luminaExactDelta(material) || remaining <= 0.0001) return false;
    LuminaBsdfVertex bsdfVertex = luminaPrepareBsdfVertex(material, normal, outgoing);
    if (bsdfVertex.pDiffuse <= 0.0 && bsdfVertex.specPdfScale <= 0.0) return false;

    float exposure = max(cameraOffset.w, 0.0);
    float sunTarget = atSunTarget();
    float maxDist = remaining + 0.002;
    float maxDist2 = maxDist * maxDist;
    bool backSide = bsdfVertex.tTrans > 0.0;

    float celestialPower = atTotalCelestialPower();
    float celestialShare = atCelestialShare(celestialPower);
    int globalCount = count - localCount;
    float nG = float(globalCount);
    float nL = float(localCount);
    float sum = 0.0, chosenWeight = 0.0, chosenQSum = 0.0, chosenGlobalPdf = 0.0;
    uint chosenLight = AT_NONE;
    AtPoint chosenPoint;
    for (int i = 0; i < count; ++i) {
        bool localSource = i >= globalCount;
        uint light;
        float globalPdf;
        float localPdf;
        if (localSource) {
            light = atSampleLocal(tile, luminaNextFloat(seed), localPdf);
            globalPdf = atLightPdf(light, celestialPower, celestialShare);
        } else {
            light = atSelectLight(luminaNextFloat(seed), celestialPower, celestialShare);
            globalPdf = atLightPdf(light, celestialPower, celestialShare);
            localPdf = localCount > 0 ? atLocalPdf(tile, light) : 0.0;
        }
        float qSum = nG * globalPdf + nL * localPdf;
        if (light == AT_NONE || !(qSum > 0.0)) continue;
        AtPoint point;
        if (!atSamplePoint(light, position, geometricNormal, backSide, maxDist2, exposure, sunTarget, point, seed)) continue;
        float scatteringPdf = luminaBsdfPdfPrepared(bsdfVertex, normal, outgoing, point.direction);
        if (!(scatteringPdf > 0.0)) continue;
        float weight = point.radianceOverPdf * scatteringPdf / qSum;
        if (isnan(weight) || isinf(weight) || !(weight > 0.0)) continue;
        sum += weight;
        if (luminaNextFloat(seed) < weight / sum) {
            chosenLight = light;
            chosenWeight = weight;
            chosenQSum = qSum;
            chosenGlobalPdf = globalPdf;
            chosenPoint = point;
        }
    }
    if (chosenLight == AT_NONE) return false;

    chosen.light = chosenLight;
    chosen.direction = chosenPoint.direction;
    chosen.distance = chosenLight >= AT_FIRST_DYNAMIC ? chosenPoint.distance : remaining;
    chosen.effectivePdf = chosenQSum;
    chosen.misBasePdf = chosenQSum / float(count);
    chosen.globalPdf = chosenGlobalPdf;
    chosen.emitted = chosenLight >= AT_FIRST_DYNAMIC
        ? atUnpackRgb9e5(chosenPoint.packedEmitted) * exposure
        : atCelestialRadiance(chosenLight, chosenPoint.direction, sunTarget);
    chosen.solidAnglePdf = chosenPoint.solidAnglePdf;
    ratio = sum / max(chosenWeight, 1e-30);
    return chosen.solidAnglePdf > 0.0;
}

float atShadowDistance(float distance, float remaining) {
    return min(remaining, max(distance * 0.9995, distance - LUMINA_RAY_ORIGIN_MAX));
}

vec3 atShadowTransmittance(vec3 position, vec3 geometricNormal, AtLightSample chosen, float remaining) {
    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, chosen.direction);
    if (chosen.light < AT_FIRST_DYNAMIC) {
        return atTransmittance(origin, chosen.direction, remaining);
    }
    vec3 toTarget = (position + chosen.direction * chosen.distance) - origin;
    float dist = length(toTarget);
    if (dist <= LUMINA_RAY_ORIGIN_EPSILON || dot(toTarget, chosen.direction) <= 0.0) {
        return vec3(1.0);
    }
    return atTransmittance(origin, toTarget / dist, atShadowDistance(dist, remaining));
}

vec3 atShadeChosen(AtLightSample chosen, float ratio, vec3 normal, vec3 geometricNormal, vec3 outgoing,
    LuminaSurface material, bool hasCompetitor, bool diffuseCompetes) {
    if (!luminaBsdfDirectionValid(material, normal, geometricNormal, chosen.direction)) return vec3(0.0);
    LuminaBsdfLobes lobes = luminaEvaluateBsdfLobes(material, normal, outgoing, chosen.direction);
    vec3 scattering = lobes.diffuse + lobes.specular;
    if (chosen.emitted == vec3(0.0) || scattering == vec3(0.0)) return vec3(0.0);
    float misLightPdf = chosen.misBasePdf * chosen.solidAnglePdf;
    float coefficient = ratio / max(chosen.effectivePdf * chosen.solidAnglePdf, 1e-30);
    if (hasCompetitor) {
        if (diffuseCompetes) {
            float competitorPdf = luminaBsdfMixturePdf(material, dot(normal, outgoing), lobes);
            scattering *= misLightPdf / max(misLightPdf + competitorPdf, 1e-30);
        } else {
            float mis = misLightPdf / max(misLightPdf + lobes.specularPdf, 1e-30);
            scattering = lobes.diffuse + lobes.specular * mis;
        }
    }
    return chosen.emitted * scattering * (coefficient * abs(dot(normal, chosen.direction)));
}

float atHitPixelLuminance(LuminaBounceHit hit, LuminaGeometryInfo geom, LuminaTriangleRecord record) {
    bool indexed = (geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u;
    uint texIndex = record.uvFlags.w >> LUMINA_TRI_FEATURE_TEXTURE_SHIFT;
    vec2 size = indexed
        ? vec2(textureSize(sampler2D(textures[nonuniformEXT(texIndex)], tracerTextureSampler), 0))
        : vec2(textureSize(blockAtlas, 0));
    vec2 uv = atPixelCentreUv(uvec2(clamp(floor(hit.uv * size), vec2(0.0), size - 1.0)), size);
    vec4 texel = indexed ? luminaRecordTexel(geom, record.uvFlags.w, uv, 0.0) : textureLod(blockAtlas, uv, 0.0);
    vec4 tint = unpackUnorm4x8(record.frame.z);
    if ((luminaRecordMaterialFlags(geom, record.uvFlags.w) & LUMINA_VERTEX_ALPHA_FLAG) != 0u) texel.a *= tint.a;
    if (luminaRecordLayer(record.uvFlags) == LUMINA_TRI_LAYER_CUTOUT && !luminaCutoutCovered(texel.a)) return 0.0;
    vec3 emission = atTexelEmission(texel, tint.rgb, hit.materialTexture, uv, hit.emissionLevel);
    return luminaLuminance(atUnpackRgb9e5(atPackRgb9e5(emission)));
}

uint atHitLight(LuminaBounceHit hit, vec3 previous, out float solidAnglePdf) {
    solidAnglePdf = 0.0;
    if (hit.directRadiance) return AT_NONE;
    LuminaGeometryInfo geom = geometry[hit.triangleId.x];
    LuminaTriangleRecord record = luminaLoadTriangleRecord(geom, hit.triangleId.y);
    uint ordinal = record.frame.w >> 16u;
    if (ordinal == 0u) return AT_NONE;
    bool indexed = (geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u;
    if (!indexed && geom.lightBase == 0u) return AT_NONE;
    uint light = indexed ? ordinal : geom.lightBase + ordinal - 1u;
    uint base = atLightBase(light);
    float front = atFrontWeight(base, previous - atBlockCorner(base));
    if (!(front > 0.0)) return AT_NONE;
    vec3 toPrevious = previous - hit.position;
    float distance2 = dot(toPrevious, toPrevious);
    float cosLight = dot(luminaDecodeDirection(record.frame.x), toPrevious) * inversesqrt(distance2);
    if (!(cosLight > 0.0)) return AT_NONE;
    solidAnglePdf = atHitPixelLuminance(hit, geom, record) / front * distance2 / cosLight;
    return light;
}

#endif
