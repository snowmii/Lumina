#ifdef LUMINA_TYNDALL_MEDIUM
#include "tyndall.glsl"
#endif

vec3 atMediumTransmission(float distance, float remaining, bool water) {
#ifdef LUMINA_TYNDALL_MEDIUM
    return luminaMediumTransmittance(distance, remaining, water);
#else
    return water ? luminaWaterBeerLambert(distance) : vec3(1.0);
#endif
}

float atWaterScatterTransmission(float distance) {
#ifdef LUMINA_TYNDALL_MEDIUM
    if (luminaTyndallEnabled()) return exp(-luminaWaterTyndallDensity() * distance);
#endif
    return 1.0;
}

vec3 atConnectionMediumTransmission(vec2 span, float remaining) {
    return atMediumTransmission(span.x, remaining, false) * atMediumTransmission(span.y, remaining, true);
}

bool atCandidateBlocks(uint table, uint flags, LuminaTriangleRecord record, vec2 barycentric, float layer) {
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
        0x7fu, origin, LUMINA_RAY_T_MIN, direction, maxDistance);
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
    return rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT;
}

const float AT_WATER_CAUSTIC_STRENGTH = 0.8;

bool atWaterExit(vec3 origin, vec3 inWater, float reach, float waterIor, float below,
    vec3 lightDirection, out vec3 exitOrigin, out float distance, out vec3 transmission) {
    LuminaBounceHit hit;
    if (!luminaRayQueryNearestMaterial(origin, inWater, reach, 0.0, 0.0, hit)) return false;
    if (!hit.translucentLayer || !hit.isWater || abs(hit.ior - waterIor) > 1e-4 ||
        abs(hit.geometricNormal.y) < 0.999999 || reach <= hit.distance) return false;
    vec3 n = luminaDielectricInterfaceNormal(hit, inWater);
    float focus = (hit.distance * abs(inWater.y) + below) * (1.0 - 1.0 / waterIor) * luminaWaterNormalDivergence(hit);
    float caustic = 1.0 + AT_WATER_CAUSTIC_STRENGTH * tanh(focus);
    float fresnel = luminaDielectricFresnel(clamp(-dot(n, lightDirection), 0.0, 1.0), 1.0, waterIor);
    distance = hit.distance;
    exitOrigin = luminaOffsetRayOrigin(hit.position, n, lightDirection);
    transmission = luminaWaterBeerLambert(distance) * clamp(hit.transmissionWeight, 0.0, 1.0) *
        (1.0 - fresnel) * caustic;
    return true;
}

const int AT_GLASS_CROSSINGS = 4;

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

bool atVisibleThroughGlass(vec3 origin, uint light, inout vec3 direction, float reach, float remaining,
    out vec3 transmission, out int rays, out bool inGlass) {
    transmission = vec3(1.0);
    rays = 0;
    inGlass = false;
    float below = 0.0;
    bool local = light >= AT_DISTANT;
    bool submerged = false;
    float travelled = 0.0, entered = 0.0;
    vec2 mediumSpan = vec2(0.0);
    for (int crossing = 0; crossing <= AT_GLASS_CROSSINGS; ++crossing) {
        if (reach <= 0.0001) {
            transmission *= atConnectionMediumTransmission(mediumSpan, remaining);
            return true;
        }
        rays++;
        rayQueryEXT query;
        LUMINA_PROFILE_BEGIN(shadowInit);
        rayQueryInitializeEXT(query, sceneTlas,
            gl_RayFlagsSkipClosestHitShaderEXT,
            0x7fu, origin, LUMINA_RAY_T_MIN, direction, reach);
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
            bool blocks = atCandidateBlocks(table, curFlags, record, bary, layer);
            LUMINA_PROFILE_END(15, shadowCandidate);
            if (blocks) rayQueryConfirmIntersectionEXT(query);
        }
        bool blocked = rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT;
        if (faceT >= (blocked ? rayQueryGetIntersectionTEXT(query, true) : reach)) {
            if (blocked) return false;
            mediumSpan[submerged ? 1 : 0] += reach;
            transmission *= atConnectionMediumTransmission(mediumSpan, remaining);
            if (submerged) {
                float h = entered, d = travelled + reach - entered;
                transmission *= pow((h + d) / max(LUMINA_WATER_IOR * h + d, 1e-6), 2.0);
            }
            return true;
        }
        LuminaGeometryInfo info = geometry[faceTable];
        LuminaTriangleRecord record = info.fallbackRecords.records[info.primitiveRefBase + facePrim];
        vec2 uv = luminaRecordBarycentricUv(record.uv01, record.uv2Meta, faceBary);
        vec4 optical = luminaSampleMaterialLod(luminaMaterialAtlas, uv, 1, 0.0);
        uint packedOptical = uint(round(optical.a * 255.0));
        bool water = (packedOptical & 64u) != 0u;
        float materialIor = water ? LUMINA_WATER_IOR : 1.5;
        float ior = water ? materialIor : (traceParams.w > 0.0 ? traceParams.w : materialIor);
        float weight = 1.0;
        vec3 n = normalize(vec3(unpackSnorm2x16(record.frame.x), unpackSnorm2x16(record.frame.y).x));
        if (dot(n, direction) > 0.0) n = -n;
        vec3 position = origin + direction * faceT;
        float entry = 1.0 - luminaDielectricFresnel(clamp(-dot(n, direction), 0.0, 1.0), 1.0, ior);
        mediumSpan[submerged ? 1 : 0] += faceT;
        if (water) {
            if (!submerged) entered = travelled + faceT;
            submerged = local && !submerged;
            transmission *= weight * entry;
            origin = luminaOffsetRayOrigin(position, -n, direction);
            reach -= faceT;
            travelled += faceT;
            continue;
        }
        if (submerged) return false;
        LuminaGlassCrossing glass = luminaCrossGlass(position, n, normalize(refract(direction, n, 1.0 / ior)), ior, faceTable);
        bool intoWater = glass.exitCell == LUMINA_CELL_WATER;
        vec4 texel = luminaTextureTexel(info, uv);
        vec3 color = luminaTranslucentTransmittance(luminaSrgbToLinear(clamp(
            texel.rgb * unpackUnorm4x8(record.frame.w).rgb, vec3(0.0), vec3(1.0))), texel.a);
        if (glass.distance <= 0.0 || (intoWater ? local || glass.exitNormal.y < 0.999 : dot(glass.direction, direction) < 0.999)) {
            if (!local) return false;
            LuminaGlassCrossing straight = luminaCrossGlass(position, n, direction, ior, faceTable);
            if (!(straight.stop > 0.0) || straight.stop < reach - faceT - 0.002) return false;
            transmission *= weight * entry * luminaBeerLambert(color, straight.stop) / (ior * ior);
            rays++;
            inGlass = true;
            if (dot(transmission, transmission) <= 1e-6) return false;
            transmission *= atConnectionMediumTransmission(mediumSpan, remaining);
            return true;
        }
        transmission *= weight * weight * entry * glass.transmission * luminaBeerLambert(color, glass.distance);
        if (dot(transmission, transmission) <= 1e-6) return false;
        reach -= faceT + glass.distance;
        travelled += faceT + glass.distance;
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
            transmission *= water * atWaterScatterTransmission(inWater);
            mediumSpan.y += walked;
            reach -= walked + inWater;
        }
    }
    return false;
}

const int AT_SHADOW_BLOCKED = 0;
const int AT_SHADOW_VISIBLE = 1;
const int AT_SHADOW_THROUGH_GLASS = 2;

int atVisibleBeforeGlass(vec3 origin, vec3 direction, float reach) {
    if (reach <= 0.0001) return AT_SHADOW_VISIBLE;
    rayQueryEXT query;
    LUMINA_PROFILE_BEGIN(shadowInit);
    rayQueryInitializeEXT(query, sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0x7fu, origin, LUMINA_RAY_T_MIN, direction, reach);
    LUMINA_PROFILE_END(17, shadowInit);
    uint lastTable = 0xffffffffu, curFlags = 0u, curBase = 0u;
    LuminaTriangleRecordBuffer records;
    float faceT = reach;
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
        LuminaTriangleRecord record = records.records[curBase + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)];
        float layer = luminaRecordLayer(record.uv2Meta);
        if (layer == 1.0) {
            if ((curFlags & 8u) == 0u) faceT = min(faceT, rayQueryGetIntersectionTEXT(query, false));
            LUMINA_PROFILE_END(16, shadowCandidate);
            continue;
        }
        bool blocks = atCandidateBlocks(table, curFlags, record, rayQueryGetIntersectionBarycentricsEXT(query, false), layer);
        LUMINA_PROFILE_END(15, shadowCandidate);
        if (blocks) rayQueryConfirmIntersectionEXT(query);
    }
    bool blocked = rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT;
    if (faceT < (blocked ? rayQueryGetIntersectionTEXT(query, true) : reach)) return AT_SHADOW_THROUGH_GLASS;
    return blocked ? AT_SHADOW_BLOCKED : AT_SHADOW_VISIBLE;
}

const int AT_GLASS_BOUNDARIES = 8;

bool atParallelGlassFaces(vec3 entryNormal, float entryIor, vec3 exitNormal, float exitIor) {
    return dot(entryNormal, exitNormal) < -0.999999 && abs(entryIor - exitIor) <= 1e-4;
}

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


