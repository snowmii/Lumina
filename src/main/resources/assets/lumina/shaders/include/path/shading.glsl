#ifndef LUMINA_PATH_SHADING_GLSL
#define LUMINA_PATH_SHADING_GLSL

#include "path/russian_roulette.glsl"
#include "light/sampling.glsl"
#include "light/irradiance_cache.glsl"
#include "path/pass.glsl"
#include "material/dielectric.glsl"

struct ShadingContext {
    vec2 blockAtlasSize;
    float maxBlockLod;
    float baseConeSpread;
    MaterialAtlasInfo matAtlas;
};

ShadingContext loadShadingContext(ivec2 size) {
    return ShadingContext(blockAtlasInfo.xy, blockAtlasInfo.z, cameraConeSpread(size), loadMaterialAtlasInfo());
}

const ivec2 NO_PIXEL = ivec2(0xFFFF);

struct PathRay {
    vec3 origin, dir, throughput;
    float coneWidth, coneSpread, remaining, bsdfPdf;
    bool inMedium;
    uint seed, lightCell, lightLevel;
    int hop, diffuseEvents;
};

struct ShadowRay {
    vec3 origin, dir, unshadowed, reflected, taught, listIrr;
    float dist, listRatio;
    bool inMedium, inWater, distant;
    bool listHit, listIsListed, listUnlistedTrain;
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
    r.lightCell = cell;
    r.lightLevel = s.lightLevel;
    return true;
}

bool prepareShadowRay(
    Surface s, uint cell, bool trainSlot, int bounceLimit, bool primarySurface,
    inout PathRay r, out ShadowRay sh
) {
    if (trainSlot) countListSample(cell);

    LightSample ch;
    bool ok = chooseLight(cell, s.lightLevel, s.position, s.shadingNormal, s.geometricNormal, s.material, r.remaining, ch, r.seed);
    if (trainSlot) {
        if (ch.listSlot != CELL_LIST_SLOT_NONE) stageListedLightTry(cell, ch.listSlot);
        if (!ch.fromCell) stageUnlistedTry(cell);
    }
    if (!ok) return false;

    float lightPdf = ch.pickPdf * ch.solidAnglePdf;
    vec3 scattering = evalLightScattering(
        s.material, s.shadingNormal, s.outgoing, ch.direction,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, lightPdf,
        ch.unseen
    );
    float cosL = abs(dot(s.shadingNormal, ch.direction));
    float invLightPdf = cosL / max(lightPdf, 1.0e-30);
    vec3 contrib = ch.emitted * scattering * invLightPdf;
    STEP_LAP(STEP_CONTRIBUTION);

    float q = diffuseDirectionPdf(s.material, dot(s.shadingNormal, ch.direction));
    float rayPdf = ch.unseen ? 0.0 : q;
    float irrDen = max(lightPdf + rayPdf, 1.0e-30);
    float listDen = max(ch.solidAnglePdf + rayPdf, 1.0e-30);
    bool listIsListed = ch.listSlot != CELL_LIST_SLOT_NONE;
    bool fastDiscover = !trainSlot && !listIsListed && ch.listShare > 0.0;
    bool listHit = trainSlot || fastDiscover;
    bool listUnlistedTrain = trainSlot && !ch.fromCell && !listIsListed;
    float margin = 10.0 * RAY_ORIGIN_EPSILON;
    sh = ShadowRay(
        offsetRayOrigin(s.position, s.geometricNormal, ch.direction),
        ch.direction,
        r.throughput * contrib,
        contrib,
        trainSlot ? ch.emitted * (PI * q / irrDen) : vec3(0.0),
        listHit ? ch.emitted * (cosL / listDen) : vec3(0.0),
        min(r.remaining, max(ch.distance * (1.0 - margin), ch.distance - margin)),
        irrDen / listDen,
        r.inMedium,
        s.submerged,
        ch.light < AT_FIRST_SURFACE,
        listHit,
        listIsListed,
        listUnlistedTrain,
        cell,
        listIsListed ? ch.listSlot : 0u,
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
    TeachSample t, vec3 emitted, float lightPdf, float dirPdf, uint light, uint packedLight, bool mis, float bsdfPdf
) {
    if (t.pdf > 0.0) {
        vec3 b = t.trans * (PI * t.pdf / (t.pdf + lightPdf)) * emitted;
        stageIrradiance(t.cell, b);
        if (packedLight != 0u && cellListPdf(t.cell, light) == 0.0) {
            float cosL = t.pdf * PI;
            float listY = luminance(emitted * t.trans) * (cosL / max(dirPdf + t.pdf, 1.0e-30));
            stageDiscoverLight(t.cell, packedLight, listY);
        }
    } else {
        vec3 b = t.trans * PI * emitted * (mis ? bsdfPdf / (bsdfPdf + lightPdf) : 1.0);
        stageIrradiance(t.cell, b);
    }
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

#endif
