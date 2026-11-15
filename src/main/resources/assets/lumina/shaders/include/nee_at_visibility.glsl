bool atCandidateBlocks(uint table, uint flags, LuminaTriangleRecord record, vec2 barycentric, float layer) {
    if (layer > 0.5 && layer < 1.5) return false;
    float alpha = luminaCandidateAlpha(geometry[table], luminaRecordBarycentricUv(record.uv01, record.uv2Meta, barycentric));
    if ((flags & 2u) != 0u) alpha *= unpackUnorm4x8(record.frame.w).a;
    bool opaque, transmits;
    luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layer, opaque, transmits);
    return opaque || transmits;
}

bool atVisible(vec3 origin, vec3 direction, float maxDistance) {
    if (maxDistance <= LUMINA_RAY_T_MIN) return false;
    rayQueryEXT query;
    LUMINA_PROFILE_BEGIN(shadowInit);
    rayQueryInitializeEXT(query, sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT,
        0x5fu, origin, LUMINA_RAY_T_MIN, direction, maxDistance);
    LUMINA_PROFILE_END(17, shadowInit);
    uint lastTableIndex = 0xffffffffu;
    uint curFlags = 0u;
    LuminaTriangleRecordBuffer curFallbackRecords;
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
        bool blocks = atCandidateBlocks(tableIndex, curFlags, record, rayQueryGetIntersectionBarycentricsEXT(query, false),
            luminaRecordLayer(record.uv2Meta));
        LUMINA_PROFILE_END(15, shadowCandidate);
        if (blocks) rayQueryConfirmIntersectionEXT(query);
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) return true;
#ifdef LUMINA_PROXY_REQUEST_BINDING
    uint committedTable = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xffffffu) +
        rayQueryGetIntersectionGeometryIndexEXT(query, true);
    if ((geometry[committedTable].flags & 8u) == 0u) luminaFlagProxySlot(committedTable >> 1u);
#endif
    return false;
}
