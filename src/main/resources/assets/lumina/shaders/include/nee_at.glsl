#ifndef LUMINA_NEE_AT_GLSL
#define LUMINA_NEE_AT_GLSL

#include "nee_at_data.glsl"
#include "nee_at_visibility.glsl"
#include "world_grid.glsl"

struct AtLightSample {
    uint light;
    vec3 direction;
    float distance;
    float radianceOverPdf;
    float effectivePdf;
    float misBasePdf;
    vec3 emitted;
    float solidAnglePdf;
};

struct AtPoint {
    vec3 direction;
    float distance;
    float radianceOverPdf;
    float pdfScale;
    uint table;
    vec2 pixelUv;
};

ivec3 atWorldBlock(vec3 position) { return sceneData.xyz * 16 + ivec3(floor(position)); }

uvec2 atLightKey(uint light) {
    if (light < AT_DISTANT) return uvec2(light, WG_KEY_FIXED);
    uint lb = atLightBase(light);
    uint moving = light >= AT_DISTANT + atHdr(1) ? WG_KEY_MOVING : 0u;
    return uvec2((at[lb] & 0xFFFFu) | (at[lb + 2u] << 16u), (at[lb + 1u] & 0xFFFFu) | WG_KEY_BLOCK | moving);
}

int atUnwrap16(uint packed, int near) { return near + (int((packed - uint(near)) << 16u) >> 16); }

uint atKeyLight(uvec2 key, ivec3 near) {
    if ((key.y & WG_KEY_FIXED) != 0u) return key.x < AT_DISTANT ? key.x : AT_NONE;
    if ((key.y & WG_KEY_BLOCK) == 0u) return AT_NONE;
    bool moving = (key.y & WG_KEY_MOVING) != 0u;
    uint hashBase = atHdr(moving ? 10 : 8);
    if (hashBase == 0u) return AT_NONE;
    uint hashMask = atHdr(moving ? 11 : 9);
    ivec3 block = ivec3(atUnwrap16(key.x, near.x), atUnwrap16(key.y, near.y), atUnwrap16(key.x >> 16u, near.z));
    uint entries = hashBase + hashMask + 1u;
    uint link = at[hashBase + (atHash(block) & hashMask)];
    while (link != 0u) {
        uint e = entries + (link - 1u) * 2u;
        uint blockLight = at[atGroupBase(at[e])];
        link = at[e + 1u];
        uint lb = atHdr(2) + blockLight * AT_LIGHT_WORDS;
        if (ivec3(at[lb], at[lb + 1u], at[lb + 2u]) == block) return AT_DISTANT + blockLight;
    }
    return AT_NONE;
}

int atLocalCount(uint spot, int count) {
    return spot == WG_NONE ? 0 : int(float(count - 1) * WG_LOCAL_RATIO + 0.75);
}

float atSelectionPdf(uint light, uint spot, int count) {
    if (light >= atCount()) return 0.0;
    int localCount = atLocalCount(spot, count);
    float local = localCount > 0 ? float(localCount) * wgLocalPdf(spot, atLightKey(light)) : 0.0;
    return (local + float(count - localCount) * atLightPdf(light)) / float(count);
}

float atEndpointWeight(uint light, float solidAnglePdf, float bsdfPdf, uint spot) {
    if (!(bsdfPdf > 0.0) || light >= atCount() || !atEnabled()) return 1.0;
    float q = atSelectionPdf(light, spot, atCandidateCount()) * solidAnglePdf;
    return bsdfPdf / (bsdfPdf + q);
}

bool atSampleBlockPoint(uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2,
    float exposure, out AtPoint point, inout uint seed) {
    uint lb = atLightBase(light);
    vec3 corner = atBlockCorner(lb);
    vec3 local = position - corner;
    float front = atFrontWeight(lb, local);
    if (!(front > 0.0)) return false;

    float u = luminaNextFloat(seed) * front;
    uint first = atGroupFirst(lb);
    uint gb = 0u;
    for (uint g = 0u; g < atGroupCount(lb); ++g) {
        uint candidate = atGroupBase(first + g);
        if (!atGroupFaces(candidate, local)) continue;
        gb = candidate;
        float w = max(atF(candidate + 3u), 0.0);
        if (u < w) break;
        u -= w;
    }
    float groupWeight = max(atF(gb + 3u), 0.0);
    if (!(groupWeight > 0.0)) return false;

    u = luminaNextFloat(seed) * groupWeight;
    uint quadFirst = at[gb + 1u];
    uint quadCount = at[gb + 2u] & 0x00ffffffu;
    uint qb = atQuadBase(quadFirst);
    for (uint q = 0u; q < quadCount; ++q) {
        uint candidate = atQuadBase(quadFirst + q);
        float w = max(atF(candidate + 16u), 0.0);
        if (w <= 0.0) continue;
        qb = candidate;
        if (u < w) break;
        u -= w;
    }

    uint tableWord = at[qb + 15u];
    uint tb = atTableBase(tableWord & ~AT_LONE_QUAD);
    uint count = at[tb + 10u];
    if (count == 0u) return false;
    uint pool = atHdr(7) + at[tb + 8u] * AT_PIXEL_WORDS;
    float pick = luminaNextFloat(seed);
    uint entry = count <= AT_TRI_ALIAS_MAX
        ? atAliasPick(pool + 1u, AT_PIXEL_WORDS, count, pick)
        : atCdfSearch(pool + 1u, AT_PIXEL_WORDS, count, pick * atF(tb + 9u));
    uint packed = at[pool + entry * AT_PIXEL_WORDS];
    uvec2 pixel = uvec2(packed & 0xffffu, packed >> 16u);
    vec2 size = atTableTextureSize(tb);
    vec2 uv = (vec2(pixel) + vec2(luminaNextFloat(seed), luminaNextFloat(seed))) / size;

    vec2 uv0 = atVec2(qb + 9u), uvE1 = atVec2(qb + 11u), uvE2 = atVec2(qb + 13u);
    vec2 duv = uv - uv0;
    float det = uvE1.x * uvE2.y - uvE1.y * uvE2.x;
    float s = (duv.x * uvE2.y - duv.y * uvE2.x) / det;
    float t = (uvE1.x * duv.y - uvE1.y * duv.x) / det;
    if (!(s >= 0.0 && t >= 0.0 && s <= 1.0 && t <= 1.0)) return false;
    if ((tableWord & AT_LONE_QUAD) != 0u && s + t > 1.0) return false;

    vec3 e1 = atVec(qb + 3u), e2 = atVec(qb + 6u);
    vec3 d = corner + atVec(qb) + e1 * s + e2 * t - position;
    float distance2 = dot(d, d);
    if (distance2 <= 1e-8 || distance2 > maxDist2 || (!backSide && dot(geometricNormal, d) <= 0.0)) return false;
    float invDist = inversesqrt(distance2);
    point.direction = d * invDist;
    point.distance = distance2 * invDist;
    float cosLight = -dot(normalize(cross(e1, e2)), point.direction);
    if (!(cosLight > 0.0)) return false;
    point.radianceOverPdf = exposure * front * cosLight / distance2;
    point.pdfScale = distance2 / (front * cosLight);
    point.table = tb;
    point.pixelUv = atPixelCentreUv(pixel, size);
    return point.radianceOverPdf > 0.0;
}

bool atSamplePoint(uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2,
    float exposure, float sunTarget, out AtPoint point, inout uint seed) {
    point.direction = vec3(0.0);
    point.distance = 0.0;
    point.radianceOverPdf = 0.0;
    point.pdfScale = 0.0;
    point.table = AT_NONE;
    point.pixelUv = vec2(0.0);
    if (light >= AT_DISTANT) {
        if (!(exposure > 0.0)) return false;
        return atSampleBlockPoint(light, position, geometricNormal, backSide, maxDist2, exposure, point, seed);
    }
    if (light == AT_SUN) {
        if (!(sunTarget > 0.0)) return false;
        point.direction = luminaSampleSunDirection(sunDirection.xyz, celestialParams.z, seed);
        point.radianceOverPdf = sunTarget;
        point.pdfScale = atDiscPdf();
    } else if (light == AT_MOON) {
        point.direction = luminaSampleSunDirection(-sunDirection.xyz, celestialParams.z, seed);
        point.pdfScale = atDiscPdf();
        point.radianceOverPdf = luminaLuminance(atMoonRadiance(point.direction)) / point.pdfScale;
    } else {
        float envRadiance = atEnvPatchMaxRadiance(light);
        if (!(envRadiance > 0.0)) return false;
        point.direction = atSquareToSphere(atEnvPatchUv(light, vec2(luminaNextFloat(seed), luminaNextFloat(seed))));
        point.radianceOverPdf = envRadiance / AT_ENV_PATCH_PDF;
        point.pdfScale = AT_ENV_PATCH_PDF;
    }
    return (backSide || dot(geometricNormal, point.direction) > 0.0) && point.radianceOverPdf > 0.0;
}

bool atChooseLight(vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    float remaining, int count, uint spot, out AtLightSample chosen, out float ratio, inout uint seed) {
    chosen.light = AT_NONE;
    chosen.direction = vec3(0.0);
    chosen.distance = 0.0;
    chosen.radianceOverPdf = 0.0;
    chosen.effectivePdf = 0.0;
    chosen.misBasePdf = 0.0;
    chosen.emitted = vec3(0.0);
    chosen.solidAnglePdf = 0.0;
    ratio = 0.0;
    if (!atEnabled() || luminaExactDelta(material) || remaining <= 0.0001 || atHdr(14) == 0u) return false;
    LuminaBsdfVertex bsdfVertex = luminaPrepareBsdfVertex(material, normal, outgoing);
    if (bsdfVertex.pDiffuse <= 0.0 && bsdfVertex.specPdfScale <= 0.0) return false;

    float exposure = max(cameraOffset.w, 0.0);
    float sunTarget = atSunTarget();
    float maxDist = remaining + 0.002;
    float maxDist2 = maxDist * maxDist;
    bool backSide = bsdfVertex.tTrans > 0.0;

    float sum = 0.0, chosenWeight = 0.0;
    uint chosenLight = AT_NONE;
    uint chosenSeed = 0u;
    int globalCount = count - atLocalCount(spot, count);
    ivec3 near = atWorldBlock(position);
    for (int i = 0; i < count; ++i) {
        uint light;
        if (i < globalCount) {
            light = atSampleProxy(luminaNextFloat(seed));
        } else {
            float localPdf;
            light = atKeyLight(wgSampleLocal(spot, luminaNextFloat(seed), localPdf), near);
            if (light >= atCount()) continue;
        }
        float selectionPdf = atSelectionPdf(light, spot, count);
        if (!(selectionPdf > 0.0)) continue;
        uint candidateSeed = seed;
        AtPoint point;
        if (!atSamplePoint(light, position, geometricNormal, backSide, maxDist2, exposure, sunTarget, point, seed)) continue;
        float scatteringPdf = luminaBsdfPdfPrepared(bsdfVertex, normal, outgoing, point.direction);
        if (!(scatteringPdf > 0.0)) continue;
        float weight = point.radianceOverPdf * scatteringPdf / (selectionPdf * float(count));
        if (isnan(weight) || isinf(weight) || !(weight > 0.0)) continue;
        sum += weight;
        if (luminaNextFloat(seed) < weight / sum) {
            chosenLight = light;
            chosenSeed = candidateSeed;
            chosenWeight = weight;
        }
    }
    if (chosenLight == AT_NONE) return false;

    AtPoint point;
    if (!atSamplePoint(chosenLight, position, geometricNormal, backSide, maxDist2, exposure, sunTarget, point, chosenSeed)) {
        return false;
    }
    chosen.light = chosenLight;
    chosen.direction = point.direction;
    chosen.distance = chosenLight >= AT_DISTANT ? point.distance : remaining;
    chosen.radianceOverPdf = point.radianceOverPdf;
    chosen.misBasePdf = atSelectionPdf(chosenLight, spot, count);
    chosen.effectivePdf = chosen.misBasePdf * float(count);
    if (chosenLight >= AT_DISTANT) {
        chosen.emitted = atTableEmission(point.table, point.pixelUv);
        chosen.solidAnglePdf = luminaLuminance(chosen.emitted) * point.pdfScale;
        chosen.emitted *= exposure;
    } else if (chosenLight == AT_MOON) {
        chosen.emitted = atMoonRadiance(chosen.direction);
        chosen.solidAnglePdf = point.pdfScale;
    } else if (chosenLight != AT_SUN) {
        chosen.emitted = atSky(chosen.direction);
        chosen.solidAnglePdf = point.pdfScale;
    } else {
        chosen.emitted = luminaSunDiskRadiance(chosen.direction, sunDirection.xyz, sunTarget, celestialParams.z)
            * luminaCachedCelestialTransmittance(false);
        chosen.solidAnglePdf = point.pdfScale;
    }
    ratio = sum / max(chosenWeight, 1e-30);
    return chosen.solidAnglePdf > 0.0;
}

float atShadowDistance(float distance, float remaining) {
    return min(remaining, max(distance * 0.9995, distance - LUMINA_RAY_ORIGIN_MAX));
}

vec3 atShadowTransmittance(vec3 position, vec3 geometricNormal, AtLightSample chosen, float remaining) {
    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, chosen.direction);
    if (chosen.light < AT_DISTANT) {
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

float atHitPixelLuminance(LuminaBounceHit hit) {
    LuminaGeometryInfo geom = geometry[hit.triangleId.x];
    LuminaTriangleRecord record = luminaLoadTriangleRecord(geom, hit.triangleId.y);
    uint texIndex = (geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u
        ? record.uvFlags.w >> LUMINA_TRI_FEATURE_TEXTURE_SHIFT
        : LUMINA_BLOCK_ATLAS_TEXTURE_INDEX;
    vec2 size = vec2(textureSize(sampler2D(textures[nonuniformEXT(texIndex)], tracerTextureSampler), 0));
    vec2 uv = atPixelCentreUv(uvec2(clamp(floor(hit.uv * size), vec2(0.0), size - 1.0)), size);
    vec4 texel = luminaRecordTexel(geom, record.uvFlags.w, uv, 0.0);
    if (hit.particle) texel.a *= unpackUnorm4x8(record.frame.z).a;
    return luminaLuminance(atTexelEmission(texel, hit.tint, hit.materialTexture, uv, hit.emissionLevel));
}

uint atHitLight(LuminaBounceHit hit, vec3 previous, out float solidAnglePdf) {
    solidAnglePdf = 0.0;
    if (hit.directRadiance) return AT_NONE;
    uint hashBase = hit.blockMaterial ? atHdr(8) : atHdr(10);
    if (hashBase == 0u) return AT_NONE;
    uint hashMask = hit.blockMaterial ? atHdr(9) : atHdr(11);
    ivec3 block = ivec3(floor(hit.position)) + sceneData.xyz * 16;
    uint entries = hashBase + hashMask + 1u;
    uint link = at[hashBase + (atHash(block) & hashMask)];
    vec3 toPrevious = previous - hit.position;
    float distance2 = dot(toPrevious, toPrevious);
    while (link != 0u) {
        uint e = entries + (link - 1u) * 2u;
        uint gb = atGroupBase(at[e]);
        link = at[e + 1u];
        uint blockLight = at[gb];
        uint lb = atHdr(2) + blockLight * AT_LIGHT_WORDS;
        vec3 corner = atBlockCorner(lb);
        vec3 from = previous - corner;
        if (!atGroupFaces(gb, from)) continue;
        vec3 p = hit.position - corner;
        uint quadFirst = at[gb + 1u];
        uint quadCount = at[gb + 2u] & 0x00ffffffu;
        for (uint q = 0u; q < quadCount; ++q) {
            uint qb = atQuadBase(quadFirst + q);
            vec3 e1 = atVec(qb + 3u), e2 = atVec(qb + 6u);
            vec3 n = cross(e1, e2);
            float nn = dot(n, n);
            vec3 rel = p - atVec(qb);
            if (abs(dot(rel, n)) > sqrt(nn) * LUMINA_RAY_ORIGIN_MAX) continue;
            float s = dot(cross(rel, e2), n) / nn;
            float t = dot(cross(e1, rel), n) / nn;
            if (s < 0.0 || t < 0.0 || s > 1.0 || t > 1.0) continue;
            if ((at[qb + 15u] & AT_LONE_QUAD) != 0u && s + t > 1.0) continue;
            float cosLight = dot(n, toPrevious) * inversesqrt(nn * distance2);
            if (!(cosLight > 0.0)) continue;
            float front = atFrontWeight(lb, from);
            if (!(front > 0.0)) return AT_NONE;
            solidAnglePdf = atHitPixelLuminance(hit) / front * distance2 / cosLight;
            return AT_DISTANT + blockLight;
        }
    }
    return AT_NONE;
}

#endif
