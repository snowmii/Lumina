bool atCandidateBlocks(LuminaGeometryInfo info, LuminaTriangleRecord record, vec2 barycentric) {
    float layer = luminaRecordLayer(record.uv2Meta);
    bool glass = layer > 0.5 && layer < 1.5;
    if (glass && (record.uv2Meta.z & LUMINA_TRI_FLAG_WATER) != 0u) return false;
    vec4 texel = luminaTextureTexel(info, luminaRecordBarycentricUv(record.uv01, record.uv2Meta, barycentric));
    bool opaque, transmits;
    if (!glass) {
        float alpha = texel.a;
        if ((info.flags & 2u) != 0u) alpha *= unpackUnorm4x8(record.frame.w).a;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layer, opaque, transmits);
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
#endif
    LUMINA_PROFILE_BEGIN(shadowInit);
    uint queryFlags = gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT
        | gl_RayFlagsCullBackFacingTrianglesEXT;
#ifdef LUMINA_SOLID_DIELECTRICS
    if (luminaInMedium) queryFlags = gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT;
#endif
    rayQueryInitializeEXT(query, sceneTlas, queryFlags,
        0x5fu, origin, LUMINA_RAY_T_MIN, direction, maxDistance);
    LUMINA_PROFILE_END(17, shadowInit);
    while (true) {
        LUMINA_PROFILE_BEGIN(shadowTraversal);
        bool proceed = rayQueryProceedEXT(query);
        LUMINA_PROFILE_END(14, shadowTraversal);
        if (!proceed) break;
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        uint tableIndex = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xffffffu) +
            rayQueryGetIntersectionGeometryIndexEXT(query, false);
        LuminaGeometryInfo candidateGeometry = geometry[tableIndex];
        if (uint64_t(candidateGeometry.fallbackRecords) == 0ul) {
            rayQueryConfirmIntersectionEXT(query);
            continue;
        }
        LUMINA_PROFILE_BEGIN(shadowCandidate);
        LuminaTriangleRecord record = candidateGeometry.fallbackRecords.records[candidateGeometry.primitiveRefBase +
            rayQueryGetIntersectionPrimitiveIndexEXT(query, false)];
#ifdef LUMINA_SOLID_DIELECTRICS
        uint layer = record.uv2Meta.z & LUMINA_TRI_LAYER_MASK;
        if (layer == 1u) {
            if ((record.uv2Meta.z & LUMINA_TRI_FLAG_WATER) != 0u) {
                if ((record.uv2Meta.z & LUMINA_TRI_FLAG_SUBMERGED) != 0u) continue;
                if (!rayQueryGetIntersectionFrontFaceEXT(query, false)) {
                    exitsWater = true;
                    waterExitT = min(waterExitT, rayQueryGetIntersectionTEXT(query, false));
                }
                float cosIncident = clamp(abs(dot(direction, luminaRecordNormal(record))), 0.0, 1.0);
                transmittance *= 1.0 - luminaDielectricFresnel(cosIncident, 1.0, LUMINA_WATER_IOR);
                continue;
            }
            if (!rayQueryGetIntersectionFrontFaceEXT(query, false)) continue;
            vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
            vec4 texel = textureLod(blockAtlas, luminaRecordBarycentricUv(record.uv01, record.uv2Meta, bary), 0.0);
            if (texel.a >= 0.99) {
                rayQueryConfirmIntersectionEXT(query);
                continue;
            }
            float ior = luminaGlassIor();
            float cosIncident = clamp(abs(dot(direction, luminaRecordNormal(record))), 0.0, 1.0);
            float cosTransmitted = sqrt(max(1.0 - (1.0 - cosIncident * cosIncident) / (ior * ior), 0.25));
            float slab = (record.uv2Meta.z & LUMINA_TRI_FLAG_GLASS_SEAM) != 0u ? 0.0
                : luminaSlabReflectance(luminaDielectricFresnel(cosIncident, 1.0, ior));
            transmittance *= luminaGlassTransmittance(texel, unpackUnorm4x8(record.frame.w).rgb,
                luminaGlassRunBlocks(record.uv2Meta.z) / cosTransmitted) * (1.0 - slab);
            continue;
        }
        if (!rayQueryGetIntersectionFrontFaceEXT(query, false)) continue;
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        vec4 texel = luminaTextureTexel(candidateGeometry, luminaRecordBarycentricUv(record.uv01, record.uv2Meta, bary));
        float alpha = texel.a;
        if ((candidateGeometry.flags & 2u) != 0u) alpha *= unpackUnorm4x8(record.frame.w).a;
        bool opaque, transmits;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), float(layer), opaque, transmits);
        bool blocks = opaque || transmits;
#else
        bool blocks = atCandidateBlocks(candidateGeometry, record, rayQueryGetIntersectionBarycentricsEXT(query, false));
#endif
        LUMINA_PROFILE_END(15, shadowCandidate);
        if (blocks) rayQueryConfirmIntersectionEXT(query);
    }
#ifdef LUMINA_SOLID_DIELECTRICS
    if (exitsWater) transmittance *= luminaWaterBeerLambert(waterExitT);
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) return transmittance;
#else
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) return vec3(1.0);
#endif
#ifdef LUMINA_PROXY_REQUEST_BINDING
    uint committedTable = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xffffffu) +
        rayQueryGetIntersectionGeometryIndexEXT(query, true);
    luminaFlagProxySlot(committedTable >> 1u);
#endif
    return vec3(0.0);
}
