#ifndef LUMINA_PATH_WAVE_GLSL
#define LUMINA_PATH_WAVE_GLSL

layout(constant_id = 0) const uint atMode = 0u;
const bool rrGuides = (atMode & 2u) != 0u;
const bool reflectionAlways = (atMode & 4u) != 0u;
const bool guideRays = rrGuides && reflectionAlways;
const bool noBounces = (atMode & 512u) != 0u;
const bool bounceNee = (atMode & 1024u) != 0u;
const bool sharcMode = (atMode & 2048u) != 0u;
const bool multiSample = (atMode & 4096u) != 0u;
#define LUMINA_SOLID_DIELECTRICS
#include "include/path_trace_interface.glsl"
#include "include/reference_accumulation.glsl"
layout(push_constant) uniform PathStep { uint pathStep; };
#define LUMINA_NEE_AT_SPECIALIZED
#include "include/primary_surface.glsl"
#include "include/nee_at.glsl"
#include "include/sharc.glsl"
#include "include/primary_hits.glsl"
#include "include/path_vertex.glsl"
#include "include/path_state.glsl"

uint stepSample() { return multiSample ? pathStep : 0u; }
int samplesPerPixel() { return multiSample ? int(sunDirection.w + 0.5) : 1; }
int totalBounceLimit() { return noBounces ? 0 : clamp(int(traceParams.y + 0.5), 0, 16); }
vec3 cameraEye() { return cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz; }

void storeNearest(uint kind, LuminaNearest nearest) {
    pathStore(PATH_HIT_CODE, kind == LUMINA_NEAREST_TRIANGLE ? nearest.attr.x
        : (kind == LUMINA_NEAREST_PROXY ? PATH_CODE_PROXY : PATH_CODE_MISS));
    if (kind != LUMINA_NEAREST_TRIANGLE) return;
    pathStore(PATH_HIT_PRIM, nearest.attr.y | (nearest.dielectric ? PATH_PRIM_DIELECTRIC : 0u)
        | (nearest.backFace ? PATH_PRIM_BACK : 0u));
    pathStoreFloat(PATH_HIT_BARY, nearest.bary.x);
    pathStoreFloat(PATH_HIT_BARY + 1u, nearest.bary.y);
    pathStoreFloat(PATH_HIT_T, nearest.t);
}

LuminaNearest loadNearest(uint table) {
    LuminaNearest nearest;
    nearest.kind = LUMINA_NEAREST_TRIANGLE;
    uint prim = pathLoad(PATH_HIT_PRIM);
    nearest.attr = uvec2(table, prim & ~(PATH_PRIM_DIELECTRIC | PATH_PRIM_BACK));
    nearest.dielectric = (prim & PATH_PRIM_DIELECTRIC) != 0u;
    nearest.backFace = (prim & PATH_PRIM_BACK) != 0u;
    nearest.bary = vec2(pathLoadFloat(PATH_HIT_BARY), pathLoadFloat(PATH_HIT_BARY + 1u));
    nearest.t = pathLoadFloat(PATH_HIT_T);
    return nearest;
}

#endif
