#ifndef LUMINA_PATH_DIELECTRIC_GLSL
#define LUMINA_PATH_DIELECTRIC_GLSL

const uint BRANCH_SEED = 0x6A09E667u;
const float ATLAS_TEXELS_PER_BLOCK = 16.0;
const int PATH_MAX_SECONDARY_INTERFACES = 64;

bool pathAdvanceSecondaryInterface(int interfaceIndex, float distance, inout float remaining) {
    float nextRemaining = remaining - distance;
    if (interfaceIndex >= PATH_MAX_SECONDARY_INTERFACES
        || !(nextRemaining > 0.0001 && nextRemaining < remaining)) return false;
    remaining = nextRemaining;
    return true;
}

vec3 pathInterfaceNormal(LuminaTriangle tri, vec2 uv, float lod, bool water, vec3 geometric, vec3 facing, vec3 direction) {
    if (!water) return facing;
    vec3 t = tri.tangent - geometric * dot(geometric, tri.tangent);
    if (dot(t, t) <= 1.0e-12) {
        vec3 unusedBitangent;
        luminaOrthonormalBasis(geometric, t, unusedBitangent);
    } else {
        t = normalize(t);
    }
    vec3 b = -cross(geometric, t) * (tri.handedness < 0.0 ? -1.0 : 1.0);
    vec3 mapped = luminaDecodeNormalXY(luminaSampleMaterialLod(luminaMaterialAtlas, uv, 0, lod).rg);
    vec3 normal = normalize(t * mapped.x + b * mapped.y + geometric * mapped.z);
    if (dot(facing, geometric) < 0.0) normal = -normal;
    return dot(normal, -direction) > 0.0 ? normal : facing;
}

bool pathStepIndirectDielectric(LuminaNearest nearest, inout vec3 origin, inout vec3 direction, inout vec3 previousPos,
    inout vec3 throughput, inout float coneWidth, float coneSpread, inout bool inMedium,
    inout bool lightListMis, inout uint seed, out vec3 stepAtten) {
    stepAtten = vec3(1.0);
    vec3 position = origin + direction * nearest.t;
    LuminaGeometryInfo geom = geometry[nearest.attr.x];
    LuminaTriangleRecord record = luminaLoadTriangleRecord(geom, nearest.attr.y);
    LuminaTriangle tri = luminaDecodeTriangleRecord(record);
    vec3 geometric = tri.normal;
    vec2 uv = luminaTriangleHitUv(tri, nearest.bary, vec3(0.0));
    coneWidth += nearest.t * coneSpread;
    if ((geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u) {
        vec3 tint = luminaFeatureTranslucentTint(geom, record, uv);
        throughput *= tint;
        stepAtten *= tint;
        if (!luminaFinite(throughput) || max(max(throughput.r, throughput.g), throughput.b) <= 0.0) return false;
        origin = luminaOffsetRayOrigin(position, geometric, direction);
        return true;
    }
    uint triFlags = record.uvFlags.w;
    bool water = (triFlags & LUMINA_TRI_FLAG_WATER) != 0u;
    bool pane = !water && ((triFlags >> LUMINA_TRI_THICKNESS_SHIFT) & LUMINA_TRI_THICKNESS_MASK) == LUMINA_TRI_THICKNESS_PANE;
    bool seam = !water && (triFlags & LUMINA_TRI_FLAG_GLASS_SEAM) != 0u;
    bool back = nearest.backFace;
    vec3 facing = dot(direction, geometric) < 0.0 ? geometric : -geometric;
    if ((water && back) || (!back && tri.submerged)) {
        vec3 waterAtten = luminaWaterBeerLambert(nearest.t);
        throughput *= waterAtten;
        stepAtten *= waterAtten;
    }
    if (pane && back) {
        origin = luminaOffsetRayOrigin(position, geometric, direction);
        return true;
    }
    vec3 normal = pathInterfaceNormal(tri, uv, log2(max(coneWidth * ATLAS_TEXELS_PER_BLOCK, 1.0)),
        water, geometric, facing, direction);

    LuminaInterfaceEvent event = luminaInterfaceEvent(direction, normal, water, back, tri.submerged, pane, seam,
        luminaGlassIor());
    if (water && !event.totalInternal && dot(event.refracted, facing) >= 0.0) {
        normal = facing;
        event = luminaInterfaceEvent(direction, normal, true, back, tri.submerged, false, false, luminaGlassIor());
    }
    bool totalInternal = event.totalInternal;
    float reflectance = event.reflectance;
    vec3 tint = !water && !back && !totalInternal
        ? luminaGlassTransmittance(luminaTextureTexel(geom, uv, 0.0), tri.tint,
            luminaGlassRunBlocks(triFlags) / max(abs(dot(event.refracted, normal)), 0.5))
        : vec3(1.0);

    vec3 reflected = reflect(direction, normal);
    if (water && dot(reflected, facing) <= 0.0) reflected = reflect(direction, facing);
    bool reflects = totalInternal || luminaNextFloat(seed) < reflectance;
    vec3 interfaceAtten = reflects ? vec3(1.0) : tint * event.radianceScale;
    throughput *= interfaceAtten;
    stepAtten *= interfaceAtten;
    if (!luminaFinite(throughput) || max(max(throughput.r, throughput.g), throughput.b) <= 0.0) return false;
    if (!reflects && !pane) inMedium = water ? !back : (!back || tri.submerged);
    if (reflects) {
        direction = reflected;
        lightListMis = false;
        previousPos = position;
    } else if (!pane) {
        direction = event.refracted;
    }
    origin = luminaOffsetRayOrigin(position, geometric, direction);
    return true;
}

bool pathStepIndirectDielectric(LuminaNearest nearest, inout vec3 origin, inout vec3 direction, inout vec3 previousPos,
    inout vec3 throughput, inout float coneWidth, float coneSpread, inout bool inMedium,
    inout bool lightListMis, inout uint seed) {
    vec3 unusedAtten;
    return pathStepIndirectDielectric(nearest, origin, direction, previousPos, throughput, coneWidth, coneSpread,
        inMedium, lightListMis, seed, unusedAtten);
}

#endif
