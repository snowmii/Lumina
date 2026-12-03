bool atCandidateBlocks(LuminaGeometryInfo info, uint recordIndex, uvec4 uvFlags, vec2 barycentric) {
    uint layer = luminaRecordLayer(uvFlags);
    bool feature = (info.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u;
    bool glass = layer == 1u && !feature;
    if (glass && (uvFlags.w & LUMINA_TRI_FLAG_WATER) != 0u) return false;
    LuminaTriangleRecord rec = info.fallbackRecords.records[recordIndex];
    vec4 texel = luminaRecordTexel(info, rec.uvFlags.w, luminaRecordBarycentricUv(uvFlags, barycentric), 0.0);
    if (layer == 1u && feature) {
        float alpha = texel.a;
        uint matFlags = luminaRecordMaterialFlags(info, rec.uvFlags.w);
        if ((matFlags & 2u) != 0u) alpha *= unpackUnorm4x8(rec.frame.z).a;
        return alpha >= LUMINA_FEATURE_OPAQUE_ALPHA;
    }
    bool opaque, transmits;
    if (!glass) {
        float alpha = texel.a;
        uint matFlags = luminaRecordMaterialFlags(info, rec.uvFlags.w);
        if ((matFlags & 2u) != 0u) alpha *= unpackUnorm4x8(rec.frame.z).a;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), float(layer), opaque, transmits);
        return opaque || transmits;
    }
    luminaHitOpacity(vec4(0.0, 0.0, 0.0, texel.a), 0.0, opaque, transmits);
    return opaque;
}

vec3 atTransmittance(vec3 origin, vec3 direction, float maxDistance) {
    if (maxDistance <= LUMINA_RAY_T_MIN) return vec3(0.0);
    rayQueryEXT query;
#ifdef LUMINA_SOLID_DIELECTRICS
    vec3 transmittance = vec3(1.0);
    float waterExitT = maxDistance;
    bool exitsWater = false;
    float minGlassFrontT = maxDistance + 1.0;
    float glassBackT = maxDistance + 1.0;
    vec3 glassBackTransmittance = vec3(1.0);
#endif
    uint queryFlags = gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT
        | gl_RayFlagsCullBackFacingTrianglesEXT;
#ifdef LUMINA_SOLID_DIELECTRICS
    if (luminaInMedium) queryFlags = gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT;
#endif
    uint shadowMask = 0x5fu | LUMINA_VIEWER_INSTANCE_MASK;
#if defined(LUMINA_PROXY_REQUEST_BINDING) && defined(LUMINA_FLAG_SHADOW_PROXIES)
    shadowMask |= LUMINA_PROXY_INSTANCE_MASK;
    float proxyT = maxDistance;
    uint proxySlot = 0xFFFFFFFFu;
#endif
    rayQueryInitializeEXT(query, sceneTlas, queryFlags,
        shadowMask, origin, LUMINA_RAY_T_MIN, direction, maxDistance);
    while (rayQueryProceedEXT(query)) {
#if defined(LUMINA_PROXY_REQUEST_BINDING) && defined(LUMINA_FLAG_SHADOW_PROXIES)
        if (rayQueryGetIntersectionTypeEXT(query, false) == gl_RayQueryCandidateIntersectionAABBEXT) {
            float distance = luminaIntersectSectionProxy(
                rayQueryGetIntersectionObjectRayOriginEXT(query, false),
                rayQueryGetIntersectionObjectRayDirectionEXT(query, false), LUMINA_RAY_T_MIN, proxyT);
            if (distance >= 0.0 && distance < proxyT) {
                proxyT = distance;
                proxySlot = uint(rayQueryGetIntersectionInstanceIdEXT(query, false));
            }
            continue;
        }
#endif
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        uint tableIndex = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xffffffu) +
            rayQueryGetIntersectionGeometryIndexEXT(query, false);
        LuminaGeometryInfo candidateGeometry = geometry[tableIndex];
        if (uint64_t(candidateGeometry.fallbackRecords) == 0ul) {
            rayQueryConfirmIntersectionEXT(query);
            continue;
        }
        uint primitive = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        bool sharedSecond;
        uint recordIndex = luminaRecordIndex(primitive, candidateGeometry.quadCount, sharedSecond);
        uvec4 uvFlags = luminaRecordUvFlags(candidateGeometry.fallbackRecords.records[recordIndex].uvFlags, sharedSecond);
#ifdef LUMINA_SOLID_DIELECTRICS
        uint layer = luminaRecordLayer(uvFlags);
        if (layer == 1u) {
            if ((candidateGeometry.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u) {
                if (!rayQueryGetIntersectionFrontFaceEXT(query, false)) continue;
                LuminaTriangleRecord rec = candidateGeometry.fallbackRecords.records[recordIndex];
                vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
                vec4 texel = luminaRecordTexel(candidateGeometry, rec.uvFlags.w, luminaRecordBarycentricUv(uvFlags, bary), 0.0);
                vec4 tint = unpackUnorm4x8(rec.frame.z);
                uint matFlags = luminaRecordMaterialFlags(candidateGeometry, rec.uvFlags.w);
                float alpha = texel.a * ((matFlags & LUMINA_VERTEX_ALPHA_FLAG) != 0u ? tint.a : 1.0);
                if (alpha < 0.01) continue;
                if (alpha >= LUMINA_FEATURE_OPAQUE_ALPHA) {
                    rayQueryConfirmIntersectionEXT(query);
                    continue;
                }
                vec3 linearColor = luminaAtlasSrgbToLinear(clamp(texel.rgb * tint.rgb, vec3(0.0), vec3(1.0)));
                transmittance *= mix(vec3(1.0), linearColor, alpha);
                continue;
            }
            if ((uvFlags.w & LUMINA_TRI_FLAG_WATER) != 0u) {
                if ((uvFlags.w & LUMINA_TRI_FLAG_SUBMERGED) != 0u) continue;
                if (!rayQueryGetIntersectionFrontFaceEXT(query, false)) {
                    exitsWater = true;
                    waterExitT = min(waterExitT, rayQueryGetIntersectionTEXT(query, false));
                }
                vec3 normal = luminaDecodeDirection(candidateGeometry.fallbackRecords.records[recordIndex].frame.x);
                float cosIncident = clamp(abs(dot(direction, normal)), 0.0, 1.0);
                transmittance *= 1.0 - luminaDielectricFresnel(cosIncident, 1.0, LUMINA_WATER_IOR);
                continue;
            }
            if (!rayQueryGetIntersectionFrontFaceEXT(query, false)) {
                if (!luminaInMedium || (uvFlags.w & LUMINA_TRI_FLAG_GLASS_SEAM) != 0u) continue;
                float backT = rayQueryGetIntersectionTEXT(query, false);
                if (backT >= glassBackT) continue;
                vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
                vec4 texel = luminaTextureTexel(candidateGeometry, luminaRecordBarycentricUv(uvFlags, bary), 0.0);
                if (texel.a >= 0.99) {
                    rayQueryConfirmIntersectionEXT(query);
                    continue;
                }
                uvec4 frame = candidateGeometry.fallbackRecords.records[recordIndex].frame;
                float ior = luminaGlassIor();
                float cosIncident = clamp(abs(dot(direction, luminaDecodeDirection(frame.x))), 0.0, 1.0);
                float fresnel = luminaDielectricFresnel(cosIncident, ior, 1.0);
                glassBackT = backT;
                glassBackTransmittance = luminaGlassTransmittance(texel, unpackUnorm4x8(frame.z).rgb, backT)
                    * (1.0 - fresnel);
                continue;
            }
            vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
            vec4 texel = luminaTextureTexel(candidateGeometry, luminaRecordBarycentricUv(uvFlags, bary), 0.0);
            if (texel.a >= 0.99) {
                rayQueryConfirmIntersectionEXT(query);
                continue;
            }
            uvec4 frame = candidateGeometry.fallbackRecords.records[recordIndex].frame;
            float ior = luminaGlassIor();
            float cosIncident = clamp(abs(dot(direction, luminaDecodeDirection(frame.x))), 0.0, 1.0);
            float cosTransmitted = sqrt(max(1.0 - (1.0 - cosIncident * cosIncident) / (ior * ior), 0.25));
            float slab = (uvFlags.w & LUMINA_TRI_FLAG_GLASS_SEAM) != 0u ? 0.0
                : luminaSlabReflectance(luminaDielectricFresnel(cosIncident, 1.0, ior));
            minGlassFrontT = min(minGlassFrontT, rayQueryGetIntersectionTEXT(query, false));
            transmittance *= luminaGlassTransmittance(texel, unpackUnorm4x8(frame.z).rgb,
                luminaGlassRunBlocks(uvFlags.w) / cosTransmitted) * (1.0 - slab);
            continue;
        }
        if (!rayQueryGetIntersectionFrontFaceEXT(query, false)) continue;
        LuminaTriangleRecord rec = candidateGeometry.fallbackRecords.records[recordIndex];
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        vec4 texel = luminaRecordTexel(candidateGeometry, rec.uvFlags.w, luminaRecordBarycentricUv(uvFlags, bary), 0.0);
        float alpha = texel.a;
        uint matFlags = luminaRecordMaterialFlags(candidateGeometry, rec.uvFlags.w);
        if ((matFlags & 2u) != 0u) alpha *= unpackUnorm4x8(rec.frame.z).a;
        bool opaque, transmits;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), float(layer), opaque, transmits);
        bool blocks = opaque || transmits;
#else
        bool blocks = atCandidateBlocks(candidateGeometry, recordIndex, uvFlags, rayQueryGetIntersectionBarycentricsEXT(query, false));
#endif
        if (blocks) rayQueryConfirmIntersectionEXT(query);
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
#if defined(LUMINA_PROXY_REQUEST_BINDING) && defined(LUMINA_FLAG_SHADOW_PROXIES)
        if (proxySlot != 0xFFFFFFFFu) luminaFlagProxySlot(proxySlot);
#endif
#ifdef LUMINA_SOLID_DIELECTRICS
        if (exitsWater) transmittance *= luminaWaterBeerLambert(waterExitT);
        if (luminaInMedium && glassBackT < minGlassFrontT) transmittance *= glassBackTransmittance;
        return transmittance;
#else
        return vec3(1.0);
#endif
    }
#if defined(LUMINA_PROXY_REQUEST_BINDING) && defined(LUMINA_FLAG_SHADOW_PROXIES)
    uint hitAttr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xFFFFFFu) +
        rayQueryGetIntersectionGeometryIndexEXT(query, true);
    if ((geometry[hitAttr].flags & LUMINA_INDEXED_TEXTURE_FLAG) == 0u) {
        luminaFlagProxySlot(uint(rayQueryGetIntersectionInstanceIdEXT(query, true)));
    }
#endif
    return vec3(0.0);
}
