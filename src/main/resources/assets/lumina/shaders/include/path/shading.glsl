#ifndef LUMINA_PATH_SHADING_GLSL
#define LUMINA_PATH_SHADING_GLSL

#include "light/sampling.glsl"
#include "path/pass.glsl"
#include "scene/transmission.glsl"

// Running mean of final radiance per pixel, used for reference (accumulated) rendering.
layout(std430, set = 0, binding = 13) buffer ReferenceStorage {
    vec4 referenceMean[];
};

// Stores the virtual specular hit distance and glass depth used by the denoiser for reflection motion.
void storeSpecularDistance(ivec2 pixel, float hitDistance, float glassDepth) {
    imageStore(specularHitDistance, pixel, vec4(hitDistance, 0.0, glassDepth, 0.0));
}

uint linearPixelIndex(ivec2 pixel, ivec2 size) {
    return uint(pixel.y) * uint(size.x) + uint(pixel.x);
}

// Writes clamped colour to the output image (limited to half-float range).
void storeOutputColor(ivec2 pixel, vec3 color) {
    imageStore(outputColor, pixel, vec4(clamp(color, vec3(0.0), vec3(65504.0)), 1.0));
}

// Per-dispatch constants: atlas size, mip limit, camera cone spread and material atlas info.
struct ShadingContext {
    vec2 blockAtlasSize;
    float maxBlockLod;
    float baseConeSpread;
    MaterialAtlasInfo matAtlas;
};

ShadingContext loadShadingContext(ivec2 size) {
    ShadingContext ctx;
    ctx.blockAtlasSize = vec2(textureSize(sampler2D(textures[0], tracerTextureSampler), 0));
    ctx.matAtlas = loadMaterialAtlasInfo();
    ctx.maxBlockLod = max(
        min(float(textureQueryLevels(sampler2D(textures[0], tracerTextureSampler)) - 1), ctx.matAtlas.maxLod),
        0.0
    );
    ctx.baseConeSpread = cameraConeSpread(size);
    return ctx;
}

struct PathRay {
    vec3 origin;
    vec3 dir;
    vec3 throughput;
    float coneWidth;
    float remaining;
    bool inMedium;
    uint seed;
    int hop;
    int diffuseEvents;
    float bsdfPdf;
    uint lightCell;
};

float maxTraceDistance() {
    return max(traceParams.x, 0.001);
}

CellLookup recordWorldGridVisit(float baseConeSpread, Surface s, inout PathRay r) {
    return lookupCell(
        sceneData.xyz, s.position, s.geometricNormal, cameraEye(), baseConeSpread,
        r.diffuseEvents == 0, r.seed
    );
}

bool scatter(Surface s, uint cell, bool exitsRelief, bool sampledLights, float footprint, int bounceLimit,
             bool primarySurface, inout PathRay r, out bool specular) {
    BsdfSample bs = sampleBsdf(
        s.material, s.shadingNormal, s.geometricNormal, s.outgoing,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, r.seed
    );
    specular = bs.specular;
    if (!(bs.pdf > 0.0)) {
        PATH_NOTE(pathScatterEnd = PATH_END_NO_DIRECTION);
        return false;
    }
    r.throughput *= bs.f * abs(dot(s.shadingNormal, bs.direction)) / bs.pdf;
    if (!finiteVec3(r.throughput) || max(max(r.throughput.r, r.throughput.g), r.throughput.b) <= 0.0) {
        PATH_NOTE(pathScatterEnd = PATH_END_DARK);
        return false;
    }
    if (r.hop > 0 && !bs.exactDelta && !survivesRussianRoulette(russianRouletteEnabled(), r.throughput, r.seed)) {
        PATH_NOTE(pathScatterEnd = PATH_END_ROULETTE);
        return false;
    }
    PATH_NOTE(pathScatterKind = bs.exactDelta ? PATH_EVENT_MIRROR
        : (bs.specular ? PATH_EVENT_ROUGH_SPECULAR : PATH_EVENT_DIFFUSE));
    if (!bs.specular) {
        r.diffuseEvents++;
    }
    r.origin = exitsRelief ? s.position : offsetRayOrigin(s.position, s.geometricNormal, bs.direction);
    r.dir = bs.direction;
    r.coneWidth = footprint;
    r.hop++;
    r.bsdfPdf = sampledLights ? bs.pdf : 0.0;
    r.lightCell = cell;
    return true;
}

// A light sample at a vertex whose shadow ray is traced after the vertex scatters, so the surface is no longer live
// across the shadow query.
struct ShadowRay {
    vec3 origin;
    vec3 dir;
    float dist;
    bool inMedium;
    vec3 unshadowed;
    vec3 trainingEmission;
    uint cell;
    uint packedLight;
    bool trainSlot;
};

bool prepareShadowRay(
    Surface s, CellLookup cells, int bounceLimit, bool primarySurface, inout PathRay r, out ShadowRay shadow
) {
    shadow.trainSlot = cellTrainSlot(r.seed);
    recordCellVisit(cells.writeCell, shadow.trainSlot);
    STEP_LAP(STEP_VISIT);
    LightSample chosen;
    bool hasLight = chooseLight(
        cells.readCell, s.position, s.shadingNormal, s.geometricNormal, s.material, r.remaining, chosen, r.seed
    );
    if (!hasLight) return false;
    int diffuseRemaining = diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents;
    float bsdfPdf;
    vec3 contribution = lightContribution(
        chosen, s.material, s.shadingNormal, s.outgoing, diffuseRemaining, bounceLimit - r.hop, primarySurface, bsdfPdf
    );
    STEP_LAP(STEP_CONTRIBUTION);
    float lightPdf = chosen.pickPdf * chosen.solidAnglePdf;
    shadow.origin = offsetRayOrigin(s.position, s.geometricNormal, chosen.direction);
    shadow.dir = chosen.direction;
    shadow.dist = shadowDistance(chosen.distance, r.remaining);
    shadow.inMedium = r.inMedium;
    shadow.unshadowed = r.throughput * contribution;
    shadow.trainingEmission = chosen.emitted
        * (abs(dot(s.geometricNormal, chosen.direction)) / max(lightPdf + bsdfPdf, 1.0e-30));
    shadow.cell = cells.writeCell;
    shadow.packedLight = packCellLightId(chosen.light);
    STEP_LAP(STEP_PREPARE_TAIL);
    return true;
}

vec3 traceShadowRay(ShadowRay shadow) {
    vec3 transmittance = shadowTransmittance(
        shadow.origin, shadow.dir, shadow.dist, shadow.inMedium, INSTANCE_MASK_BOUNCE
    );
    STEP_LAP(STEP_SHADOW_TRACE);
    if (all(equal(transmittance, vec3(0.0)))) return vec3(0.0);
    stageCellSample(
        shadow.cell, shadow.packedLight, luminance(shadow.trainingEmission * transmittance), shadow.trainSlot
    );
    STEP_LAP(STEP_SHADOW_TRAIN);
    return shadow.unshadowed * transmittance;
}

bool vertexSamplesLights(Surface s, int hop, bool primarySurface) {
    return neeEnabled && (lightParams.x & 1) != 0 && !isExactDelta(s.material)
        && (primarySurface || (bounceNee && hop <= lightParams.z));
}

#endif
