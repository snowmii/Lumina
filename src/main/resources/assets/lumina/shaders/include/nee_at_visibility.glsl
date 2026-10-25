// A light connection needs occlusion testing with gl_RayFlagsTerminateOnFirstHitEXT.
// Hardware-opaque blockers terminate immediately without running any candidate code.
bool atVisible(vec3 origin, vec3 direction, float maxDistance) {
    if (maxDistance <= LUMINA_RAY_T_MIN) return false;
    rayQueryEXT query;
    LUMINA_PROFILE_BEGIN(shadowInit);
    rayQueryInitializeEXT(query, sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT,
        luminaRayMask(origin, 0x7fu), origin, LUMINA_RAY_T_MIN, direction, maxDistance); // 0x80: particles cast no shadow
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
        vec2 uv = luminaRecordBarycentricUv(record.uv01, record.uv2Meta, rayQueryGetIntersectionBarycentricsEXT(query, false));
        float alpha = luminaCandidateAlpha(geometry[tableIndex], uv);
        if ((curFlags & 2u) != 0u) alpha *= unpackUnorm4x8(record.frame.w).a;
        bool opaque, transmits;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), luminaRecordLayer(record.uv2Meta), opaque, transmits);
        LUMINA_PROFILE_END(15, shadowCandidate);
        // Visibility needs any blocker. Committing with TerminateOnFirstHit terminates the query immediately.
        if (opaque || transmits) rayQueryConfirmIntersectionEXT(query);
    }
    return rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT;
}

// Brightness swing of underwater caustics around the flat-surface irradiance.
const float AT_WATER_CAUSTIC_STRENGTH = 0.8;

// From inside water toward a distant light: one ray along the in-water direction finds the
// horizontal surface. Visibility and the light direction stay on the flat surface: bending by the
// mapped normal would take a sun direction off its disk and cast ripple shadows. The waves only
// scale brightness by how they focus light at this depth (a first-order caustic Jacobian,
// softened by tanh so its mean stays one). `below` is the receiver's path under the water before
// `origin` (glass, air) as water-equivalent vertical depth: a ripple's tilt spreads n_w/n_m times
// wider in a medium m, so the caustic keeps focusing down to a room under glass. Transmission excludes the water-to-air radiance
// scale, which the caller owns.
bool atWaterExit(vec3 origin, vec3 inWater, float reach, float waterIor, float below,
    vec3 lightDirection, out vec3 exitOrigin, out float distance, out vec3 transmission) {
    LuminaBounceHit hit;
    if (!luminaRayQueryNearestMaterial(origin, inWater, reach, 0.0, 0.0, hit)) return false;
    if (!hit.translucentLayer || !hit.isWater || abs(hit.ior - waterIor) > 1e-4 ||
        abs(hit.geometricNormal.y) < 0.999999 || reach <= hit.distance) return false;
    vec3 n = luminaDielectricInterfaceNormal(hit, inWater);
    float focus = (hit.distance * abs(inWater.y) + below) * (1.0 - 1.0 / waterIor) * luminaWaterNormalDivergence(hit);
    float caustic = 1.0 + AT_WATER_CAUSTIC_STRENGTH * tanh(focus);
    // Fresnel reciprocity avoids reconstructing a grazing air cosine from a near-critical water angle.
    float fresnel = luminaDielectricFresnel(clamp(-dot(n, lightDirection), 0.0, 1.0), 1.0, waterIor);
    distance = hit.distance;
    exitOrigin = luminaOffsetRayOrigin(hit.position, n, lightDirection);
    transmission = luminaWaterBeerLambert(distance) * clamp(hit.transmissionWeight, 0.0, 1.0) *
        (1.0 - fresnel) * caustic;
    return true;
}

const int AT_GLASS_CROSSINGS = 4;

// Walks still water cells of `table`'s map from `origin` toward the surface. Leaves `origin` in the
// last water cell and returns the distance walked; `probe` caps atWaterExit's ray to that cell
// when air lies beyond it, else it keeps the remaining reach.
// ponytail: the map holds no entities, so a mob or player in a walked water cell casts no shadow;
// only the last cell's probe meets them. Trace the whole column if that shows.
float atWalkWater(inout vec3 origin, vec3 dir, uint table, float reach, out float probe) {
    probe = reach;
    LuminaGeometryInfo info = geometry[table];
    if (uint64_t(info.mediumCells) == 0ul) return 0.0;
    vec3 base = vec3((ivec3(info.sectionX, info.sectionY, info.sectionZ) - sceneData.xyz) * 16);
    vec3 p = origin - base;
    ivec3 cell = ivec3(floor(p));
    if (any(lessThan(cell, ivec3(-1))) || any(greaterThan(cell, ivec3(16))) ||
        luminaMediumCell(info, cell) != LUMINA_CELL_WATER) return 0.0;
    float walked = 0.0;
    for (int i = 0; i < 48; ++i) {
        vec3 far = vec3(cell) + step(vec3(0.0), dir);
        vec3 t = mix((far - p) / dir, vec3(1.0e30), lessThan(abs(dir), vec3(1.0e-6)));
        int axis = t.x < t.y ? (t.x < t.z ? 0 : 2) : (t.y < t.z ? 1 : 2);
        float segment = max(t[axis], 0.0);
        ivec3 next = cell;
        next[axis] += dir[axis] > 0.0 ? 1 : -1;
        uint code = any(lessThan(next, ivec3(-1))) || any(greaterThan(next, ivec3(16)))
            ? LUMINA_CELL_OTHER : luminaMediumCell(info, next);
        if (code != LUMINA_CELL_WATER) {
            if (code == LUMINA_CELL_AIR) probe = min(reach - walked, segment + 0.01);
            else probe = reach - walked;
            break;
        }
        p += dir * segment;
        walked += segment;
        cell = next;
        probe = reach - walked;
    }
    origin = base + p;
    return walked;
}

// Distant-light visibility through glass: first-hit queries in which translucent faces never
// commit, they are only recorded. A blocker ends the connection unless a recorded face lies
// before it. That face's glass is crossed through the cells without a ray, and one query
// continues from its displaced exit. A side exit bends away from the light and ends it.
// A glass floor under water walks its water cells (atWalkWater), then continues through the
// water's surface (atWaterExit) along its flat mapping. Water met from air keeps the
// straight-through Fresnel approximation.
// ponytail: a glass face that traversal has not reported before the first blocker reads as occluded;
// an ordered nearest query would fix it at the cost of terminate-on-first-hit for every blocked ray.
bool atVisibleThroughGlass(vec3 origin, uint light, inout vec3 direction, float reach,
    out vec3 transmission, out int rays) {
    transmission = vec3(1.0);
    rays = 0;
    float below = 0.0; // water-equivalent depth for atWaterExit's caustic
    for (int crossing = 0; crossing <= AT_GLASS_CROSSINGS; ++crossing) {
        if (reach <= 0.0001) return true;
        rays++;
        rayQueryEXT query;
        LUMINA_PROFILE_BEGIN(shadowInit);
        rayQueryInitializeEXT(query, sceneTlas,
            gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT,
            luminaRayMask(origin, 0x7fu), origin, LUMINA_RAY_T_MIN, direction, reach);
        LUMINA_PROFILE_END(17, shadowInit);
        uint lastTable = 0xffffffffu, curFlags = 0u, curBase = 0u;
        LuminaTriangleRecordBuffer records;
        float faceT = reach;
        uint faceTable = 0u, facePrim = 0u;
        vec2 faceBary = vec2(0.0);
        while (true) {
            LUMINA_PROFILE_BEGIN(shadowTraversal);
            bool proceed = rayQueryProceedEXT(query);
            LUMINA_PROFILE_END(14, shadowTraversal);
            if (!proceed) break;
            if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
            uint table = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xffffffu) +
                rayQueryGetIntersectionGeometryIndexEXT(query, false);
            if (table != lastTable) {
                lastTable = table;
                curFlags = geometry[table].flags;
                curBase = geometry[table].primitiveRefBase;
                records = geometry[table].fallbackRecords;
            }
            if (uint64_t(records) == 0ul) {
                rayQueryConfirmIntersectionEXT(query);
                continue;
            }
            LUMINA_PROFILE_BEGIN(shadowCandidate);
            uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
            LuminaTriangleRecord record = records.records[curBase + prim];
            float layer = luminaRecordLayer(record.uv2Meta);
            vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
            if (layer == 1.0) {
                // Transformed (dynamic) translucent faces carry no cells; they cast no shadow.
                float t = rayQueryGetIntersectionTEXT(query, false);
                if ((curFlags & 8u) == 0u && t < faceT) {
                    faceT = t;
                    faceTable = table;
                    facePrim = prim;
                    faceBary = bary;
                }
                LUMINA_PROFILE_END(16, shadowCandidate);
                continue;
            }
            float alpha = luminaCandidateAlpha(geometry[table], luminaRecordBarycentricUv(record.uv01, record.uv2Meta, bary));
            if ((curFlags & 2u) != 0u) alpha *= unpackUnorm4x8(record.frame.w).a;
            bool opaque, transmits;
            luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layer, opaque, transmits);
            LUMINA_PROFILE_END(15, shadowCandidate);
            if (opaque || transmits) rayQueryConfirmIntersectionEXT(query);
        }
        bool blocked = rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT;
        if (faceT >= (blocked ? rayQueryGetIntersectionTEXT(query, true) : reach)) return !blocked;
        // Decode only the recorded face: its normal, optics and texel (the glass pattern).
        LuminaGeometryInfo info = geometry[faceTable];
        LuminaTriangleRecord record = info.fallbackRecords.records[info.primitiveRefBase + facePrim];
        vec2 uv = luminaRecordBarycentricUv(record.uv01, record.uv2Meta, faceBary);
        vec4 optical = textureLod(luminaMaterialAtlas, vec3(uv, 2.0), 0.0);
        float materialIor = mix(1.0, 3.0, float(uint(round(optical.a * 255.0)) & 127u) / 127.0);
        bool water = materialIor < 1.38;
        float ior = water ? materialIor : (traceParams.w > 0.0 ? traceParams.w : materialIor);
        float weight = clamp(optical.b, 0.0, 1.0);
        vec3 n = normalize(vec3(unpackSnorm2x16(record.frame.x), unpackSnorm2x16(record.frame.y).x));
        if (dot(n, direction) > 0.0) n = -n;
        vec3 position = origin + direction * faceT;
        // Reciprocal air-side Fresnel stays stable at grazing incidence.
        float entry = 1.0 - luminaDielectricFresnel(clamp(-dot(n, direction), 0.0, 1.0), 1.0, ior);
        if (water) {
            transmission *= weight * entry;
            origin = luminaOffsetRayOrigin(position, -n, direction);
            reach -= faceT;
            continue;
        }
        LuminaGlassCrossing glass = luminaCrossGlass(position, n, normalize(refract(direction, n, 1.0 / ior)), ior, faceTable);
        bool intoWater = glass.exitCell == LUMINA_CELL_WATER;
        if (glass.distance <= 0.0 || (intoWater ? glass.exitNormal.y < 0.999 : dot(glass.direction, direction) < 0.999))
            return false;
        vec4 texel = luminaTextureTexel(info, uv);
        vec3 color = luminaTranslucentTransmittance(luminaSrgbToLinear(clamp(
            texel.rgb * unpackUnorm4x8(record.frame.w).rgb, vec3(0.0), vec3(1.0))), texel.a);
        // Entry and exit faces share the texel. Radiance scales cancel across the slab, and across
        // glass, water and its surface together.
        transmission *= weight * weight * entry * glass.transmission * luminaBeerLambert(color, glass.distance);
        if (dot(transmission, transmission) <= 1e-6) return false;
        reach -= faceT + glass.distance;
        below += (faceT * abs(direction.y) + abs(glass.position.y - position.y) / ior) * LUMINA_WATER_IOR;
        origin = luminaOffsetRayOrigin(glass.position, glass.exitNormal, glass.direction);
        if (intoWater) {
            vec3 water;
            float inWater, probe;
            float walked = atWalkWater(origin, glass.direction, faceTable, reach, probe);
            below += walked * abs(glass.direction.y);
            rays++;
            if (!atWaterExit(origin, glass.direction, probe, LUMINA_WATER_IOR, below, direction, origin, inWater, water))
                return false;
            transmission *= water * luminaWaterBeerLambert(walked);
            reach -= walked + inWater;
        }
    }
    return false;
}

const int AT_GLASS_BOUNDARIES = 8;

// Parallel glass faces restore the external direction and solid-angle measure,
// but displace the ray inside the slab. Visibility must follow that displaced path.
bool atParallelGlassFaces(vec3 entryNormal, float entryIor, vec3 exitNormal, float exitIor) {
    return dot(entryNormal, exitNormal) < -0.999999 && abs(entryIor - exitIor) <= 1e-4;
}

// The normal is face-forwarded at a BSDF vertex. Return false for paths outside
// the slab connector's support so their environment hits retain full weight.
bool atTrackGlassBoundary(bool frontFace, bool inMedium, vec3 normal, float ior,
    inout bool inside, inout vec3 entryNormal, inout float entryIor, inout int boundaries) {
    if (++boundaries > AT_GLASS_BOUNDARIES) return false;
    if (frontFace) {
        if (inMedium || inside) return false;
        inside = true;
        entryNormal = normal;
        entryIor = ior;
        return true;
    }
    if (!inside || !atParallelGlassFaces(entryNormal, entryIor, -normal, ior)) return false;
    inside = false;
    return true;
}

