#ifndef LUMINA_SCENE_TRANSMISSION_GLSL
#define LUMINA_SCENE_TRANSMISSION_GLSL

#include "core/settings.glsl"
#include "material/dielectric.glsl"
#include "material/pack_material.glsl"
#include "scene/material_atlas.glsl"
#include "scene/query.glsl"
#include "scene/water_waves.glsl"

struct InterfaceStep {
    vec3 origin, dir, throughput, glassVolumeTint;
    float coneWidth, mediumIor;
    bool inMedium, hadTir;
    uint seed;
};

struct InterfaceOutcome {
    bool hitTerrainDielectric, tookReflection, waterGlint;
    vec3 hitPos, candOrigin, candDir, candWeight;
};

vec3 translucentTint(vec4 c) {
    return mix(vec3(1.0), srgbToLinear(clamp(c.rgb, 0.0, 1.0)), clamp(c.a, 0.0, 1.0));
}

float activeGlassIor() {
    return traceParams.w > 0.0 ? traceParams.w : 1.5;
}

float glassRunBlocks(uint f) {
    uint c = (f >> TRI_THICKNESS_SHIFT) & TRI_THICKNESS_MASK;
    return c > TRI_THICKNESS_PANE ? float(c - 1u) : 1.0;
}

vec3 glassTint(vec4 texel, TriangleRecord rec, float dist) {
    return glassBeerLambert(srgbToLinear(clamp(texel.rgb * unpackUnorm4x8(rec.frame.z).rgb, 0.0, 1.0)), texel.a, dist);
}

bool stepInterface(
    SceneHit hit, float coneSpread, bool stochasticReflect,
    inout InterfaceStep st, out InterfaceOutcome outEv
) {
    outEv = InterfaceOutcome(false, false, false, st.origin + st.dir * hit.t, vec3(0.0), vec3(0.0), vec3(0.0));
    GeometryInfo geom = geometry[hit.geomIndex];
    if (geom.recordsAddress == uvec2(0u)) return false;

    TriangleRecord rec = loadTriangleRecord(geom, hit.primIndex);
    vec2 uv = decodeBarycentricUv(rec.uvFlags, hit.bary);
    vec3 rawN = decodeOctDirection(rec.frame.x);
    st.coneWidth += hit.t * coneSpread;

    if (geometryIsIndexed(geom)) {
        uint matFlags = featureMaterialFlags(rec.uvFlags.w);
        vec3 pushN = (matFlags & GEOM_PARTICLE) != 0u ? st.dir : rawN;
        st.throughput *= translucentTint(featureColor(rec, matFlags, featureUv(matFlags, uv)));
        st.origin = offsetRayOrigin(outEv.hitPos, pushN, st.dir);
        return aliveThroughput(st.throughput);
    }

    outEv.hitTerrainDielectric = true;
    uint flags = rec.uvFlags.w;
    bool water = (flags & TRI_FLAG_WATER) != 0u;
    bool submerged = (flags & TRI_FLAG_SUBMERGED) != 0u;
    bool back = hit.backFace;
    bool pane = !water && ((flags >> TRI_THICKNESS_SHIFT) & TRI_THICKNESS_MASK) == TRI_THICKNESS_PANE;
    vec3 facing = dot(st.dir, rawN) < 0.0 ? rawN : -rawN;

    if ((water && back) || (!back && submerged && st.inMedium)) st.throughput *= waterBeerLambert(hit.t);
    if (pane && back) {
        st.origin = offsetRayOrigin(outEv.hitPos, rawN, st.dir);
        return true;
    }
    if (!water && (flags & TRI_FLAG_GLASS_SEAM) != 0u) {
        vec4 texel = hit.hasGlassTexel ? unpackUnorm4x8(hit.glassTexelPacked) : blockTexel(uv);
        st.throughput *= glassTint(texel, rec, glassRunBlocks(flags) / max(abs(dot(st.dir, facing)), 0.5));
        st.inMedium = true;
        st.origin = offsetRayOrigin(outEv.hitPos, rawN, st.dir);
        return aliveThroughput(st.throughput);
    }

    float gIor = activeGlassIor();
    vec3 normal = facing;
    if (water && waterWaveNormals()) {
        vec3 n = waterWaveNormal(outEv.hitPos, rawN, st.dir, st.coneWidth) * (dot(facing, rawN) < 0.0 ? -1.0 : 1.0);
        if (dot(n, -st.dir) > 0.0) normal = n;
    } else {
        float mip = clamp(log2(max(st.coneWidth * 16.0, 1.0)), 0.0, cacheParams.w);
        SampledMaterial sm = sampleMaterial(0u, uv, uv, mip, true);
        if (sm.mapped) {
            vec2 xy = sm.normalAo.rg * 2.0 - 1.0;
            if (dot(xy, xy) >= 0.0001) {
                vec3 gn, tg, bt;
                buildFaceFrame(rec.frame, flags, rawN, gn, tg, bt);
                vec3 m = normalize(vec3(xy, sqrt(max(1.0 - dot(xy, xy), 0.0))));
                vec3 n = normalize(tg * m.x + bt * m.y + gn * m.z) * (dot(facing, rawN) < 0.0 ? -1.0 : 1.0);
                if (dot(n, -st.dir) > 0.0) normal = n;
            }
            if (!water) gIor = packGlassIor(sm.props, gIor);
        }
    }

    InterfaceEvent ev = computeInterfaceEvent(st.dir, normal, water, back, submerged, pane, gIor);
    if (!pane && !ev.totalInternal && dot(ev.refracted, facing) >= 0.0) {
        normal = facing;
        ev = computeInterfaceEvent(st.dir, normal, water, back, submerged, false, gIor);
    }
    vec3 reflected = reflect(st.dir, normal);
    if (dot(reflected, facing) <= 0.0) reflected = reflect(st.dir, facing);

    bool reflects = ev.totalInternal || (stochasticReflect && nextFloat(st.seed) < ev.reflectance);
    if (!stochasticReflect && !ev.totalInternal && ev.reflectance > 0.0) {
        outEv.candOrigin = offsetRayOrigin(outEv.hitPos, rawN, reflected);
        outEv.candDir = reflected;
        outEv.candWeight = st.throughput * ev.reflectance * (!water && !pane && back ? st.glassVolumeTint : vec3(1.0));
        if (water && !back) {
            bool hasSun = celestialParams.x > 0.0 && sunDirection.y > HORIZON_OFFSET;
            bool hasMoon = !hasSun && celestialParams.y > 0.0 && -sunDirection.y > HORIZON_OFFSET;
            if (hasSun || hasMoon) {
                vec3 celDir = normalize(sunDirection.xyz) * (hasSun ? 1.0 : -1.0);
                vec3 flatRefl = reflect(st.dir, facing);
                outEv.waterGlint = dot(flatRefl, celDir) >= cos(celestialParams.z + 0.25)
                    || dot(reflected, celDir) >= cos(celestialParams.z);
            }
        }
    }

    outEv.tookReflection = reflects;
    if (reflects) {
        if (ev.totalInternal) st.hadTir = true;
        st.dir = reflected;
    } else {
        vec3 tint = vec3(1.0);
        if (!water && !back) {
            vec4 texel = hit.hasGlassTexel ? unpackUnorm4x8(hit.glassTexelPacked) : blockTexel(uv);
            tint = glassTint(texel, rec, glassRunBlocks(flags) / max(abs(dot(ev.refracted, normal)), 0.5));
        }
        st.throughput *= tint * ev.radianceScale * (stochasticReflect ? 1.0 : 1.0 - ev.reflectance);
        if (!pane) {
            st.inMedium = water ? !back : (!back || submerged);
            st.mediumIor = ev.ior.y;
            if (!water) st.glassVolumeTint = tint;
            st.dir = ev.refracted;
        }
    }
    st.origin = dielectricStepOrigin(outEv.hitPos, rawN, st.dir, back && !reflects && !st.inMedium);
    return aliveThroughput(st.throughput);
}

vec3 shadowTransmittance(
    vec3 origin, vec3 dir, float maxDist, bool inMedium, bool inWater, bool distant, uint instanceMask
) {
    vec3 trans = vec3(1.0);
    float waterDist = 0.0;
    int waterCrossings = inWater ? 1 : 0;

    // Rays from air skip back faces, so one that met water goes again for the surfaces it left through.
    uint facing = inMedium ? gl_RayFlagsNoneEXT : gl_RayFlagsCullBackFacingTrianglesEXT;
    while (true) {
        rayQueryEXT query;
        rayQueryInitializeEXT(query, sceneTlas, gl_RayFlagsTerminateOnFirstHitEXT | facing, instanceMask, origin, 0.0, dir, maxDist);
#ifdef TRACE_PROXIES
        float proxyT = maxDist;
        uint proxySection = 0u;
#endif
        while (rayQueryProceedEXT(query)) {
#ifdef TRACE_PROXIES
            if (rayQueryGetIntersectionTypeEXT(query, false) == gl_RayQueryCandidateIntersectionAABBEXT) {
                float t = proxyCandidateT(query, 0.0, proxyT);
                if (t >= 0.0 && t < proxyT) {
                    proxyT = t;
                    proxySection = uint(rayQueryGetIntersectionInstanceIdEXT(query, false));
                }
                continue;
            }
#endif
            uint customIndex = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false);
            bool isFeature = (customIndex & CUSTOM_INDEX_FEATURE_FLAG) != 0u;
            bool front = rayQueryGetIntersectionFrontFaceEXT(query, false);
            if (!front && isFeature) continue;

            uint geomIndex = (customIndex & CUSTOM_INDEX_GEOM_MASK) + rayQueryGetIntersectionGeometryIndexEXT(query, false);
            GeometryInfo geom = geometry[geomIndex];
            if (geom.recordsAddress == uvec2(0u)) continue;

            TriangleRecord rec = loadTriangleRecord(geom, rayQueryGetIntersectionPrimitiveIndexEXT(query, false));
            uint flags = rec.uvFlags.w;

            if (isFeature) {
                uint mf = featureMaterialFlags(flags);
                vec2 uv = decodeBarycentricUv(rec.uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
                vec4 c = featureColor(rec, mf, featureUv(mf, uv));
                if (blends(flags)) {
                    if ((mf & GEOM_UNLIT) == 0u) trans *= 1.0 - c.a;
                } else if ((flags & TRI_LAYER_MASK) == TRI_LAYER_TRANSLUCENT && c.a < FEATURE_OPAQUE_ALPHA) {
                    if (c.a >= VISIBLE_ALPHA) trans *= translucentTint(c);
                } else if (c.a >= cutoutAlpha(mf)) {
                    rayQueryConfirmIntersectionEXT(query);
                }
            } else if ((flags & TRI_LAYER_MASK) != TRI_LAYER_TRANSLUCENT) {
                vec2 uv = decodeBarycentricUv(rec.uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
                float alpha = front ? blockTexel(uv).a : 0.0;
                if (blends(flags)) trans *= 1.0 - alpha;
                else if (alpha >= CUTOUT_ALPHA) rayQueryConfirmIntersectionEXT(query);
            } else if ((flags & TRI_FLAG_WATER) != 0u) {
                float t = rayQueryGetIntersectionTEXT(query, false);
                waterDist += front ? -t : t;
                waterCrossings += front ? 1 : -1;
                trans *= 1.0 - dielectricFresnel(abs(dot(dir, decodeOctDirection(rec.frame.x))), 1.0, WATER_IOR);
            } else {
                bool submerged = (flags & TRI_FLAG_SUBMERGED) != 0u;
                if (submerged) {
                    float t = rayQueryGetIntersectionTEXT(query, false);
                    waterDist += front ? t : -t;
                    waterCrossings += front ? -1 : 1;
                }
                if (!front) continue;
                vec2 uv = decodeBarycentricUv(rec.uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
                vec4 texel = blockTexel(uv);
                if (texel.a > GLASS_OPAQUE_ALPHA) {
                    rayQueryConfirmIntersectionEXT(query);
                    continue;
                }
                float cosN = abs(dot(dir, decodeOctDirection(rec.frame.x)));
                float gIor = activeGlassIor();
                float outsideIor = submerged ? WATER_IOR : 1.0;
                float eta = outsideIor / gIor;
                float cosT = sqrt(max(1.0 - (1.0 - cosN * cosN) * eta * eta, 0.25));
                trans *= glassTint(texel, rec, glassRunBlocks(flags) / cosT);
                if ((flags & TRI_FLAG_GLASS_SEAM) == 0u) {
                    trans *= 1.0 - slabReflectance(dielectricFresnel(cosN, outsideIor, gIor));
                }
            }
            if (all(equal(trans, vec3(0.0)))) rayQueryTerminateEXT(query);
        }
        bool blocked = rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT;
#ifdef TRACE_PROXIES
        if (proxyT < (blocked ? rayQueryGetIntersectionTEXT(query, true) : maxDist)) requestSection(proxySection);
#endif
        if (blocked) return vec3(0.0);
        if (facing != gl_RayFlagsCullBackFacingTrianglesEXT || waterDist == 0.0) break;
        facing = gl_RayFlagsCullFrontFacingTrianglesEXT | gl_RayFlagsCullOpaqueEXT;
    }
    return trans * waterBeerLambert(waterDist + (!distant && waterCrossings > 0 ? maxDist : 0.0));
}

#endif
