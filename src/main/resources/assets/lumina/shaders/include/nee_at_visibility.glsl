bool atCandidateBlocks(uint table, uint flags, LuminaTriangleRecord record, vec2 barycentric, float layer) {
    float alpha = luminaCandidateAlpha(geometry[table], luminaRecordBarycentricUv(record.uv01, record.uv2Meta, barycentric));
    if ((flags & 2u) != 0u) alpha *= unpackUnorm4x8(record.frame.w).a;
    bool opaque, transmits;
    luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layer, opaque, transmits);
    return opaque || transmits;
}

bool atGlassBlocks(uint table, LuminaTriangleRecord record, vec2 barycentric, vec3 direction, inout vec3 transmittance) {
    if ((record.uv2Meta.z & LUMINA_TRI_FLAG_WATER) != 0u) return false;
    vec4 texel = luminaTextureTexel(geometry[table], luminaRecordBarycentricUv(record.uv01, record.uv2Meta, barycentric));
    bool opaque, transmits;
    luminaHitOpacity(vec4(0.0, 0.0, 0.0, texel.a), 0.0, opaque, transmits);
    if (opaque) return true;
    float cosIncident = -dot(luminaRecordNormal(record), direction);
    if (cosIncident > 0.0) {
        transmittance *= luminaGlassTint(texel, record) * (1.0 - luminaGlassSlabReflectance(cosIncident, traceParams.w));
    }
    return false;
}

vec3 atTransmittance(vec3 origin, vec3 direction, float maxDistance) {
    if (maxDistance <= LUMINA_RAY_T_MIN) return vec3(0.0);
    rayQueryEXT query;
    LUMINA_PROFILE_BEGIN(shadowInit);
    rayQueryInitializeEXT(query, sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT,
        0x5fu, origin, LUMINA_RAY_T_MIN, direction, maxDistance);
    LUMINA_PROFILE_END(17, shadowInit);
    uint lastTableIndex = 0xffffffffu;
    uint curFlags = 0u;
    LuminaTriangleRecordBuffer curFallbackRecords;
    vec3 transmittance = vec3(1.0);
    while (true) {
        LUMINA_PROFILE_BEGIN(shadowTraversal);
        bool proceed = rayQueryProceedEXT(query);
        LUMINA_PROFILE_END(14, shadowTraversal);
        if (!proceed) break;
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        uint tableIndex = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xffffffu) +
            rayQueryGetIntersectionGeometryIndexEXT(query, false);
        if (tableIndex != lastTableIndex) {
            lastTableIndex = tableIndex;
            curFlags = geometry[tableIndex].flags;
            curFallbackRecords = geometry[tableIndex].fallbackRecords;
        }
        if (uint64_t(curFallbackRecords) == 0ul) {
            rayQueryConfirmIntersectionEXT(query);
            continue;
        }
        LUMINA_PROFILE_BEGIN(shadowCandidate);
        LuminaTriangleRecord record = curFallbackRecords.records[geometry[tableIndex].primitiveRefBase +
            rayQueryGetIntersectionPrimitiveIndexEXT(query, false)];
        vec2 barycentric = rayQueryGetIntersectionBarycentricsEXT(query, false);
        float layer = luminaRecordLayer(record.uv2Meta);
        bool blocks = layer > 0.5 && layer < 1.5
            ? atGlassBlocks(tableIndex, record, barycentric, direction, transmittance)
            : atCandidateBlocks(tableIndex, curFlags, record, barycentric, layer);
        LUMINA_PROFILE_END(15, shadowCandidate);
        if (blocks) rayQueryConfirmIntersectionEXT(query);
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) return transmittance;
#ifdef LUMINA_PROXY_REQUEST_BINDING
    uint committedTable = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xffffffu) +
        rayQueryGetIntersectionGeometryIndexEXT(query, true);
    if ((geometry[committedTable].flags & 8u) == 0u) luminaFlagProxySlot(committedTable >> 1u);
#endif
    return vec3(0.0);
}
