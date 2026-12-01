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

void pathRecordFeedback(ivec2 pixel, ivec2 size, uint light, float score, uint salt) {
    if (!(score > 0.0) || isnan(score) || isinf(score)) return;
    score = min(score, 1e12);
    uint slot = atHdr(11) + atPixel(pixel) * 3u;
    float total = uintBitsToFloat(at[slot + 1u]) + score;
    uint seed = luminaPixelSeed(uvec2(pixel), uint(size.x), uint(samplingInfo.y), salt);
    if (luminaNextFloat(seed) < score / total) at[slot] = light;
    at[slot + 1u] = floatBitsToUint(min(total, 1e12));
}

vec3 pathEvaluateInlineNeeScored(ivec2 pixel, ivec2 size, PathVertex vertex, float remaining,
    bool hasContinuation, bool diffuseContinues, out bool localAvailable, inout uint seed,
    out uint feedbackLight, out float feedbackScore) {
    feedbackLight = AT_NONE;
    feedbackScore = 0.0;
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
    vec3 transmittance = atShadowTransmittance(vertex.position, vertex.geometricNormal, chosen, remaining);
    if (transmittance == vec3(0.0)) return vec3(0.0);
    vec3 contribution = direct * transmittance;
    if (!luminaFinite(contribution)) return vec3(0.0);
    if (score > 0.0) {
        feedbackLight = chosen.light | AT_COHERENT;
        feedbackScore = score;
    }
    return contribution;
}

vec3 pathEvaluateInlineNee(ivec2 pixel, ivec2 size, PathVertex vertex, float remaining,
    bool hasContinuation, bool diffuseContinues, uint feedbackSalt, out bool localAvailable, inout uint seed) {
    uint feedbackLight;
    float feedbackScore;
    vec3 contribution = pathEvaluateInlineNeeScored(pixel, size, vertex, remaining, hasContinuation,
        diffuseContinues, localAvailable, seed, feedbackLight, feedbackScore);
    if (feedbackScore > 0.0) pathRecordFeedback(pixel, size, feedbackLight, feedbackScore, feedbackSalt);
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
