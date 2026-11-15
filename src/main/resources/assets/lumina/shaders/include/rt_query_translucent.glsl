#ifndef LUMINA_RT_QUERY_TRANSLUCENT_GLSL
#define LUMINA_RT_QUERY_TRANSLUCENT_GLSL

const uint LUMINA_REF_FLAG_TILED = 2u;

const uint LUMINA_REF_FLAG_PLACEMENT_SHADING = 4u;

struct LuminaGeometryInfo {
    LuminaResolvedRecordBuffer resolvedRecords;
    LuminaResolvedShadingBuffer resolvedShading;
    LuminaTriangleRecordBuffer fallbackRecords;
    LuminaAttributeBuffer shading;
    LuminaPixelBuffer mediumCells;
    LuminaPixelBuffer texturePixels;
    uint primitiveRefBase;
    uint primitiveCount;
    uint flags;
    uint revision;
    int sectionX;
    int sectionY;
    int sectionZ;
    uint directLightCount;
};
#ifndef LUMINA_MAX_SECTION_GEOMETRIES
#define LUMINA_MAX_SECTION_GEOMETRIES 8u
#endif

struct LuminaBounceHit {
    uvec2 triangleId;
    bool hit;
    float distance;
    vec3 position;
    vec3 geometricNormal;
    vec3 tangent;
    float tangentHandedness;
    vec2 uv;
    vec3 tint;
    vec4 texel;
    float emissionLevel;
    bool translucentLayer;
    bool cutoutLayer;
    bool isWater;
    float transmissionWeight;
    float ior;
    float lod;
    bool blockMaterial;
    bool particle;
    bool thin;
};

LuminaBounceHit luminaEmptyBounceHit() {
    LuminaBounceHit hit;
    hit.triangleId = uvec2(0xFFFFFFFFu);
    hit.hit = false;
    hit.distance = 0.0;
    hit.position = vec3(0.0);
    hit.geometricNormal = vec3(0.0);
    hit.tangent = vec3(0.0);
    hit.tangentHandedness = 1.0;
    hit.uv = vec2(0.0);
    hit.tint = vec3(1.0);
    hit.texel = vec4(0.0);
    hit.emissionLevel = 0.0;
    hit.translucentLayer = false;
    hit.cutoutLayer = false;
    hit.isWater = false;
    hit.transmissionWeight = 1.0;
    hit.ior = 1.5;
    hit.lod = 0.0;
    hit.blockMaterial = true;
    hit.particle = false;
    hit.thin = false;
    return hit;
}

LuminaBounceHit luminaMakeBounceHit(
    vec3 worldOrigin,
    vec3 direction,
    float hitT,
    LuminaTriangle tri,
    vec2 barycentric,
    float footprint
) {
    LuminaBounceHit hit = luminaEmptyBounceHit();
    hit.hit = true;
    hit.distance = hitT;
    hit.position = worldOrigin + direction * hitT;
    hit.uv = luminaTriangleHitUv(tri, barycentric, hit.position);
    hit.geometricNormal = tri.normal;
    hit.tangent = tri.tangent;
    hit.tangentHandedness = tri.handedness;
    hit.tint = tri.tint;
    hit.translucentLayer = tri.layer == 1u;
    hit.cutoutLayer = tri.layer == 2u;
    hit.thin = tri.thin;
    bool sampleMaterial = footprint <= 0.0;
    hit.emissionLevel = sampleMaterial ? luminaResolveEmissionLevel(tri.emissionLevel, hit.uv) : 0.0;
    hit.texel = sampleMaterial ? textureLod(blockAtlas, hit.uv, 0.0) : vec4(0.0);
    return hit;
}

#ifdef LUMINA_BSDF_GLSL

LuminaHitSurface luminaSurfaceFromRayHit(LuminaBounceHit hit, vec3 normal, float handedness, vec3 outgoing) {
    if (hit.blockMaterial) {
        LuminaHitSurface surface = luminaSurfaceFromHit(hit.texel, hit.tint, hit.uv, normal,
            hit.tangent, handedness, outgoing, hit.lod);
        if (hit.translucentLayer) {
            if (surface.material.ior >= 1.38) {
                surface.material.transmissionWeight = 1.0;
                surface.material.diffuseWeight = 0.0;
            }
        } else if (!hit.thin) {
            surface.material.transmissionWeight = 0.0;
        }
        return surface;
    }
    LuminaHitSurface surface;
    surface.shadingNormal = normalize(normal);
    surface.material = luminaSurfaceFromPrimary(
        luminaSrgbToLinear(clamp(hit.texel.rgb * hit.tint, vec3(0.0), vec3(1.0))), vec3(0.04), 1.0, 1.0);
    bool isThinSheet = hit.cutoutLayer || hit.translucentLayer || hit.particle;
    surface.material.transmissionWeight = isThinSheet ? ((hit.emissionLevel > 0.001) ? 0.0 : (hit.particle ? 1.0 : 0.45)) : 0.0;
    surface.material.ior = 1.5;
    surface.emissionRadiance = vec3(0.0);
    return surface;
}

bool luminaRayQueryNearestMaterial(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float coneWidth,
    float coneSpread,
    bool skipDielectrics,
    out LuminaBounceHit result
) {
    float nearestT = maxDistance + 1.0;
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(queryInit);
#endif
    rayQueryEXT query;
    uint queryFlags = gl_RayFlagsSkipClosestHitShaderEXT | (skipDielectrics ? gl_RayFlagsCullBackFacingTrianglesEXT : 0u);
    rayQueryInitializeEXT(
        query, sceneTlas, queryFlags, 0xFFu,
        worldOrigin, LUMINA_RAY_T_MIN, direction, maxDistance
    );
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(5, queryInit);
#endif
    uint lastTableIndex = 0xFFFFFFFFu;
    uint curFlags = 0u;
    LuminaTriangleRecordBuffer curFallbackRecords;
    uint curPrimitiveRefBase = 0u;
    LuminaPixelBuffer curTexturePixels = LuminaPixelBuffer(0ul);

    while (true) {
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(traversal);
#endif
        bool candidate = rayQueryProceedEXT(query);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(2, traversal);
#endif
        if (!candidate) break;
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(candidateSetup);
#endif
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(6, candidateSetup);
#endif
            continue;
        }
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT >= nearestT) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(6, candidateSetup);
#endif
            continue;
        }
        uint geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xFFFFFFu;
        uint geom = rayQueryGetIntersectionGeometryIndexEXT(query, false);
        uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        uint tableIndex = geometrySlot + geom;
        if (tableIndex != lastTableIndex) {
            lastTableIndex = tableIndex;
            LuminaGeometryInfo g = geometry[tableIndex];
            curFlags = g.flags;
            curFallbackRecords = g.fallbackRecords;
            curPrimitiveRefBase = g.primitiveRefBase;
            curTexturePixels = g.texturePixels;
        }
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(6, candidateSetup);
        LUMINA_PROFILE_BEGIN(alphaTest);
#endif
        if (uint64_t(curFallbackRecords) == 0ul) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            continue;
        }
        LuminaTriangleRecord record = curFallbackRecords.records[curPrimitiveRefBase + prim];
        uvec4 uv01 = record.uv01;
        uvec4 uv2Meta = record.uv2Meta;
        vec2 uv = luminaRecordBarycentricUv(uv01, uv2Meta, bary);
        float layerType = luminaRecordLayer(uv2Meta);
        if (skipDielectrics && layerType > 0.5 && layerType < 1.5) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            continue;
        }
        if (layerType > 0.5 && layerType < 1.5 && (curFlags & 16u) == 0u) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            nearestT = hitT;
            rayQueryConfirmIntersectionEXT(query);
            continue;
        }
        float alpha;
        if ((curFlags & 1u) != 0u) {
            uint width = curTexturePixels.words[0];
            uint height = curTexturePixels.words[1];
            uvec2 px = min(uvec2(clamp(uv, vec2(0.0), vec2(1.0)) * vec2(width, height)), uvec2(width - 1u, height - 1u));
            alpha = unpackUnorm4x8(curTexturePixels.words[2u + px.y * width + px.x]).a;
        } else {
            alpha = textureLod(blockAtlas, uv, 0.0).a;
        }
        if ((curFlags & 2u) != 0u) {
            alpha *= unpackUnorm4x8(record.frame.w).a;
        }
        bool opaque;
        bool transmits;
        if ((curFlags & 16u) != 0u) {
            opaque = alpha >= 0.01;
            transmits = false;
        } else {
            luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layerType, opaque, transmits);
        }
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(3, alphaTest);
#endif
        if (!opaque && !transmits) continue;
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(confirmHit);
#endif
        nearestT = hitT;
        rayQueryConfirmIntersectionEXT(query);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(7, confirmHit);
#endif
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        result = luminaEmptyBounceHit();
        return false;
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(finalHit);
#endif
    float hitT = rayQueryGetIntersectionTEXT(query, true);
    uvec2 attr = luminaTriangleAttrIndex(query, true);
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    float footprint = coneWidth + hitT * coneSpread;
    LuminaGeometryInfo committedGeom = geometry[attr.x];
    LuminaTriangle tri = luminaLoadTriangle(committedGeom, attr.y);
    if ((committedGeom.flags & 8u) != 0u) {
        mat3 objectToWorld = mat3(rayQueryGetIntersectionObjectToWorldEXT(query, true));
        mat3 worldToObject = mat3(rayQueryGetIntersectionWorldToObjectEXT(query, true));
        float orientation = determinant(objectToWorld) < 0.0 ? -1.0 : 1.0;
        tri.normal = normalize(transpose(worldToObject) * tri.normal) * orientation;
        vec3 tangent = objectToWorld * tri.tangent;
        tri.tangent = tangent - tri.normal * dot(tri.normal, tangent);
    }
    result = luminaMakeBounceHit(worldOrigin, direction, hitT, tri, bary, footprint);
    result.triangleId = attr;
    result.blockMaterial = (committedGeom.flags & 1u) == 0u;
    result.particle = (committedGeom.flags & 16u) != 0u;
    if (result.blockMaterial) {
        luminaFilterHit(tri, direction, footprint, result);
    } else {
        result.texel = luminaTextureTexel(committedGeom, result.uv);
        if (result.particle) {
            LuminaTriangleRecord rec = committedGeom.fallbackRecords.records[committedGeom.primitiveRefBase + attr.y];
            result.texel.a *= unpackUnorm4x8(rec.frame.w).a;
            result.geometricNormal = vec3(0.0, 1.0, 0.0);
        }
        result.emissionLevel = tri.emissionLevel;
    }
    if (result.translucentLayer && result.blockMaterial) {
        vec4 properties = luminaSampleMaterialLod(luminaMaterialAtlas, result.uv, 1, result.lod);
        uint packedProperties = uint(round(properties.a * 255.0));
        result.isWater = (packedProperties & 64u) != 0u;
        float materialIor = result.isWater ? LUMINA_WATER_IOR : 1.5;
        result.transmissionWeight = 1.0;
        result.ior = result.isWater ? materialIor : (traceParams.w > 0.0 ? traceParams.w : materialIor);
        if (tri.emissionLevel < 0.0) {
            result.emissionLevel = -tri.emissionLevel * properties.g;
        }
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(4, finalHit);
#endif
    return true;
}

bool luminaRayQueryNearestMaterial(
    vec3 worldOrigin, vec3 direction, float maxDistance, float coneWidth, float coneSpread,
    out LuminaBounceHit result
) {
    return luminaRayQueryNearestMaterial(worldOrigin, direction, maxDistance, coneWidth, coneSpread, false, result);
}

bool luminaResolveDielectricContact(
    vec3 direction, float footprint, float coneSpread, inout LuminaBounceHit hit
) {
    if (!hit.translucentLayer) return false;
    float reach = 2.0 * LUMINA_RAY_ORIGIN_MAX;
    LuminaBounceHit contact;
    if (!luminaRayQueryNearestMaterial(hit.position - direction * reach, direction,
        2.0 * reach, footprint, coneSpread, true, contact)) return false;
    contact.distance = max(0.0, hit.distance + contact.distance - reach);
    hit = contact;
    return true;
}

float luminaGlassThickness(vec3 position, vec3 faceNormal) {
    vec3 a = abs(faceNormal);
    if (max(a.x, max(a.y, a.z)) < 0.999) return 0.0;
    float coord = a.x > 0.999 ? position.x : (a.y > 0.999 ? position.y : position.z);
    float f = fract(coord + 0.004) - 0.004;
    if (abs(f) < 0.003) return 1.0;
    if (abs(f - 0.4375) < 0.003 || abs(f - 0.5625) < 0.003) return 0.125;
    return 0.0;
}

const uint LUMINA_CELL_AIR = 0u;

const uint LUMINA_CELL_WATER = 1u;

const uint LUMINA_CELL_GLASS = 2u;

const uint LUMINA_CELL_OTHER = 255u;

uint luminaMediumCell(LuminaGeometryInfo info, ivec3 local) {
    uint index = uint(((local.y + 1) * 18 + (local.z + 1)) * 18 + (local.x + 1));
    uint code = (info.mediumCells.words[index / 6u] >> ((index % 6u) * 5u)) & 31u;
    return code == 31u ? LUMINA_CELL_OTHER : code;
}

struct LuminaGlassCrossing {
    float distance;
    vec3 position;
    vec3 exitNormal;
    vec3 direction;
    float transmission;
    uint exitCell;
    float stop;
};

LuminaGlassCrossing luminaCrossGlass(vec3 position, vec3 faceNormal, vec3 insideDirection, float ior, uint table) {
    LuminaGlassCrossing crossing;
    crossing.distance = 0.0;
    crossing.exitCell = LUMINA_CELL_AIR;
    crossing.stop = 0.0;
    float cosInside = dot(insideDirection, -faceNormal);
    float slab = luminaGlassThickness(position, faceNormal);
    if (slab <= 0.0 || cosInside <= 1.0e-3) return crossing;
    vec3 dir = insideDirection;
    vec3 exitNormal = -faceNormal;
    float travelled = slab / cosInside;
    vec3 exit = position + dir * travelled;
    if (slab < 1.0) {
        if (any(notEqual(floor(position + dir * 1.0e-3), floor(position + dir * (travelled - 1.0e-3))))) return crossing;
    } else {
        if (table == 0xFFFFFFFFu) return crossing;
        LuminaGeometryInfo info = geometry[table];
        if (uint64_t(info.mediumCells) == 0ul) return crossing;
        vec3 start = position - vec3((ivec3(info.sectionX, info.sectionY, info.sectionZ) - sceneData.xyz) * 16);
        vec3 p = start;
        ivec3 cell = ivec3(floor(p + dir * 1.0e-3));
        if (any(lessThan(cell, ivec3(-1))) || any(greaterThan(cell, ivec3(16)))) return crossing;
        uint glass = luminaMediumCell(info, cell);
        if (glass < LUMINA_CELL_GLASS || glass == LUMINA_CELL_OTHER) return crossing;
        travelled = 0.0;
        for (int i = 0; ; ++i) {
            if (i == 32) return crossing;
            vec3 far = vec3(cell) + step(vec3(0.0), dir);
            vec3 t = mix((far - p) / dir, vec3(1.0e30), lessThan(abs(dir), vec3(1.0e-6)));
            int axis = t.x < t.y ? (t.x < t.z ? 0 : 2) : (t.y < t.z ? 1 : 2);
            float segment = max(t[axis], 0.0);
            p += dir * segment;
            travelled += segment;
            ivec3 next = cell;
            next[axis] += dir[axis] > 0.0 ? 1 : -1;
            if (any(lessThan(next, ivec3(-1))) || any(greaterThan(next, ivec3(16)))) return crossing;
            uint code = luminaMediumCell(info, next);
            if (code == glass) { cell = next; continue; }
            if (code == LUMINA_CELL_OTHER) crossing.stop = travelled;
            if (code != LUMINA_CELL_AIR && code != LUMINA_CELL_WATER) return crossing;
            exitNormal = vec3(0.0);
            exitNormal[axis] = sign(dir[axis]);
            float outside = code == LUMINA_CELL_WATER ? LUMINA_WATER_IOR : 1.0;
            vec3 refracted = refract(dir, -exitNormal, ior / outside);
            if (dot(refracted, refracted) > 1.0e-8) {
                crossing.exitCell = code;
                break;
            }
            dir[axis] = -dir[axis];
        }
        exit = position + (p - start);
    }
    float outside = crossing.exitCell == LUMINA_CELL_WATER ? LUMINA_WATER_IOR : 1.0;
    vec3 refracted = refract(dir, -exitNormal, ior / outside);
    if (dot(refracted, refracted) <= 1.0e-8) return crossing;
    crossing.distance = travelled;
    crossing.position = exit;
    crossing.exitNormal = exitNormal;
    crossing.direction = normalize(refracted);
    crossing.transmission = 1.0 - luminaDielectricFresnel(dot(dir, exitNormal), ior, outside);
    return crossing;
}

bool luminaWalkableGlass(LuminaBounceHit hit, vec3 direction) {
    if (hit.isWater || dot(hit.geometricNormal, direction) >= 0.0) return false;
    float slab = luminaGlassThickness(hit.position, hit.geometricNormal);
    if (slab <= 0.0 || slab < 1.0) return slab > 0.0;
    LuminaGeometryInfo info = geometry[hit.triangleId.x];
    if (uint64_t(info.mediumCells) == 0ul) return false;
    ivec3 cell = ivec3(floor(hit.position + direction * 1.0e-3 -
        vec3((ivec3(info.sectionX, info.sectionY, info.sectionZ) - sceneData.xyz) * 16)));
    if (any(lessThan(cell, ivec3(-1))) || any(greaterThan(cell, ivec3(16)))) return false;
    uint code = luminaMediumCell(info, cell);
    return code >= LUMINA_CELL_GLASS && code != LUMINA_CELL_OTHER;
}

float luminaWaterNormalDivergence(LuminaBounceHit hit) {
    float lod = max(hit.lod, 0.0);
    LuminaMaterialUv mapped = luminaRemapMaterialUv(luminaMaterialAtlas, hit.uv);
    if (!mapped.mapped) return 0.0;
    vec2 step = exp2(lod) / vec2(textureSize(luminaMaterialAtlas, 0).xy);
    float dx = luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(mapped.uv + vec2(step.x, 0.0), 0.0), lod).rg).x -
        luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(mapped.uv - vec2(step.x, 0.0), 0.0), lod).rg).x;
    float dy = luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(mapped.uv - vec2(0.0, step.y), 0.0), lod).rg).y -
        luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(mapped.uv + vec2(0.0, step.y), 0.0), lod).rg).y;
    return (dx + dy) * 16.0 / (2.0 * exp2(lod));
}

vec3 luminaDielectricInterfaceNormal(LuminaBounceHit hit, vec3 direction) {
    vec3 n = normalize(hit.geometricNormal);
    bool entering = dot(direction, n) < 0.0;
    if (!hit.isWater) return entering ? n : -n;
    vec3 t = hit.tangent - n * dot(n, hit.tangent);
    if (dot(t, t) <= 1.0e-12) {
        vec3 unusedBitangent;
        luminaOrthonormalBasis(n, t, unusedBitangent);
    } else {
        t = normalize(t);
    }
    vec3 b = -normalize(cross(n, t)) * hit.tangentHandedness;
    vec3 mapped = luminaDecodeNormalXY(luminaSampleMaterialLod(luminaMaterialAtlas, hit.uv, 0, hit.lod).rg);
    vec3 normal = normalize(t * mapped.x + b * mapped.y + n * mapped.z);
    if (!entering) { normal = -normal; n = -n; }
    return dot(normal, -direction) > 0.0 ? normal : n;
}

#endif

#endif
