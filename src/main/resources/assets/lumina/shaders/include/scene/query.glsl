#ifndef LUMINA_SCENE_QUERY_GLSL
#define LUMINA_SCENE_QUERY_GLSL

#include "core/settings.glsl"
#include "scene/geometry.glsl"

const uint PATH_CODE_MISS = 0xFFFFFFu;
const uint PATH_CODE_PROXY = 0xFFFFFEu;
const uint NO_RELIEF_NORMAL = 0x80008000u;
const uint HIT_MISS = 0u;
const uint HIT_PROXY = 1u;
const uint HIT_TRIANGLE = 2u;
const uint META_BACK_FACE = 1u, META_GLASS_FRONT = 2u, META_DIELECTRIC = 4u, META_GLOW = 8u;
const float MAX_RELIEF_DEPTH = 0.5;

struct SceneHit {
    uint kind, geomIndex, primIndex, glassTexelPacked;
    vec2 bary;
    float t;
    bool hasGlassTexel, dielectric, backFace, glow;
#ifdef PATH_CAMERA_PASS
    uint instanceId, reliefNormal;
    bool isFeature;
#endif
};

#ifdef TRACE_PROXIES
layout(set = 0, binding = 27) buffer ProxyRequests { uint proxyRequests[]; };

void requestSection(uint instanceId) {
    if (!subgroupAllEqual(instanceId) || subgroupElect()) {
        uint w = instanceId >> 5u;
        uint bit = 1u << (instanceId & 31u);
        if (w < proxyRequests.length() && (proxyRequests[w] & bit) == 0u) atomicOr(proxyRequests[w], bit);
    }
}

float proxyCandidateT(rayQueryEXT query, float tMin, float tMax) {
    return intersectSectionProxy(
        rayQueryGetIntersectionObjectRayOriginEXT(query, false),
        rayQueryGetIntersectionObjectRayDirectionEXT(query, false),
        tMin, tMax
    );
}
#endif

/** A surface that covers a share of what is behind it stops that share of the rays. */
#ifdef PATH_CAMERA_PASS
const float GOLDEN_RATIO_FRACTION = 0.61803398875;

/** Golden ratio steps spread a pixel's frames evenly, so the shares add up in as few frames as they can. */
float blendThreshold(uint surface) {
    uint seed = pcgHash(gl_GlobalInvocationID.x ^ pcgHash(gl_GlobalInvocationID.y ^ pcgHash(surface)));
    return fract(nextFloat(seed) + float(uint(samplingInfo.y) & 0xFFFFu) * GOLDEN_RATIO_FRACTION);
}
#else
float blendThreshold(vec2 bary, float hitT) {
    uint seed = pcgHash(floatBitsToUint(hitT) ^ pcgHash(floatBitsToUint(bary.x) ^ pcgHash(uint(samplingInfo.y))));
    return nextFloat(seed);
}
#endif

SceneHit queryNearest(vec3 origin, vec3 dir, float tMin, float maxDist, bool inMedium, uint instanceMask) {
#ifdef PATH_CAMERA_PASS
    SceneHit res = SceneHit(HIT_MISS, PATH_CODE_MISS, 0u, 0u, vec2(0.0), 0.0, false, false, false, false, 0u, NO_RELIEF_NORMAL, false);
#else
    SceneHit res = SceneHit(HIT_MISS, PATH_CODE_MISS, 0u, 0u, vec2(0.0), 0.0, false, false, false, false);
#endif
    float dielectricT = -1.0;
    uint dielectricMeta = 0u;
    uint trackedGeom = 0u;
    uint trackedPrim = 0u;

    rayQueryEXT query;
    rayQueryInitializeEXT(
        query, sceneTlas,
        inMedium ? gl_RayFlagsNoneEXT : gl_RayFlagsCullBackFacingTrianglesEXT,
        instanceMask, origin, tMin, dir, maxDist
    );

    while (rayQueryProceedEXT(query)) {
        uint type = rayQueryGetIntersectionTypeEXT(query, false);
        bool hasCommitted = rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT;
        float committedT = rayQueryGetIntersectionTEXT(query, true);
#ifdef TRACE_PROXIES
        if (type == gl_RayQueryCandidateIntersectionAABBEXT) {
            float t = proxyCandidateT(query, tMin, committedT);
            if (t >= tMin && (!hasCommitted || t < committedT)) {
                dielectricT = -1.0;
                dielectricMeta = 0u;
                rayQueryGenerateIntersectionEXT(query, t);
            }
            continue;
        }
#endif
        if (type != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hasCommitted && (hitT > committedT || (hitT == committedT && committedT != dielectricT))) continue;

        uint customIndex = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false);
        bool isFeature = (customIndex & CUSTOM_INDEX_FEATURE_FLAG) != 0u;
        bool front = rayQueryGetIntersectionFrontFaceEXT(query, false);
        if (!front && isFeature) continue;

        uint geomIndex = (customIndex & CUSTOM_INDEX_GEOM_MASK) + rayQueryGetIntersectionGeometryIndexEXT(query, false);
        GeometryInfo geom = geometry[geomIndex];
        if (geom.recordsAddress == uvec2(0u)) continue;

        uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        TriangleRecord rec = loadTriangleRecord(geom, prim);
        uint flags = rec.uvFlags.w;
        uint layer = flags & TRI_LAYER_MASK;
        uint meta = 0u;

        if (!isFeature && layer == TRI_LAYER_TRANSLUCENT) {
            bool water = (flags & TRI_FLAG_WATER) != 0u;
            if ((!front && (flags & TRI_FLAG_GLASS_SEAM) != 0u) || (hasCommitted && hitT >= committedT)) continue;
            meta = META_DIELECTRIC | (front ? 0u : META_BACK_FACE) | (front && !water ? META_GLASS_FRONT : 0u);
        } else {
            if (!front) continue;
            vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
            float alpha = surfaceAlpha(rec, isFeature, bary);
            uint matFlags = isFeature ? featureMaterialFlags(flags) : 0u;
            if (layer == TRI_LAYER_BLENDED) {
                bool unlit = (matFlags & GEOM_UNLIT) != 0u;
#ifdef PATH_CAMERA_PASS
                if (depthOnly || addsKnownLight(rec, matFlags)) {
                    if (alpha < (depthOnly ? CUTOUT_ALPHA : VISIBLE_ALPHA)) continue;
                    if (!depthOnly && (unlit || alpha <= GLASS_OPAQUE_ALPHA)) meta = META_GLOW;
                } else if (alpha <= blendThreshold(pcgHash(geomIndex) ^ prim)) continue;
#else
                if (alpha <= (unlit ? VISIBLE_ALPHA : blendThreshold(bary, hitT))) continue;
                if (unlit) meta = META_GLOW;
#endif
            } else if (layer == TRI_LAYER_TRANSLUCENT && alpha < FEATURE_OPAQUE_ALPHA) {
                if (alpha < VISIBLE_ALPHA || (hasCommitted && hitT >= committedT)) continue;
                meta = META_DIELECTRIC;
            } else if (layer != TRI_LAYER_TRANSLUCENT && alpha < cutoutAlpha(matFlags)) {
                continue;
            }
        }
        trackedGeom = geomIndex;
        trackedPrim = prim;
        dielectricT = meta != 0u ? hitT : -1.0;
        dielectricMeta = meta;
        rayQueryConfirmIntersectionEXT(query);
    }

    uint committed = rayQueryGetIntersectionTypeEXT(query, true);
#ifdef TRACE_PROXIES
    if (committed == gl_RayQueryCommittedIntersectionGeneratedEXT) {
        res.kind = HIT_PROXY;
        res.geomIndex = PATH_CODE_PROXY;
        res.t = rayQueryGetIntersectionTEXT(query, true);
#ifdef PATH_CAMERA_PASS
        res.instanceId = uint(rayQueryGetIntersectionInstanceIdEXT(query, true));
#endif
    } else
#endif
    if (committed == gl_RayQueryCommittedIntersectionTriangleEXT) {
        uint customIndex = rayQueryGetIntersectionInstanceCustomIndexEXT(query, true);
        res.kind = HIT_TRIANGLE;
#ifdef PATH_CAMERA_PASS
        res.isFeature = (customIndex & CUSTOM_INDEX_FEATURE_FLAG) != 0u;
#endif
        res.geomIndex = (customIndex & CUSTOM_INDEX_GEOM_MASK) + rayQueryGetIntersectionGeometryIndexEXT(query, true);
        res.primIndex = rayQueryGetIntersectionPrimitiveIndexEXT(query, true);
        res.bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
        res.t = rayQueryGetIntersectionTEXT(query, true);
        bool tracked = res.t == dielectricT && res.geomIndex == trackedGeom && res.primIndex == trackedPrim;
        res.dielectric = tracked && (dielectricMeta & META_DIELECTRIC) != 0u;
        res.glow = tracked && (dielectricMeta & META_GLOW) != 0u;
        res.backFace = res.dielectric && (dielectricMeta & META_BACK_FACE) != 0u;
        if (res.dielectric && (dielectricMeta & META_GLASS_FRONT) != 0u) {
            GeometryInfo geom = geometry[res.geomIndex];
            if (geom.recordsAddress != uvec2(0u)) {
                vec4 texel = blockTexel(decodeBarycentricUv(loadTriangleRecord(geom, res.primIndex).uvFlags, res.bary));
                res.glassTexelPacked = packUnorm4x8(texel);
                res.hasGlassTexel = true;
                if (texel.a > GLASS_OPAQUE_ALPHA) res.dielectric = false;
            }
        }
    }
    return res;
}

#endif
