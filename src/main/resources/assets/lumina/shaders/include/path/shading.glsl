#ifndef LUMINA_PATH_SHADING_GLSL
#define LUMINA_PATH_SHADING_GLSL

#include "light/sampling.glsl"
#include "path/pass.glsl"
#include "scene/transmission.glsl"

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
    MaterialAtlasInfo matAtlas = loadMaterialAtlasInfo();
    vec2 atlasSize = vec2(textureSize(sampler2D(textures[0], tracerTextureSampler), 0));
    float maxLod = max(min(float(textureQueryLevels(sampler2D(textures[0], tracerTextureSampler)) - 1), matAtlas.maxLod), 0.0);
    return ShadingContext(atlasSize, maxLod, cameraConeSpread(size), matAtlas);
}

struct PathRay {
    vec3 origin, dir, throughput;
    float coneWidth, coneSpread, remaining, bsdfPdf;
    bool inMedium;
    uint seed, lightCell;
    int hop, diffuseEvents;
};

struct ShadowRay {
    vec3 origin, dir, unshadowed, taught;
    float dist;
    bool inMedium, inWater, distant;
    uint teachCell, packedLight;
};

struct TeachSample {
    uint cell;
    float y, pdf;
    vec3 base;
};

float coneSpreadGrowth(float scatterPdf) {
    return scatterPdf > 0.0 ? 2.0 * inversesqrt(PI * scatterPdf) : 0.0;
}

bool scatter(
    Surface s, uint cell, bool exitsRelief, bool sampledLights, float footprint, int bounceLimit,
    bool primarySurface, inout PathRay r, out BsdfSample bs
) {
    bs = sampleBsdf(
        s.material, s.shadingNormal, s.geometricNormal, s.outgoing,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, r.seed
    );
    if (!(bs.pdf > 0.0)) {
        PATH_NOTE(pathScatterEnd = PATH_END_NO_DIRECTION);
        return false;
    }
    r.throughput *= bs.f * abs(dot(s.shadingNormal, bs.direction)) / bs.pdf;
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
    return true;
}

bool teachesBounce(uint cell, BsdfSample bs, vec3 dir) {
    return !bs.specular && bs.diffusePdf > 0.0 && cellFaceCos(cell, dir) > 0.0;
}

bool prepareShadowRay(
    Surface s, uint cell, bool trainSlot, int bounceLimit, bool primarySurface, inout PathRay r, out ShadowRay sh
) {
    LightSample ch;
    if (!chooseLight(cell, s.position, s.shadingNormal, s.geometricNormal, s.material, r.remaining, ch, r.seed)) {
        return false;
    }

    vec2 lobePdf;
    float lightPdf = ch.pickPdf * ch.solidAnglePdf;
    vec3 scattering = evalLightScattering(
        s.material, s.shadingNormal, s.outgoing, ch.direction,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, lightPdf, lobePdf
    );
    vec3 contrib = ch.emitted * scattering * (abs(dot(s.shadingNormal, ch.direction)) / max(lightPdf, 1.0e-30));
    STEP_LAP(STEP_CONTRIBUTION);

    float margin = 10.0 * RAY_ORIGIN_EPSILON;
    uint teachCell = trainSlot ? cell : WORLD_GRID_NONE;
    sh = ShadowRay(
        offsetRayOrigin(s.position, s.geometricNormal, ch.direction),
        ch.direction,
        r.throughput * contrib,
        trainSlot ? ch.emitted * (cellFaceCos(cell, ch.direction) / max(lightPdf + lobePdf.x, 1.0e-30)) : vec3(0.0),
        min(r.remaining, max(ch.distance * (1.0 - margin), ch.distance - margin)),
        r.inMedium || s.submerged,
        s.submerged,
        ch.light < AT_FIRST_DYNAMIC,
        teachCell,
        packCellLightId(ch.light)
    );
    STEP_LAP(STEP_PREPARE_TAIL);
    return true;
}

#ifdef TRACE_PROXIES
const uint SHADOW_INSTANCE_MASK = INSTANCE_MASK_BOUNCE | INSTANCE_MASK_PROXY;
#else
const uint SHADOW_INSTANCE_MASK = INSTANCE_MASK_BOUNCE;
#endif

vec3 traceShadowRay(ShadowRay sh, out float taughtY) {
    taughtY = 0.0;
    vec3 trans = shadowTransmittance(sh.origin, sh.dir, sh.dist, sh.inMedium, sh.inWater, sh.distant, SHADOW_INSTANCE_MASK);
    STEP_LAP(STEP_SHADOW_TRACE);
    if (all(equal(trans, vec3(0.0)))) return vec3(0.0);
    vec3 taught = sh.taught * trans;
    if (sh.teachCell != WORLD_GRID_NONE && finiteVec3(taught)) {
        taughtY = luminance(taught);
        stageIrradiance(sh.teachCell, taught);
        stageCellSample(sh.teachCell, sh.packedLight, taughtY);
    }
    STEP_LAP(STEP_SHADOW_TRAIN);
    return sh.unshadowed * trans;
}

TeachSample noTeach() {
    return TeachSample(WORLD_GRID_NONE, 0.0, 0.0, vec3(0.0));
}

void closeTeach(inout TeachSample t) {
    closeIrradianceSample(t.cell, t.y);
    t.cell = WORLD_GRID_NONE;
}

TeachSample beginTeach(uint cell, float taughtY, bool teachBounce, float pdf, vec3 base) {
    countCellSample(cell);
    TeachSample t = TeachSample(cell, taughtY, pdf, base);
    if (!teachBounce || !(pdf > 0.0)) closeTeach(t);
    return t;
}

void teachAdd(inout TeachSample t, vec3 b) {
    if (!finiteVec3(b)) return;
    stageIrradiance(t.cell, b);
    t.y += luminance(b);
}

vec3 teachIncoming(TeachSample t, vec3 throughput, vec3 dir, float otherPdf) {
    return throughput / max(t.base, vec3(1.0e-30)) * (cellFaceCos(t.cell, dir) / (t.pdf + otherPdf));
}

void teachLight(inout TeachSample t, vec3 throughput, vec3 dir, vec3 emitted, float lightPdf, uint packedLight) {
    vec3 b = teachIncoming(t, throughput, dir, lightPdf) * emitted;
    stageCellSample(t.cell, packedLight, luminance(b));
    teachAdd(t, b);
}

vec3 cacheReflectance(Material m) {
    return m.specularF0 + (1.0 - m.specularF0) * m.diffuseAlbedo * m.diffuseWeight;
}

bool cachesIrradiance(Material m) {
    return m.transmissionWeight <= 0.0 && !isExactDelta(m);
}

bool vertexSamplesLights(Surface s, int hop, bool primarySurface) {
    return neeEnabled && (lightParams.x & 1) != 0 && !isExactDelta(s.material)
        && (primarySurface || (bounceNee && hop <= lightParams.z));
}

#endif
