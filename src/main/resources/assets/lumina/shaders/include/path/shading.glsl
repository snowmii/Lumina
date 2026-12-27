#ifndef LUMINA_PATH_SHADING_GLSL
#define LUMINA_PATH_SHADING_GLSL

#include "path/russian_roulette.glsl"
#include "light/sampling.glsl"
#include "light/irradiance_cache.glsl"
#include "path/pass.glsl"
#include "material/dielectric.glsl"

const ivec2 NO_PIXEL = ivec2(0xFFFF);

struct PathRay {
    vec3 origin, dir, throughput;
    float coneWidth, coneSpread, remaining, bsdfPdf;
    /** How far the ray has come through glass and water since the surface that scattered it. */
    float scatterDistance;
    bool inMedium;
    uint seed, lightCell, lightLevel;
    int hop, diffuseEvents;
};

struct ShadowRay {
    vec3 origin, reach, unshadowed, reflected, taught;
    float listRatio, searchRatio;
    bool inMedium, inWater, distant;
    bool teachesList, listed;
    uint cell, listSlot, packedLight;
};

struct TeachSample {
    uint slot;
    uint cell;
    float pdf;
    vec3 trans;
};

float coneSpreadGrowth(float scatterPdf) {
    return scatterPdf > 0.0 ? 2.0 * inversesqrt(PI * scatterPdf) : 0.0;
}

bool scatter(
    Surface s, uint cell, bool exitsRelief, bool sampledLights, float footprint, int bounceLimit,
    bool primarySurface, inout PathRay r, out BsdfSample bs, out vec3 scatterWeight
) {
    scatterWeight = vec3(0.0);
    bs = sampleBsdf(
        s.material, s.shadingNormal, s.geometricNormal, s.outgoing,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, r.seed
    );
    if (!(bs.pdf > 0.0)) {
        PATH_NOTE(pathScatterEnd = PATH_END_NO_DIRECTION);
        return false;
    }
    scatterWeight = bs.f * abs(dot(s.shadingNormal, bs.direction)) / bs.pdf;
    r.throughput *= scatterWeight;
    if (!aliveThroughput(r.throughput)) {
        PATH_NOTE(pathScatterEnd = PATH_END_DARK);
        return false;
    }
    PATH_NOTE(pathScatterKind = bs.exactDelta ? PATH_EVENT_MIRROR : (bs.specular ? PATH_EVENT_ROUGH_SPECULAR : PATH_EVENT_DIFFUSE));
    if (!bs.specular) r.diffuseEvents++;
    r.origin = exitsRelief ? s.position : offsetRayOrigin(s.position, s.geometricNormal, bs.direction);
    r.dir = bs.direction;
    r.coneWidth = footprint;
    r.coneSpread += coneSpreadGrowth(bs.exactDelta ? 0.0 : bs.pdf);
    r.hop++;
    r.bsdfPdf = sampledLights ? bs.pdf : 0.0;
    r.scatterDistance = 0.0;
    r.lightCell = cell;
    r.lightLevel = s.lightLevel;
    return true;
}

bool prepareShadowRay(
    Surface s, uint cell, bool trainSlot, int bounceLimit, bool primarySurface,
    inout PathRay r, out ShadowRay sh
) {
    LightSample ch;
    bool ok = chooseLight(cell, s.lightLevel, s.position, s.shadingNormal, s.geometricNormal, s.material, r.remaining, ch, r.seed);
    bool listed = ch.listSlot != CELL_LIST_SLOT_NONE;
    bool teachesList = cell != CELL_NONE && (trainSlot || !ch.fromCell);
    if (teachesList && listed) stageListedLightTry(cell, ch.listSlot);
    if (!ch.fromCell) stageExploreTry(cell);
    if (!ok) return false;

    float lightPdf = ch.pickPdf * ch.solidAnglePdf;
    vec3 scattering = evalLightScattering(
        s.material, s.shadingNormal, s.outgoing, ch.direction,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, lightPdf
    );
    float cosL = abs(dot(s.shadingNormal, ch.direction));
    float invLightPdf = cosL / max(lightPdf, 1.0e-30);
    vec3 contrib = ch.emitted * scattering * invLightPdf;
    STEP_LAP(STEP_CONTRIBUTION);

    float q = diffuseDirectionPdf(s.material, dot(s.shadingNormal, ch.direction));
    float irrDen = max(lightPdf + q, 1.0e-30);
    float listDen = max(ch.solidAnglePdf + q, 1.0e-30);
    float gainFromSearchingMore = (1.0 - ch.listShare) * sqrt(max(lightPdf - q, 0.0) / irrDen);
    vec3 offset = rayOffset(s.geometricNormal, ch.direction);
    sh = ShadowRay(
        s.position + offset,
        ch.reach - offset,
        r.throughput * contrib,
        contrib,
        teachesList ? ch.emitted * (PI * q / irrDen) : vec3(0.0),
        irrDen / listDen,
        gainFromSearchingMore,
        r.inMedium,
        s.submerged,
        ch.light < AT_FIRST_SURFACE,
        teachesList,
        listed,
        cell,
        listed ? ch.listSlot : 0u,
        packCellLightId(ch.light)
    );
    STEP_LAP(STEP_PREPARE_TAIL);
    return true;
}

TeachSample noTeach() {
    return TeachSample(TEACH_NONE, CELL_NONE, 0.0, vec3(0.0));
}

uint teachWord(uint stride, uint slot) {
    return ARGS_WORDS * stride + TEACH_TABLE_WORD + slot * TEACH_WORDS;
}

TeachSample loadTeach(uint stride, uint slot) {
    uint base = teachWord(stride, slot);
    vec2 bluePdf = unpackHalf2x16(primaryHits[base + 1u]);
    return TeachSample(slot, primaryHits[base + 2u], bluePdf.y, vec3(unpackHalf2x16(primaryHits[base]), bluePdf.x));
}

void storeTeach(uint stride, TeachSample t) {
    uint base = teachWord(stride, t.slot);
    vec3 trans = clamp(t.trans, vec3(0.0), vec3(HALF_MAX));
    primaryHits[base] = packHalf2x16(trans.rg);
    primaryHits[base + 1u] = packHalf2x16(vec2(trans.b, t.pdf));
    primaryHits[base + 2u] = t.cell;
}

uint claimTeachSlot(uint stride) {
    uint capacity = (stride / uint(lightParams.y + 1)) * uint(lightParams.z + 1);
    uvec4 ballot = subgroupBallot(true);
    uint count = subgroupBallotBitCount(ballot);
    uint base = subgroupElect() ? atomicAdd(primaryHits[ARGS_WORDS * stride + TEACH_COUNT_WORD], count) : 0u;
    uint slot = subgroupBroadcastFirst(base) + subgroupBallotExclusiveBitCount(ballot);
    return slot < capacity ? slot : TEACH_NONE;
}

bool beginTeach(uint cell, bool scattered, float pdf, uint stride, out TeachSample t) {
    t = noTeach();
    uint slot = claimTeachSlot(stride);
    if (slot == TEACH_NONE) return false;
    t.cell = cell;
    if (scattered && pdf > 0.0) {
        t = TeachSample(slot, cell, pdf, vec3(1.0));
        storeTeach(stride, t);
    }
    countIrrSample(cell);
    return true;
}

void teachLight(
    TeachSample t, vec3 emitted, float lightPdf, float dirPdf, uint light, uint packedLight
) {
    if (!(t.pdf > 0.0)) return;
    vec3 b = t.trans * (PI * t.pdf / (t.pdf + lightPdf)) * emitted;
    stageIrradiance(t.cell, b);
    uint listSlot;
    cellListPdf(t.cell, light, listSlot);
    if (listSlot == CELL_LIST_SLOT_NONE) {
        float cosL = t.pdf * PI;
        float listY = luminance(emitted * t.trans) * (cosL / max(dirPdf + t.pdf, 1.0e-30));
        stageFoundLight(t.cell, packedLight, listY, 0.0);
    }
}

PathRay loadPathRay(uvec4 w0, uvec4 w1, uvec4 w2, int hop) {
    uint state = w2.x;
    vec2 tpZCone = unpackHalf2x16(w1.z);
    vec2 scattered = unpackScatter(w2.y);
    return PathRay(
        uintBitsToFloat(w0.yzw), decodeOctDirection(w1.x), vec3(unpackHalf2x16(w1.y), tpZCone.x),
        tpZCone.y, unpackHalf2x16(w2.w).x, unpackHalf2x16(w2.z).x,
        (state & CONT_LIGHT_MIS) != 0u ? scattered.x : 0.0, scattered.y,
        (state & CONT_IN_MEDIUM) != 0u, w1.w,
        (state & CONT_HAS_LIGHT_CELL) != 0u ? (state >> CONT_CELL_SHIFT) : CELL_NONE,
        (w2.z >> 16u) & 0xFFu, hop, int((state >> CONT_DIFFUSE_SHIFT) & CONT_DIFFUSE_MASK)
    );
}

TeachSample loadRayTeach(uint stride, uvec4 w2) {
    return (w2.x & CONT_TEACH_BOUNCE) != 0u ? loadTeach(stride, (w2.w >> 16u) | ((w2.z >> 24u) << 16u)) : noTeach();
}

/** Rays aimed at lights start here, so the odds of a chance hit are measured from here too. */
vec3 scatterPoint(PathRay r) {
    return r.origin - r.dir * r.scatterDistance;
}

/** The share of a surface's light that a ray meeting it by chance brings back, next to rays aimed at it. */
vec3 weightedEmission(PathRay r, TeachSample teach, GeometryInfo geom, SceneHit hit, vec3 emission, float coverage) {
    if (!(dot(emission, emission) > 0.0)) return vec3(0.0);
    bool mis = neeEnabled && r.bsdfPdf > 0.0;
    bool teaching = teach.cell != CELL_NONE && teach.pdf > 0.0;
    vec3 seen = emission * coverage;
    if (!mis && !teaching) return seen;
    uint light;
    float dirPdf;
    float lightPdf = hitLightPdf(
        r.lightCell, r.lightLevel, geom, hit.primIndex, hit.bary, emission, r.origin + r.dir * hit.t, scatterPoint(r), light, dirPdf
    );
    if (light == AT_NONE) return vec3(0.0);
    if (!mis) lightPdf = 0.0;
    if (teaching) teachLight(teach, seen, lightPdf, dirPdf, light, packCellLightId(light));
    return mis ? seen * (r.bsdfPdf / (r.bsdfPdf + lightPdf)) : seen;
}

vec3 lightPassedThrough(PathRay r, TeachSample teach, SceneHit hit) {
    GeometryInfo geom = geometry[hit.geomIndex];
    bool submerged;
    vec3 emission = decodeEmissionOnly(geom, hit.primIndex, hit.bary, submerged);
    vec3 absorbed = r.inMedium ? waterBeerLambert(hit.t) : vec3(1.0);
    teach.trans *= absorbed;
    float alpha = surfaceAlpha(loadTriangleRecord(geom, hit.primIndex), true, hit.bary);
    return absorbed * weightedEmission(r, teach, geom, hit, emission, alpha);
}

bool scattersMostlyDiffuse(Surface s) {
    return diffuseSpecularMix(s.material, dot(s.shadingNormal, s.outgoing), false) >= IRR_MIN_DIFFUSE_SHARE;
}

Material whiteDiffuse(float transmissionWeight) {
    return Material(vec3(1.0), vec3(0.0), 1.0, 1.0, transmissionWeight);
}

vec3 cacheReflectance(Material m) {
    return m.specularF0 + (1.0 - m.specularF0) * m.diffuseAlbedo * m.diffuseWeight;
}

vec3 liftOffReliefFace(TriangleRecord rec, vec3 entry, vec3 dir) {
    vec3 n = decodeOctDirection(rec.frame.x);
    vec3 faceN = faceforward(n, dir, n);
    return offsetRayOrigin(entry, faceN, faceN);
}

void applyParticleSurface(GeometryInfo geom, uint flags, float emStr, inout Surface s) {
    if (!geometryIsIndexed(geom)) return;
    if ((featureMaterialFlags(flags) & GEOM_PARTICLE) == 0u) return;
    s.geometricNormal = vec3(0.0, 1.0, 0.0);
    s.shadingNormal = vec3(0.0, 1.0, 0.0);
    s.outgoing.y = abs(s.outgoing.y);
    s.material.specularF0 = vec3(0.0);
    if (emStr <= EMISSION_MIN) s.material.transmissionWeight = 1.0;
}

bool vertexSamplesLights(Surface s, int hop, bool primarySurface) {
    return neeEnabled && (lightParams.x & 1) != 0 && !isExactDelta(s.material)
        && (primarySurface || (bounceNee && hop <= lightParams.z));
}

#ifdef LUMINA_RT_RAYGEN
vec3 weightedSky(PathRay r, TeachSample teach) {
    vec3 env = skyEnvironment(r.dir);
    vec3 sun = sunRadiance(r.dir);
    vec3 moon = moonRadiance(r.dir);
    bool mis = neeEnabled && r.bsdfPdf > 0.0;
    bool teaching = teach.cell != CELL_NONE && teach.pdf > 0.0;
    if (!mis && !teaching) return env + sun + moon;

    float cPower = atTotalCelestialPower();
    float exposure = max(cameraOffset.w, 0.0);
    ivec3 hitSection = atHitSection(scatterPoint(r));
    uint localCount = uint(bitCount(atLookupSectionHash(hitSection).x));
    float lShare = cellListShare(r.lightCell);
    bool hasSun = any(greaterThan(sun, vec3(0.0)));
    bool hasMoon = !hasSun && any(greaterThan(moon, vec3(0.0)));

    vec3 result = vec3(0.0);
    for (uint i = 0u; i < (hasSun || hasMoon ? 2u : 1u); ++i) {
        uint light = i == 0u ? atSkyOctant(r.dir) : (hasSun ? AT_SUN : AT_MOON);
        vec3 emitted = i == 0u ? env : (hasSun ? sun : moon);
        float dirPdf = i == 0u ? atSkyDirectionPdf(r.dir) : atDiscPdf();
        float lightPdf = mis
            ? dirPdf * pickLightPdf(r.lightCell, lShare, light, atExploreLightPdf(light, hitSection, localCount, cPower, exposure, r.lightLevel))
            : 0.0;
        if (teaching) teachLight(teach, emitted, lightPdf, dirPdf, light, packCellLightId(light));
        result += emitted * (mis ? r.bsdfPdf / (r.bsdfPdf + lightPdf) : 1.0);
    }
    return result;
}

void accumulatePixelRadiance(ivec2 pixel, ivec2 size, uint stride, vec3 radiance) {
    if (pixel != NO_PIXEL && debugView() != DEBUG_VIEW_IRRADIANCE_CACHE && debugView() != DEBUG_VIEW_WORLD_GRID
        && finiteVec3(radiance) && dot(radiance, radiance) > 0.0) {
        uint idx = accumBaseU32(stride) + tiledPixelIndex(pixel, size) * 3u;
        atomicAdd(primaryHitsF[idx], radiance.r);
        atomicAdd(primaryHitsF[idx + 1u], radiance.g);
        atomicAdd(primaryHitsF[idx + 2u], radiance.b);
    }
}
#endif

#endif
