#ifndef LUMINA_PATH_SHADING_GLSL
#define LUMINA_PATH_SHADING_GLSL

#include "core/math.glsl"

bool survivesRussianRoulette(bool enabled, inout vec3 tp, inout uint seed) {
    float s = max(max(tp.r, tp.g), tp.b);
    float surv = max(s, 0.05);
    if (!enabled || s >= 1.0) return true;
    if (nextFloat(seed) >= surv) return false;
    tp /= surv;
    return true;
}

#ifndef LUMINA_RR_ONLY
#include "light/sampling.glsl"
#include "path/pass.glsl"
#include "material/dielectric.glsl"

layout(std430, set = 0, binding = 13) buffer ReferenceStorage { vec4 referenceMean[]; };

void storeOutputColor(ivec2 px, vec3 c) {
    imageStore(outputColor, px, vec4(clamp(c, vec3(0.0), vec3(HALF_MAX)), 1.0));
}

uint linearPixelIndex(ivec2 px, ivec2 sz) {
    return uint(px.y) * uint(sz.x) + uint(px.x);
}

struct ShadingContext {
    vec2 blockAtlasSize;
    float maxBlockLod;
    float baseConeSpread;
    MaterialAtlasInfo matAtlas;
};

ShadingContext loadShadingContext(ivec2 size) {
    return ShadingContext(blockAtlasInfo.xy, blockAtlasInfo.z, cameraConeSpread(size), loadMaterialAtlasInfo());
}

struct PathRay {
    vec3 origin, dir, throughput;
    float coneWidth, coneSpread, remaining, bsdfPdf;
    bool inMedium;
    uint seed, lightCell, lightLevel;
    int hop, diffuseEvents;
};

struct ShadowRay {
    vec3 origin, dir, unshadowed, diffuseDirect, taught, listIrr;
    float dist, listRatio, listShare;
    bool inMedium, inWater, distant;
    bool listHit, listIsListed, listUnlistedTrain;
    uint cell, listSlot, packedLight;
};

struct TeachSample {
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

float teachPdf(float cosine) {
    return cosine * INV_PI;
}

bool cachesIrradiance(Material m) {
    return m.transmissionWeight <= 0.0 && !isExactDelta(m);
}

bool prepareShadowRay(
    Surface s, uint readListCell, uint exactCell, bool trainSlot, int bounceLimit, bool primarySurface,
    inout PathRay r, out ShadowRay sh
) {
    bool onOwnList = exactCell != WORLD_GRID_NONE && readListCell == exactCell;
    if (trainSlot && exactCell != WORLD_GRID_NONE) countListSample(exactCell);

    LightSample ch;
    bool ok = chooseLight(readListCell, s.lightLevel, s.position, s.shadingNormal, s.geometricNormal, s.material, r.remaining, ch, r.seed);
    if (trainSlot && onOwnList) {
        if (ch.listSlot != CELL_LIST_SLOT_NONE) stageListedLightTry(exactCell, ch.listSlot);
        if (!ch.fromCell) stageUnlistedTry(exactCell);
    }
    if (!ok) return false;

    vec2 lobePdf;
    vec3 diffuseScattering;
    float lightPdf = ch.pickPdf * ch.solidAnglePdf;
    vec3 scattering = evalLightScattering(
        s.material, s.shadingNormal, s.outgoing, ch.direction,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, lightPdf,
        lobePdf, diffuseScattering
    );
    float cosL = abs(dot(s.shadingNormal, ch.direction));
    float invLightPdf = cosL / max(lightPdf, 1.0e-30);
    vec3 contrib = ch.emitted * scattering * invLightPdf;
    vec3 diffuseContrib = ch.emitted * diffuseScattering * invLightPdf;
    STEP_LAP(STEP_CONTRIBUTION);

    float q = teachPdf(cosL);
    float irrDen = max(lightPdf + q, 1.0e-30);
    float listDen = max(ch.solidAnglePdf + q, 1.0e-30);
    bool listIsListed = ch.listSlot != CELL_LIST_SLOT_NONE;
    bool fastDiscover = !trainSlot && onOwnList && !listIsListed && ch.listShare > 0.0;
    bool listHit = (trainSlot && onOwnList) || fastDiscover;
    bool listUnlistedTrain = trainSlot && onOwnList && !ch.fromCell && !listIsListed;
    float margin = 10.0 * RAY_ORIGIN_EPSILON;
    sh = ShadowRay(
        offsetRayOrigin(s.position, s.geometricNormal, ch.direction),
        ch.direction,
        r.throughput * contrib,
        diffuseContrib,
        trainSlot ? ch.emitted * (cosL / irrDen) : vec3(0.0),
        listHit ? ch.emitted * (cosL / listDen) : vec3(0.0),
        min(r.remaining, max(ch.distance * (1.0 - margin), ch.distance - margin)),
        irrDen / listDen,
        ch.listShare,
        r.inMedium,
        s.submerged,
        ch.light < AT_FIRST_DYNAMIC,
        listHit,
        listIsListed,
        listUnlistedTrain,
        exactCell,
        listIsListed ? ch.listSlot : 0u,
        packCellLightId(ch.light)
    );
    STEP_LAP(STEP_PREPARE_TAIL);
    return true;
}

TeachSample noTeach() {
    return TeachSample(WORLD_GRID_NONE, 0.0, vec3(0.0));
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

vec3 cacheReflectance(Material m) {
    return m.specularF0 + (1.0 - m.specularF0) * m.diffuseAlbedo * m.diffuseWeight;
}

vec3 snapReliefPosition(GeometryInfo geom, uint prim, vec3 pos, vec3 dir) {
    TriangleRecord rec = loadTriangleRecord(geom, prim);
    vec3 rawN = decodeOctDirection(rec.frame.x);
    vec3 lidN = dot(rawN, -dir) >= 0.0 ? rawN : -rawN;
    float h = dot(pos, lidN);
    return offsetRayOrigin(pos + lidN * (round(h + 0.5 * MAX_RELIEF_DEPTH) - h), lidN, lidN);
}

void applyParticleSurface(GeometryInfo geom, uint prim, inout Surface s) {
    if ((geom.flags & GEOM_INDEXED_TEXTURE) == 0u) return;
    uint flags = loadTriangleRecord(geom, prim).uvFlags.w;
    if ((featureMaterialFlags(geom, flags) & GEOM_PARTICLE) == 0u) return;
    s.geometricNormal = vec3(0.0, 1.0, 0.0);
    s.shadingNormal = vec3(0.0, 1.0, 0.0);
    s.outgoing.y = abs(s.outgoing.y);
    s.material.specularF0 = vec3(0.0);
    if (dot(s.emission, s.emission) <= 0.0) s.material.transmissionWeight = 1.0;
}

bool vertexSamplesLights(Surface s, int hop, bool primarySurface) {
    return neeEnabled && (lightParams.x & 1) != 0 && !isExactDelta(s.material)
        && (primarySurface || (bounceNee && hop <= lightParams.z));
}

#endif
#endif
