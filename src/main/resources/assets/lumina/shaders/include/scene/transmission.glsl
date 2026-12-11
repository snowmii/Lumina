#ifndef LUMINA_SCENE_TRANSMISSION_GLSL
#define LUMINA_SCENE_TRANSMISSION_GLSL

#include "core/settings.glsl"
#include "material/dielectric.glsl"
#include "scene/material_atlas.glsl"
#include "scene/query.glsl"

// Colored transmission for translucent texels: blend white to linear color by alpha.
vec3 translucentTint(vec4 color) {
    return mix(vec3(1.0), srgbToLinear(clamp(color.rgb, vec3(0.0), vec3(1.0))), clamp(color.a, 0.0, 1.0));
}

// Rebuild a unit tangent-space normal from its xy components (z from unit length).
vec3 decodeNormalXY(vec2 encoded) {
    vec2 xy = encoded * 2.0 - 1.0;
    if (dot(xy, xy) < 0.0001) xy = vec2(0.0);
    return normalize(vec3(xy, sqrt(max(1.0 - dot(xy, xy), 0.0))));
}

// Glass IOR from settings, defaulting to 1.5.
float activeGlassIor() {
    return traceParams.w > 0.0 ? traceParams.w : 1.5;
}

// Recover glass IOR from the F0 code by inverting F0 = ((n-1)/(n+1))^2; special codes use the default.
float packGlassIor(vec4 props) {
    uint f0Code = uint(round(props.b * 255.0));
    if (f0Code == 0u || f0Code == 10u || f0Code >= 230u) return activeGlassIor();
    float s = sqrt(clamp(float(f0Code) / 255.0, 0.001, 0.99));
    return clamp((1.0 + s) / (1.0 - s), 1.05, 3.0);
}

// Glass thickness in blocks encoded in the triangle flags (panes and unknown count as 1).
float glassRunBlocks(uint triFlags) {
    uint code = (triFlags >> TRI_THICKNESS_SHIFT) & TRI_THICKNESS_MASK;
    return code > TRI_THICKNESS_PANE ? float(code - 1u) : 1.0;
}

// Tint a ray crossing glass of dist blocks from texel colour and vertex tint.
vec3 glassTint(vec4 texel, TriangleRecord rec, float dist) {
    vec3 color = clamp(texel.rgb * unpackUnorm4x8(rec.frame.z).rgb, vec3(0.0), vec3(1.0));
    return glassBeerLambert(srgbToLinear(color), texel.a, dist);
}


// Water normal map texels per block, used to pick a mip from cone width.
const float WATER_TEXELS_PER_BLOCK = 16.0;

// Apply the normal-map perturbation on the interface in the face frame, falling back to the facing normal if the result points away.
vec3 perturbedInterfaceNormal(TriangleRecord rec, vec2 normalRg, vec3 rawNormal, vec3 facing, vec3 dir) {
    vec2 xy = normalRg * 2.0 - 1.0;
    if (dot(xy, xy) < 0.0001) return facing;
    vec3 geomNormal, tangent, bitangent;
    buildFaceFrame(rec.frame, rec.uvFlags.w, rawNormal, geomNormal, tangent, bitangent);
    vec3 mapped = decodeNormalXY(normalRg);
    vec3 normal = normalize(tangent * mapped.x + bitangent * mapped.y + geomNormal * mapped.z);
    if (dot(facing, rawNormal) < 0.0) normal = -normal;
    return dot(normal, -dir) > 0.0 ? normal : facing;
}

// Process one ray hit on translucent geometry: feature quads just tint, panes and seams pass through, water/glass terrain refracts or reflects (stochastically or recording a reflection candidate). Returns false if the ray is extinguished.
bool stepInterfaceCommon(
    SceneHit hit,
    float coneSpread,
    bool stochasticReflect,
    bool hasAtlas,
    MaterialAtlasInfo matAtlas,
    inout vec3 origin,
    inout vec3 dir,
    inout vec3 throughput,
    inout vec3 glassVolumeTint,
    inout float coneWidth,
    inout float mediumIor,
    inout bool inMedium,
    inout bool hadTir,
    inout uint seed,
    out bool hitTerrainDielectric,
    out vec3 hitPosition,
    out vec3 candOrigin,
    out vec3 candDir,
    out vec3 candWeight,
    out bool tookReflection
) {
    tookReflection = false;
    hitTerrainDielectric = false;
    hitPosition = origin + dir * hit.t;
    candOrigin = vec3(0.0);
    candDir = vec3(0.0);
    candWeight = vec3(0.0);

    GeometryInfo geom = geometry[hit.geomIndex];
    if (geom.recordsAddress == uvec2(0u)) return false;

    TriangleRecord rec = loadTriangleRecord(geom, hit.primIndex);
    vec2 uv = decodeBarycentricUv(rec.uvFlags, hit.bary);
    vec3 rawNormal = decodeOctDirection(rec.frame.x);
    coneWidth += hit.t * coneSpread;

    if ((geom.flags & GEOM_INDEXED_TEXTURE) != 0u) {
        throughput *= translucentTint(featureColor(rec, featureMaterialFlags(geom, rec.uvFlags.w), uv));
        if (!finiteVec3(throughput) || max(max(throughput.r, throughput.g), throughput.b) <= 0.0) return false;
        origin = offsetRayOrigin(hitPosition, rawNormal, dir);
        return true;
    }

    hitTerrainDielectric = true;
    uint triFlags = rec.uvFlags.w;
    bool water = (triFlags & TRI_FLAG_WATER) != 0u;
    bool submerged = (triFlags & TRI_FLAG_SUBMERGED) != 0u;
    bool pane = !water && ((triFlags >> TRI_THICKNESS_SHIFT) & TRI_THICKNESS_MASK) == TRI_THICKNESS_PANE;
    bool seam = !water && (triFlags & TRI_FLAG_GLASS_SEAM) != 0u;
    bool back = hit.backFace;
    vec3 facing = dot(dir, rawNormal) < 0.0 ? rawNormal : -rawNormal;

    if ((water && back) || (!back && submerged)) {
        throughput *= waterBeerLambert(hit.t);
    }
    if (pane && back) {
        origin = offsetRayOrigin(hitPosition, rawNormal, dir);
        return true;
    }
    if (seam) {
        vec4 texel = hit.hasGlassTexel ? unpackUnorm4x8(hit.glassTexelPacked) : blockTexel(uv);
        float slabDist = glassRunBlocks(triFlags)
            / max(abs(dot(dir, facing)), 0.5);
        throughput *= glassTint(texel, rec, slabDist);
        if (!finiteVec3(throughput) || max(max(throughput.r, throughput.g), throughput.b) <= 0.0) return false;
        inMedium = true;
        origin = offsetRayOrigin(hitPosition, rawNormal, dir);
        return true;
    }

    MaterialAtlasInfo atlas = hasAtlas ? matAtlas : loadMaterialAtlasInfo();
    ivec2 matDelta;
    float gIor = activeGlassIor();
    vec3 normal = facing;
    if (lookupMaterialDelta(atlas, uv, matDelta)) {
        vec2 mappedUv = (uv * vec2(atlas.grid.xy) + vec2(matDelta)) * atlas.invAtlasSize;
        float mip = clamp(log2(max(coneWidth * WATER_TEXELS_PER_BLOCK, 1.0)), 0.0, atlas.maxLod);
        vec2 normalRg = textureLod(materialAtlas, vec3(mappedUv, 0.0), mip).rg;
        normal = perturbedInterfaceNormal(rec, normalRg, rawNormal, facing, dir);
        if (!water) {
            gIor = packGlassIor(textureLod(materialAtlas, vec3(mappedUv, 1.0), mip));
        }
    }

    InterfaceEvent ev = computeInterfaceEvent(dir, normal, water, back, submerged, pane, gIor);
    if (!pane && !ev.totalInternal && dot(ev.refracted, facing) >= 0.0) {
        normal = facing;
        ev = computeInterfaceEvent(dir, normal, water, back, submerged, false, gIor);
    }

    vec3 reflected = reflect(dir, normal);
    if (dot(reflected, facing) <= 0.0) reflected = reflect(dir, facing);

    bool reflects = ev.totalInternal;
    if (stochasticReflect && !reflects) {
        reflects = nextFloat(seed) < ev.reflectance;
    }

    if (!stochasticReflect && !ev.totalInternal && ev.reflectance > 0.0) {
        candOrigin = offsetRayOrigin(hitPosition, rawNormal, reflected);
        candDir = reflected;
        candWeight = throughput * ev.reflectance;
        if (!water && !pane && back) candWeight *= glassVolumeTint;
    }

    vec3 tint = vec3(1.0);
    if (!water && !back && !reflects) {
        vec4 texel = hit.hasGlassTexel ? unpackUnorm4x8(hit.glassTexelPacked) : blockTexel(uv);
        float slabDist = glassRunBlocks(triFlags)
            / max(abs(dot(ev.refracted, normal)), 0.5);
        tint = glassTint(texel, rec, slabDist);
    }

    tookReflection = reflects;
    if (reflects) {
        if (ev.totalInternal) hadTir = true;
        dir = reflected;
    } else {
        float transWeight = stochasticReflect ? 1.0 : (1.0 - ev.reflectance);
        throughput *= tint * ev.radianceScale * transWeight;
        if (!pane) {
            inMedium = water ? !back : (!back || submerged);
            mediumIor = ev.ior.y;
            if (!water) glassVolumeTint = tint;
            dir = ev.refracted;
        }
    }

    if (!finiteVec3(throughput) || max(max(throughput.r, throughput.g), throughput.b) <= 0.0) return false;
    origin = dielectricStepOrigin(hitPosition, rawNormal, dir, back && !reflects && !inMedium);
    return true;
}

// Light a shadow ray carries straight through glass, water and translucent features; zero once anything opaque
// is in the way. Glass and water bend light only at faces that are not parallel, so a straight ray is exact
// through windows and panes; water is crossed as if its surface were flat. Fresnel is taken on the air side,
// where the light comes from. Faces arrive in any order, so time spent in water is summed from signed distances.
vec3 shadowTransmittance(vec3 origin, vec3 dir, float maxDist, bool inMedium, uint instanceMask) {
    uint flags = gl_RayFlagsTerminateOnFirstHitEXT
        | (inMedium ? gl_RayFlagsNoneEXT : gl_RayFlagsCullBackFacingTrianglesEXT);
    rayQueryEXT query;
    rayQueryInitializeEXT(query, sceneTlas, flags, instanceMask, origin, 0.0, dir, maxDist);
    vec3 transmittance = vec3(1.0);
    float waterDistance = 0.0;
    int waterCrossings = 0;
    while (rayQueryProceedEXT(query)) {
#ifdef TRACE_PROXIES
        if (rayQueryGetIntersectionTypeEXT(query, false) == gl_RayQueryCandidateIntersectionAABBEXT) {
            float t = intersectSectionProxy(
                rayQueryGetIntersectionObjectRayOriginEXT(query, false),
                rayQueryGetIntersectionObjectRayDirectionEXT(query, false), 0.0, maxDist
            );
            if (t >= 0.0) rayQueryGenerateIntersectionEXT(query, t);
            continue;
        }
#endif
        uint customIndex = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false);
        bool isFeature = (customIndex & CUSTOM_INDEX_FEATURE_FLAG) != 0u;
        bool frontFace = rayQueryGetIntersectionFrontFaceEXT(query, false);
        if (!frontFace && isFeature) continue;
        GeometryInfo geom = geometry[(customIndex & CUSTOM_INDEX_GEOM_MASK) + rayQueryGetIntersectionGeometryIndexEXT(query, false)];
        if (geom.recordsAddress == uvec2(0u)) continue;
        TriangleRecord rec = loadTriangleRecord(geom, rayQueryGetIntersectionPrimitiveIndexEXT(query, false));
        uint triFlags = rec.uvFlags.w;

        if (isFeature) {
            vec2 uv = decodeBarycentricUv(rec.uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
            uint matFlags = featureMaterialFlags(geom, triFlags);
            vec4 color = featureColor(rec, matFlags, uv);
            bool seeThrough = (matFlags & GEOM_PARTICLE) == 0u && (triFlags & 3u) == 1u && color.a < FEATURE_OPAQUE_ALPHA;
            if (seeThrough) {
                if (color.a >= VISIBLE_ALPHA) transmittance *= translucentTint(color);
            } else if (color.a >= ((matFlags & GEOM_PARTICLE) != 0u ? VISIBLE_ALPHA : CUTOUT_ALPHA)) {
                rayQueryConfirmIntersectionEXT(query);
            }
        } else if ((triFlags & 3u) != 1u) {
            if (!frontFace) continue;
            vec2 uv = decodeBarycentricUv(rec.uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
            if (blockTexel(uv).a >= CUTOUT_ALPHA) rayQueryConfirmIntersectionEXT(query);
        } else if ((triFlags & TRI_FLAG_WATER) != 0u) {
            if ((triFlags & TRI_FLAG_SUBMERGED) != 0u) continue;
            float t = rayQueryGetIntersectionTEXT(query, false);
            float cosine = abs(dot(dir, decodeOctDirection(rec.frame.x)));
            waterDistance += frontFace ? -t : t;
            waterCrossings += frontFace ? 1 : -1;
            transmittance *= 1.0 - dielectricFresnel(cosine, 1.0, WATER_IOR);
        } else {
            bool submerged = (triFlags & TRI_FLAG_SUBMERGED) != 0u;
            if (submerged) {
                float t = rayQueryGetIntersectionTEXT(query, false);
                waterDistance += frontFace ? t : -t;
                waterCrossings += frontFace ? -1 : 1;
            }
            if (!frontFace) continue;
            vec2 uv = decodeBarycentricUv(rec.uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
            vec4 texel = blockTexel(uv);
            if (texel.a > GLASS_OPAQUE_ALPHA) {
                rayQueryConfirmIntersectionEXT(query);
                continue;
            }
            float cosine = abs(dot(dir, decodeOctDirection(rec.frame.x)));
            float slab = glassRunBlocks(triFlags) / max(cosine, 0.5);
            transmittance *= glassTint(texel, rec, slab);
            if ((triFlags & TRI_FLAG_GLASS_SEAM) == 0u) {
                float fresnel = dielectricFresnel(cosine, submerged ? WATER_IOR : 1.0, activeGlassIor());
                transmittance *= 1.0 - slabReflectance(fresnel);
            }
        }
        if (all(equal(transmittance, vec3(0.0)))) rayQueryTerminateEXT(query);
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) return vec3(0.0);
    if (waterCrossings > 0) waterDistance += maxDist;
    return transmittance * waterBeerLambert(waterDistance);
}

#endif
