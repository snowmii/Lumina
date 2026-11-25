#ifndef LUMINA_PATH_DECODE_GLSL
#define LUMINA_PATH_DECODE_GLSL

void pathDecodeNearest(LuminaNearest nearest, vec3 origin, vec3 direction, float footprint, out LuminaBounceHit hit) {
    hit = luminaEmptyBounceHit();
    hit.triangleId = nearest.attr;
    hit.hit = true;
    hit.distance = nearest.t;
    hit.position = origin + direction * nearest.t;
    LuminaGeometryInfo geom = geometry[nearest.attr.x];
#ifdef LUMINA_PROXY_REQUEST_BINDING
    luminaFlagProxySlot(nearest.attr.x >> 1u);
#endif
    LuminaTriangleRecord record = geom.fallbackRecords.records[geom.primitiveRefBase + nearest.attr.y];
    LuminaTriangle tri = luminaDecodeTriangleRecord(record);
    hit.blockMaterial = (geom.flags & 1u) == 0u;
    hit.particle = (geom.flags & 16u) != 0u;
    hit.thin = tri.thin;
    hit.submerged = tri.submerged;
    hit.cutoutLayer = tri.layer == 2u;
    hit.tangentHandedness = tri.handedness < 0.0 ? -1.0 : 1.0;
    hit.tangent = dot(tri.tangent, tri.tangent) > 0.0 ? normalize(tri.tangent) : vec3(0.0);
    hit.tint = tri.tint;
    hit.rain = luminaQuadRainReach(tri, nearest.bary);
    hit.uv = luminaTriangleHitUv(tri, nearest.bary, vec3(0.0));
    hit.geometricNormal = tri.normal;
    hit.emissionLevel = tri.emissionLevel;
    if (!hit.blockMaterial) {
        hit.texel = luminaTextureTexel(geom, hit.uv);
        if (hit.particle) {
            hit.texel.a *= unpackUnorm4x8(record.frame.w).a;
            hit.geometricNormal = vec3(0.0, 1.0, 0.0);
        }
    } else if (footprint > 0.0) {
        luminaFilterHit(tri, direction, footprint, hit);
    } else {
        hit.texel = textureLod(blockAtlas, hit.uv, 0.0);
    }
}

void pathRecordFeedback(ivec2 pixel, ivec2 size, uint light, float score, uint salt) {
    if (!(score > 0.0) || isnan(score) || isinf(score)) return;
    score = min(score, 1e12);
    uint slot = atHdr(11) + atPixel(pixel) * 3u;
    float total = uintBitsToFloat(at[slot + 1u]) + score;
    uint seed = luminaPixelSeed(uvec2(pixel), uint(size.x), uint(samplingInfo.y), salt);
    if (luminaNextFloat(seed) < score / total) at[slot] = light;
    at[slot + 1u] = floatBitsToUint(min(total, 1e12));
}

vec3 pathEvaluateInlineNee(ivec2 pixel, ivec2 size, PathVertex vertex, float remaining,
    bool hasContinuation, bool diffuseContinues, uint feedbackSalt, out bool localAvailable, inout uint seed) {
    int count = atCandidateCount();
    int localCount = atLocalCount(count);
    localAvailable = localCount > 0;
    uint tile = localAvailable ? atTile(pixel) : 0u;
    AtLightSample chosen;
    float ratio;
    if (!atChooseLight(vertex.position, vertex.shadingNormal, vertex.geometricNormal, vertex.outgoing,
        vertex.material, tile, remaining, count, localCount, chosen, ratio, seed)) {
        return vec3(0.0);
    }
    float score;
    vec3 direct = atShadeChosenScored(chosen, ratio, vertex.shadingNormal, vertex.geometricNormal, vertex.outgoing, vertex.material,
        hasContinuation, diffuseContinues, tile, count, localCount, 1.0 / float(samplesPerPixel()), score);
    if (direct == vec3(0.0) || !luminaFinite(direct)) return vec3(0.0);
    vec3 shadowOrigin = luminaOffsetRayOrigin(vertex.position, vertex.geometricNormal, chosen.direction);
    vec3 transmittance = atTransmittance(shadowOrigin, chosen.direction, atShadowDistance(chosen, remaining));
    if (transmittance == vec3(0.0)) return vec3(0.0);
    vec3 contribution = direct * transmittance;
    if (!luminaFinite(contribution)) return vec3(0.0);
    if (score > 0.0) pathRecordFeedback(pixel, size, chosen.light | AT_COHERENT, score, feedbackSalt);
    return contribution;
}

vec3 pathEvaluateSkyMis(vec3 direction, ivec2 pixel, bool lightListMis, bool localAvailable, float misPdf) {
    vec3 skyEnv, sun;
    evaluateSkyComponents(direction, skyEnv, sun);
    float skyWeight = 1.0;
    float sunWeight = 1.0;
    if (lightListMis && atEnabled()) {
        uint tile = localAvailable ? atTile(pixel) : 0u;
        uint envLight = atEnvironmentLight(direction);
        uvec3 node = atNode(atEnvLeaf(envLight - 1u).x);
        skyWeight = atEndpointWeight(envLight, float(node.x * node.x) / (4.0 * AT_PI),
            misPdf, misPdf, tile, localAvailable);
        if (dot(sun, sun) > 0.0) {
            sunWeight = atEndpointWeight(0u, atSunPdf(), misPdf, misPdf, tile, localAvailable);
        }
    }
    return skyEnv * skyWeight + sun * sunWeight;
}

vec3 pathEvaluateEmissionMis(ivec2 pixel, LuminaBounceHit hit, vec3 emitted, vec3 previousPos, vec3 throughput,
    bool prevPrimary, bool lightListMis, bool localAvailable, float misPdf, inout uint seed) {
    if (!(dot(emitted, emitted) > 0.0) || !atEnabled() || (!prevPrimary && !lightListMis)) return emitted;
    float solidAnglePdf;
    uint light = atHitLight(hit, previousPos, solidAnglePdf);
    if (light == AT_NONE) return emitted;
    AtFeedback feedback = atReadFeedback(at[11], atPixel(pixel), 3u, false);
    atFeedbackAdd(feedback, light | AT_COHERENT,
        0.3 * luminaLuminance(throughput * emitted) / float(samplesPerPixel()), seed);
    atWriteFeedback(at[11], atPixel(pixel), 3u, feedback);
    if (!lightListMis) return emitted;
    uint tile = localAvailable ? atTile(pixel) : 0u;
    return emitted * atEndpointWeight(light, solidAnglePdf, misPdf, misPdf, tile, localAvailable);
}

#endif
