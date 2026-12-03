#ifndef LUMINA_PATH_DECODE_GLSL
#define LUMINA_PATH_DECODE_GLSL

void pathDecodeNearest(LuminaNearest nearest, vec3 origin, vec3 direction, float footprint, out LuminaBounceHit hit) {
    hit = luminaEmptyBounceHit();
    hit.triangleId = nearest.attr;
    hit.hit = true;
    hit.distance = nearest.t;
    hit.position = origin + direction * nearest.t;
    LuminaGeometryInfo geom = geometry[nearest.attr.x];
    LuminaTriangleRecord record = luminaLoadTriangleRecord(geom, nearest.attr.y);
    LuminaTriangle tri = luminaDecodeTriangleRecord(record, (geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u);
    hit.blockMaterial = (geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) == 0u;
    hit.materialTexture = luminaRecordMaterialTexture(geom, record.uvFlags.w);
    uint matFlags = luminaRecordMaterialFlags(geom, record.uvFlags.w);
    hit.particle = (matFlags & LUMINA_PARTICLE_FLAG) != 0u;
    hit.directRadiance = (matFlags & LUMINA_DIRECT_RADIANCE_FLAG) != 0u;
    hit.thin = tri.thin;
    hit.submerged = tri.submerged;
    hit.tangentHandedness = tri.handedness < 0.0 ? -1.0 : 1.0;
    hit.tangent = tri.tangent;
    hit.tint = tri.tint;
    hit.rain = luminaQuadRainReach(tri, nearest.bary);
    hit.uv = luminaTriangleHitUv(tri, nearest.bary, vec3(0.0));
    hit.geometricNormal = tri.normal;
    hit.emissionLevel = tri.emissionLevel;
    if (hit.materialTexture == LUMINA_BLOCK_ATLAS_TEXTURE_INDEX && footprint > 0.0) {
        luminaFilterHit(tri, geom, direction, footprint, hit);
    } else {
        hit.texel = luminaRecordTexel(geom, record.uvFlags.w, hit.uv, 0.0);
    }
    if (hit.particle) {
        hit.texel.a *= unpackUnorm4x8(record.frame.z).a;
        hit.geometricNormal = vec3(0.0, 1.0, 0.0);
    }
}

vec3 pathEvaluateInlineNee(PathVertex vertex, float footprint, float remaining, bool hasContinuation,
    bool diffuseContinues, inout uint seed, out uint misSpot) {
    WgPoint point = wgPoint(vertex.position, vertex.geometricNormal, footprint, seed);
    misSpot = wgSamplingSpot(point);
    AtLightSample chosen;
    float ratio;
    if (!atChooseLight(vertex.position, vertex.shadingNormal, vertex.geometricNormal, vertex.outgoing,
        vertex.material, remaining, atCandidateCount(), misSpot, chosen, ratio, seed)) {
        return vec3(0.0);
    }
    vec3 direct = atShadeChosen(chosen, ratio, vertex.shadingNormal, vertex.geometricNormal, vertex.outgoing,
        vertex.material, hasContinuation, diffuseContinues);
    if (direct == vec3(0.0) || !luminaFinite(direct)) return vec3(0.0);
    vec3 transmittance = atShadowTransmittance(vertex.position, vertex.geometricNormal, chosen, remaining);
    if (transmittance == vec3(0.0)) return vec3(0.0);
    vec3 contribution = direct * transmittance;
    if (!luminaFinite(contribution)) return vec3(0.0);
    float globalPdf = atLightPdf(chosen.light);
    if (globalPdf > 0.0) {
        float average = dot(contribution, vec3(1.0 / 3.0));
        wgFeedback(point, atLightKey(chosen.light), average / pow(globalPdf, WG_FEEDBACK_PDF_POWER), seed);
    }
    return contribution;
}

vec3 pathEvaluateSkyMis(vec3 direction, bool lightListMis, float misPdf, uint misSpot) {
    vec3 skyEnv, moon, sun;
    evaluateSkyComponents(direction, skyEnv, moon, sun);
    if (!lightListMis || !atEnabled()) return skyEnv + moon + sun;
    vec3 radiance = skyEnv * atEndpointWeight(atEnvironmentLight(direction), AT_ENV_PATCH_PDF, misPdf, misSpot);
    if (dot(moon, moon) > 0.0) radiance += moon * atEndpointWeight(AT_MOON, atDiscPdf(), misPdf, misSpot);
    if (dot(sun, sun) > 0.0) radiance += sun * atEndpointWeight(AT_SUN, atDiscPdf(), misPdf, misSpot);
    return radiance;
}

vec3 pathEvaluateEmissionMis(LuminaBounceHit hit, vec3 emitted, vec3 previousPos,
    bool lightListMis, float misPdf, uint misSpot) {
    if (!(dot(emitted, emitted) > 0.0) || !atEnabled() || !lightListMis) return emitted;
    float solidAnglePdf;
    uint light = atHitLight(hit, previousPos, solidAnglePdf);
    if (light == AT_NONE) return emitted;
    return emitted * atEndpointWeight(light, solidAnglePdf, misPdf, misSpot);
}

bool sharcDiffuseSurface(LuminaBounceHit hit, PathVertex vertex) {
    return hit.blockMaterial && !hit.thin && vertex.material.diffuseWeight > 0.0 && vertex.material.linearRoughness > 0.0;
}

vec3 pathSharcReflectance(PathVertex vertex) {
    vec3 spec = directionalSpecularGuide(vertex.material, vertex.shadingNormal, vertex.outgoing);
    return vertex.material.diffuseAlbedo * vertex.material.diffuseWeight * (vec3(1.0) - spec) + spec;
}

bool pathTrySharcFastNearest(LuminaNearest nearest, vec3 origin, vec3 dir, float footprint,
    bool diffuseBounce, out vec3 exitant) {
    if (((uint(samplingInfo.x) >> 16u) & 255u) != 0u) return false;
    LuminaGeometryInfo geom = geometry[nearest.attr.x];
    if ((geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u) return false;
    LuminaTriangleRecord record = luminaLoadTriangleRecord(geom, nearest.attr.y);
    uint triFlags = record.uvFlags.w;
    if ((triFlags & (LUMINA_TRI_FLAG_THIN | LUMINA_TRI_FLAG_SUBMERGED)) != 0u || record.frame.w != 0u) return false;
    vec3 pos = origin + dir * nearest.t;
    float camDist = distance(cameraOffset.xyz, pos);
    if (!sharcEligible(camDist, nearest.t, footprint, diffuseBounce)) return false;
    vec3 outgoing = -dir;
    vec3 geoN = luminaDecodeDirection(record.frame.x);
    vec3 faceN = normalize(dot(geoN, outgoing) >= 0.0 ? geoN : -geoN);
    if (!luminaFinite(pos) || !luminaFinite(faceN)) return false;
    uint entry = sharcFind(sharcKey(pos, faceN, sceneData.xyz, camDist), false);
    if (!sharcWarm(entry)) return false;

    vec2 uv0 = luminaDecodeRecordUv(record.uvFlags.x);
    vec2 uv1 = luminaDecodeRecordUv(record.uvFlags.y);
    vec2 uv2 = luminaDecodeRecordUv(record.uvFlags.z);
    vec2 uv = uv0 * (1.0 - nearest.bary.x - nearest.bary.y) + uv1 * nearest.bary.x + uv2 * nearest.bary.y;
    vec2 atlasSize = vec2(textureSize(blockAtlas, 0));
    vec2 uvMin = min(uv0, min(uv1, uv2));
    vec2 uvMax = max(uv0, max(uv1, uv2));
    vec2 regionTexels = (uvMax - uvMin) * atlasSize;
    float density = max(max(regionTexels.x, regionTexels.y), 16.0);
    float facing = max(abs(dot(geoN, dir)), 0.05);
    float texels = footprint * density / sqrt(facing);
    float maxLod = max(float(min(textureQueryLevels(blockAtlas), textureQueryLevels(luminaMaterialAtlas)) - 1), 0.0);
    float lod = min(floor(clamp(log2(max(texels, 1.0)) + viewEyeOffset.w, 0.0, maxLod) + 0.5), maxLod);
    vec2 inset = min(vec2(0.5) * exp2(lod) / atlasSize, (uvMax - uvMin) * 0.5);
    vec2 uvClamped = clamp(uv, uvMin + inset, uvMax - inset);

    vec4 materialProps = luminaSampleMaterialLod(luminaMaterialAtlas, uvClamped, 1, lod);
    uint packedProperties = uint(round(materialProps.a * 255.0));
    uint metalCode = uint(round(materialProps.b * 255.0));
    if ((packedProperties & 64u) != 0u || metalCode >= 230u || materialProps.r <= 0.0
            || (materialProps.g > 0.0 && materialProps.g <= 254.5 / 255.0)) {
        return false;
    }
    vec4 texel = textureLod(blockAtlas, uvClamped, lod);
    vec3 tint = unpackUnorm4x8(record.frame.z).rgb;
    vec3 baseColor = luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0)));
    vec3 f0 = clamp(luminaDecodeMetalF0(metalCode, baseColor), vec3(0.0), vec3(1.0));
    LuminaSurface mat = luminaSurfaceFromPrimary(baseColor, f0, materialProps.r, 1.0);
    vec3 spec = directionalSpecularGuide(mat, faceN, outgoing);
    vec3 refl = baseColor * (vec3(1.0) - spec) + spec;
    exitant = refl * sharcRadiance(entry);
    return true;
}

#endif
