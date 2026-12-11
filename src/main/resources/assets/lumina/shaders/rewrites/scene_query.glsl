#ifndef LUMINA_REWRITE_SCENE_QUERY_GLSL
#define LUMINA_REWRITE_SCENE_QUERY_GLSL

// Hit categories returned by scene queries.
const uint HIT_MISS = 0u;
const uint HIT_PROXY = 1u;
const uint HIT_TRIANGLE = 2u;

// Result of a nearest-hit query. dielectric/backFace/glassTexel describe a water or glass surface
// that the ray crosses; isFeature marks non-block geometry (entities, particles, etc.).
struct SceneHit {
    uint kind;
    uint geomIndex;
    uint primIndex;
    vec2 bary;
    float t;
    uint glassTexelPacked;
    bool hasGlassTexel;
    bool dielectric;
    bool backFace;
#ifdef PATH_CAMERA_PASS
    uint instanceId;
    uint reliefNormal;
    bool isFeature;
#endif
};

SceneHit queryNearest(vec3 origin, vec3 dir, float tMin, float maxDist, bool inMedium, uint instanceMask) {
    SceneHit res;
    res.kind = HIT_MISS;
    res.geomIndex = PATH_CODE_MISS;
    res.primIndex = 0u;
    res.bary = vec2(0.0);
    res.t = 0.0;
    res.glassTexelPacked = 0u;
    res.hasGlassTexel = false;
    res.dielectric = false;
    res.backFace = false;
#ifdef PATH_CAMERA_PASS
    res.instanceId = 0u;
    res.reliefNormal = NO_RELIEF_NORMAL;
    res.isFeature = false;
#endif

    // Dielectric bookkeeping: the committed hit's distance and flags, to tell it apart after traversal.
    float dielectricT = -1.0;
    uint dielectricMeta = 0u;
    uint trackedGeom = 0u;
    uint trackedPrim = 0u;

    // Inside a medium back faces must be visible (to exit it); otherwise they are culled.
    uint queryFlags = inMedium ? gl_RayFlagsNoneEXT : gl_RayFlagsCullBackFacingTrianglesEXT;

    rayQueryEXT query;
    rayQueryInitializeEXT(query, sceneTlas, queryFlags, instanceMask, origin, tMin, dir, maxDist);

    // Traversal loop: inspect each candidate and confirm only those that should really be hit.
    while (rayQueryProceedEXT(query)) {
        uint type = rayQueryGetIntersectionTypeEXT(query, false);
        bool hasCommitted = rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT;
        float committedT = rayQueryGetIntersectionTEXT(query, true);
#ifdef TRACE_PROXIES
        // Procedural section proxy (AABB candidate): intersect analytically and accept if closer.
        if (type == gl_RayQueryCandidateIntersectionAABBEXT) {
            float t = intersectSectionProxy(
                rayQueryGetIntersectionObjectRayOriginEXT(query, false),
                rayQueryGetIntersectionObjectRayDirectionEXT(query, false),
                tMin, committedT
            );
            if (t >= tMin && (!hasCommitted || t < committedT)) {
                dielectricT = -1.0;
                dielectricMeta = 0u;
                rayQueryGenerateIntersectionEXT(query, t);
            }
            continue;
        }
#endif
        if (type != gl_RayQueryCandidateIntersectionTriangleEXT) continue;

        // Triangle candidate: reject if behind the committed hit (ties allowed only to replace a dielectric).
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        bool committedIsDielectric = hasCommitted && committedT == dielectricT;
        if (hasCommitted && (hitT > committedT || (hitT == committedT && !committedIsDielectric))) continue;

        uint customIndex = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false);
        bool isFeature = (customIndex & CUSTOM_INDEX_FEATURE_FLAG) != 0u;
        bool frontFace = rayQueryGetIntersectionFrontFaceEXT(query, false);
        if (!frontFace && isFeature) continue;

        uint geomIndex = (customIndex & CUSTOM_INDEX_GEOM_MASK)
            + rayQueryGetIntersectionGeometryIndexEXT(query, false);
        GeometryInfo geom = geometry[geomIndex];
        if (geom.recordsAddress == uvec2(0u)) continue;

        // Look up the triangle record to decide visibility; layer 1 means translucent (water/glass).
        uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        TriangleRecord rec = loadTriangleRecord(geom, prim);
        uvec4 uvFlags = rec.uvFlags;
        uint layer = uvFlags.w & 3u;

        bool confirm = false;
        bool isDielectric = false;
        bool isBack = false;
        bool checkGlassFrame = false;

        // Translucent block layer: record as a dielectric hit unless it is submerged water or a glass seam back face.
        if (!isFeature && layer == 1u) {
            bool water = (uvFlags.w & TRI_FLAG_WATER) != 0u;
            bool skip = (water && (uvFlags.w & TRI_FLAG_SUBMERGED) != 0u)
                || (!frontFace && (uvFlags.w & TRI_FLAG_GLASS_SEAM) != 0u);
            if (!skip && (!hasCommitted || hitT < committedT)) {
                confirm = true;
                isDielectric = true;
                isBack = !frontFace;
                checkGlassFrame = frontFace && !water;
            }
        // Opaque/cutout front face: alpha-test block texels; features use their own colour alpha thresholds.
        } else if (frontFace) {
            if (!isFeature) {
                vec2 uv = decodeBarycentricUv(uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
                confirm = blockTexel(uv).a >= CUTOUT_ALPHA;
            } else {
                vec2 uv = decodeBarycentricUv(uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
                uint matFlags = featureMaterialFlags(geom, uvFlags.w);
                float alpha = featureColor(rec, matFlags, uv).a;

                if ((matFlags & GEOM_PARTICLE) != 0u) {
                    confirm = alpha >= VISIBLE_ALPHA;
                } else if (layer == 1u) {
                    if (alpha >= FEATURE_OPAQUE_ALPHA) {
                        confirm = true;
                    } else if (alpha >= VISIBLE_ALPHA && (!hasCommitted || hitT < committedT)) {
                        confirm = true;
                        isDielectric = true;
                    }
                } else {
                    confirm = alpha >= CUTOUT_ALPHA;
                }
            }
        }

        // Commit the candidate and remember its dielectric status (bit 4 set, 1 back face, 2 glass-frame check).
        if (confirm) {
            trackedGeom = geomIndex;
            trackedPrim = prim;
            if (isDielectric) {
                dielectricT = hitT;
                dielectricMeta = 4u | (isBack ? 1u : 0u) | (checkGlassFrame ? 2u : 0u);
            } else {
                dielectricT = -1.0;
                dielectricMeta = 0u;
            }
            rayQueryConfirmIntersectionEXT(query);
        }
    }

    // Translate the committed intersection into a SceneHit.
    uint committed = rayQueryGetIntersectionTypeEXT(query, true);
#ifdef TRACE_PROXIES
    if (committed == gl_RayQueryCommittedIntersectionGeneratedEXT) {
        res.kind = HIT_PROXY;
        res.geomIndex = PATH_CODE_PROXY;
        res.instanceId = uint(rayQueryGetIntersectionInstanceIdEXT(query, true));
    } else
#endif
    if (committed == gl_RayQueryCommittedIntersectionTriangleEXT) {
        uint customIndex = rayQueryGetIntersectionInstanceCustomIndexEXT(query, true);
        res.kind = HIT_TRIANGLE;
#ifdef PATH_CAMERA_PASS
        res.instanceId = uint(rayQueryGetIntersectionInstanceIdEXT(query, true));
        res.isFeature = (customIndex & CUSTOM_INDEX_FEATURE_FLAG) != 0u;
#endif
        res.geomIndex = (customIndex & CUSTOM_INDEX_GEOM_MASK) + rayQueryGetIntersectionGeometryIndexEXT(query, true);
        res.primIndex = rayQueryGetIntersectionPrimitiveIndexEXT(query, true);
        res.bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
        res.t = rayQueryGetIntersectionTEXT(query, true);
        // The hit is only a dielectric if it is the tracked primitive at the tracked distance.
        bool matchesTracked = res.geomIndex == trackedGeom && res.primIndex == trackedPrim;
        res.dielectric = (dielectricMeta & 4u) != 0u && res.t == dielectricT && matchesTracked;
        res.backFace = res.dielectric && (dielectricMeta & 1u) != 0u;
        // Glass frames: sample the texel; sufficiently opaque texels count as a solid surface, not glass.
        if (res.dielectric && (dielectricMeta & 2u) != 0u) {
            GeometryInfo geom = geometry[res.geomIndex];
            if (geom.recordsAddress != uvec2(0u)) {
                TriangleRecord rec = loadTriangleRecord(geom, res.primIndex);
                vec2 uv = decodeBarycentricUv(rec.uvFlags, res.bary);
                vec4 texel = blockTexel(uv);
                res.glassTexelPacked = packUnorm4x8(texel);
                res.hasGlassTexel = true;
                if (texel.a > GLASS_OPAQUE_ALPHA) {
                    res.dielectric = false;
                }
            }
        }
    }
    return res;
}

#ifdef LUMINA_REWRITE_RELIEF_MARCH_GLSL
// Decides whether a hit on a relief-mapped (parallax) face should be ignored because the ray passes through
// the heightfield. Returns true to skip the lid and re-trace; otherwise may refine hit (t, bary, normal) to the
// relief surface. Also returns false when the march ran out of budget (keep the flat lid).
bool reliefPassesThrough(inout SceneHit hit, vec3 dir, float coneWidth, float coneSpread, float maxReliefD) {
    // Early-outs: only front-facing block triangles with a relief mode and enough visible depth qualify.
    if (hit.kind != HIT_TRIANGLE || hit.isFeature || hit.dielectric) return false;
    GeometryInfo geom = geometry[hit.geomIndex];
    if (geom.recordsAddress == uvec2(0u)) return false;
    TriangleRecord rec = loadTriangleRecord(geom, hit.primIndex);
    uvec4 uvFlags = rec.uvFlags;
    uint rMode = (uvFlags.w >> TRI_RELIEF_MODE_SHIFT) & TRI_RELIEF_MODE_MASK;
    if ((uvFlags.w & 3u) != 0u || rMode == RELIEF_MODE_NONE) return false;
    if (dot(decodeOctDirection(rec.frame.x), dir) >= 0.0) return false;

    float footprint = coneWidth + hit.t * coneSpread;
    float effReliefD = reliefEffectiveDepth(maxReliefD, footprint);
    if (effReliefD <= 0.0) return false;

    // Locate the sprite's material texels in the atlas and build the face's tangent frame.
    vec2 uv0 = decodeRecordUv(uvFlags.x);
    vec2 uv1 = decodeRecordUv(uvFlags.y);
    vec2 uv2 = decodeRecordUv(uvFlags.z);
    vec2 uvMin = min(uv0, min(uv1, uv2));
    vec2 uvMax = max(uv0, max(uv1, uv2));
    vec2 blockAtlasSize = vec2(textureSize(sampler2D(textures[0], tracerTextureSampler), 0));
    MaterialAtlasInfo matAtlas = loadMaterialAtlasInfo();
    ivec2 matDelta;
    if (!lookupMaterialDelta(matAtlas, uvMin + 0.5 / blockAtlasSize, matDelta)) return false;

    vec3 lidNormal, tangent, bitangent;
    buildFaceFrame(rec.frame, uvFlags.w, -dir, lidNormal, tangent, bitangent);
    float nDotIn = -dot(dir, lidNormal);
    if (nDotIn <= 1.0e-5) return false;

    // Ray in sprite-texel space: xy step per unit of lid-normal travel, z is depth step (1 / depth range).
    ivec2 spriteSize = max(ivec2(round((uvMax - uvMin) * blockAtlasSize)), ivec2(1));
    ivec2 matOrigin = ivec2(round(uvMin * vec2(matAtlas.grid.xy))) + matDelta;
    int mip = reliefMipLevel(matOrigin, spriteSize, footprint, nDotIn, int(matAtlas.maxLod));
    ivec2 mipOrigin = matOrigin >> mip;
    ivec2 mipSize = spriteSize >> mip;
    vec2 uv = uv0 * (1.0 - hit.bary.x - hit.bary.y) + uv1 * hit.bary.x + uv2 * hit.bary.y;
    vec2 localUv = clamp((uv - uvMin) / max(uvMax - uvMin, vec2(1.0e-6)), vec2(0.0), vec2(1.0));
    vec3 vAxis = -bitangent;
    vec3 rStep = vec3(
        dot(dir, tangent) * float(mipSize.x),
        dot(dir, vAxis) * float(mipSize.y),
        nDotIn / effReliefD
    );
    uint openEdges = (uvFlags.w >> TRI_RELIEF_OPEN_SHIFT) & TRI_RELIEF_OPEN_MASK;
    bool smoothMode = rMode == RELIEF_MODE_SMOOTH;
    ReliefHit rHit = reliefMarch(
        materialAtlas, mipOrigin, mipSize, mip,
        vec3(localUv * vec2(mipSize), 0.0), rStep, openEdges, smoothMode, (1.0 / rStep.z) + 1.0e-5
    );
    if (rHit.budget) return false;
    if (!rHit.hit) return true;

    // Hit: replace the lid hit with the relief hit, recomputing normal, barycentrics (from UV) and distance.
    hit.reliefNormal = encodeOctDirection(smoothMode
        ? reliefSmoothNormal(materialAtlas, mipOrigin, mipSize, mip, rHit.texel, openEdges, effReliefD, tangent, vAxis, lidNormal)
        : reliefWallNormal(rHit.wallCode, tangent, vAxis, lidNormal));
    vec2 hitUv = mix(uvMin, uvMax, rHit.texel / vec2(mipSize));
    hit.bary = inverse(mat2(uv1 - uv0, uv2 - uv0)) * (hitUv - uv0);
    // Past a closed edge the hit lies inside the neighbouring block, which at an inner corner is solid with culled
    // faces: rays leaving from there would escape through it. Such hits move back onto this face's side of the edge.
    float faceExit = reliefEdgeExit(localUv * vec2(mipSize), rStep.xy, vec2(mipSize), TRI_RELIEF_OPEN_MASK);
    hit.t += rHit.dt <= faceExit
        ? rHit.dt
        : max(faceExit - RAY_ORIGIN_EPSILON / length(rStep.xy / vec2(mipSize)), 0.0);
    return false;
}
#endif

// Nearest hit with relief handling: when a ray passes through a relief lid, re-query just past it
// (next representable float after t) until a real surface is found.
SceneHit traceNearest(
    vec3 origin,
    vec3 dir,
    float maxDist,
    float coneWidth,
    float coneSpread,
    float maxReliefD,
    bool inMedium,
    uint instanceMask
) {
    SceneHit hit = queryNearest(origin, dir, 0.0, maxDist, inMedium, instanceMask);
#ifdef LUMINA_REWRITE_RELIEF_MARCH_GLSL
    if (!reliefEnabled || maxReliefD <= 0.0) return hit;
    while (reliefPassesThrough(hit, dir, coneWidth, coneSpread, maxReliefD)) {
        float pastLid = uintBitsToFloat(floatBitsToUint(hit.t) + 1u);
        hit = queryNearest(origin, dir, pastLid, maxDist, inMedium, instanceMask);
    }
#endif
    return hit;
}

#endif