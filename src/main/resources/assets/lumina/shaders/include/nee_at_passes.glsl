#ifndef LUMINA_NEE_AT_PASSES_GLSL
#define LUMINA_NEE_AT_PASSES_GLSL

void sharcFinishTail(uint entry, vec3 tail, inout vec3 radiance) {
    if (entry == SHARC_NONE) return;
    sharcAddRadiance(entry, tail);
    if (!sharcWarm(entry)) radiance += tail;
}

void luminaFinishPixel(ivec2 pixel, uint pixelIndex, vec3 radiance, AtFeedback feedback, float alpha) {
    if (atEnabled()) {
        atWriteFeedback(at[11], atPixel(pixel), 3u, feedback);
        at[at[11] + atPixel(pixel) * 3u + 2u] = floatBitsToUint(texelFetch(sceneDepthTex, pixel, 0).r);
    }
    if (luminaSampleIndex() == luminaSamplesPerPixel() - 1) {
        radiance = referenceRadiance(pixelIndex, radiance);
    }
    imageStore(outputColor, pixel, vec4(clamp(radiance, vec3(0.0), vec3(65504.0)), alpha));
}

void luminaPrimaryNeePassMain() {
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
    ivec2 size = textureSize(positionTex, 0);
    if (any(greaterThanEqual(pixel, size))) return;
    uint pixelIndex = uint(pixel.y * size.x + pixel.x);
    if (referenceComplete()) return;
    LUMINA_PROFILE_INIT(pixel, size, samplingInfo.y);
    vec3 radiance = imageLoad(outputColor, pixel).rgb;
    uint header = at[atHdr(30) + pixelIndex];
    uint count = min(header & 0xffu, atHdr(31));
    uint first = (header & AT_REQUEST_SKIP_FIRST) != 0u ? 1u : 0u;
#ifdef LUMINA_PROFILE_TAKER
    { uint activeCount = count - min(first, count);
      uint wMax = subgroupMax(activeCount), wSum = subgroupAdd(activeCount), lanes = subgroupAdd(1u);
      if (takerProfileActive) { takerProfileAdd(20u, uvec2(activeCount, 0u)); takerProfileAdd(21u, uvec2(wMax, 0u));
        takerProfileAdd(22u, uvec2(wSum * 100u / lanes, 0u)); } }
#endif
    uint tile = atTile(pixel);
    uint seed = luminaPixelSeed(uvec2(pixel), uint(size.x), uint(samplingInfo.y), 0xC37u + uint(luminaSampleIndex()) * 0x1000u);
    AtFeedback found = atReadFeedback(at[11], atPixel(pixel), 3u, false);
    AtFeedback feedback = found;
    if (luminaSampleIndex() == 0) {
        feedback = atEmptyFeedback();
        if ((header & 0x80000000u) != 0u) {
            feedback = atReadReprojectedFeedback(pixel, texelFetch(sceneDepthTex, pixel, 0).r, seed);
            feedback.weight *= atDropoff();
        }
        atFeedbackAdd(feedback, found.light, found.weight, seed);
    }
    uint glassSlots = 0u;
    uint sharcEntry = SHARC_NONE;
    vec3 sharcTail = vec3(0.0);
    for (uint slot = first; slot < count; ++slot) {
        AtRequest r = atLoadRequest(pixelIndex, slot);
        if (r.cacheEntry != SHARC_NONE) sharcEntry = r.cacheEntry;
        LUMINA_PROFILE_BEGIN(nee);
        AtLightSample chosen;
        float ratio;
        if (atChooseLight(r.position, r.normal, r.geometricNormal, r.outgoing, r.material, tile, r.screenCoherent,
            r.remaining, r.inMedium, r.water, r.mediumIor, chosen, ratio, seed)) {
            bool local = chosen.light >= AT_DISTANT;
            vec3 origin = atShadowOrigin(r.position, r.geometricNormal, chosen.vertexDirection, r.material);
            float reach = local ? atShadowDistance(chosen, r.remaining) : r.remaining;
            LUMINA_PROFILE_SCOPE_BEGIN(shadow, TAKER_SCOPE_SHADOW);
            int visibility = local && r.inMedium ? (atVisible(origin, chosen.direction, reach) ? AT_SHADOW_VISIBLE : AT_SHADOW_BLOCKED)
                : r.inMedium && r.water ? AT_SHADOW_THROUGH_GLASS : atVisibleBeforeGlass(origin, chosen.direction, reach);
            LUMINA_PROFILE_SCOPE_END(12, shadow, TAKER_SCOPE_SHADOW);
            if (visibility == AT_SHADOW_THROUGH_GLASS) {
                atStoreChosen(pixelIndex, slot, chosen, ratio);
                glassSlots |= 1u << slot;
            } else if (visibility == AT_SHADOW_VISIBLE) {
                vec3 transmission = r.inMedium && !r.water ? vec3(1.0)
                    : atMediumTransmission(chosen.distance, r.remaining, r.inMedium && r.water);
                if (slot == atPrimarySlot(header) && atLightLineSplats())
                    atSplatLightLine(r, chosen, ratio, vec3(1.0), tile, seed);
                vec3 direct = r.throughput * atShadeChosen(chosen, ratio, transmission, 1, false, r.normal,
                    r.outgoing, r.material, r.continuationMaterial, r.continuationRays, tile,
                    r.screenCoherent, r.inMedium, r.water, r.mediumColor, r.throughput, 1.0, feedback, seed);
                if (sharcEntry != SHARC_NONE) sharcTail += direct;
                else radiance += direct;
            }
        }
        LUMINA_PROFILE_END(9, nee);
    }
    sharcFinishTail(sharcEntry, sharcTail, radiance);
    if (glassSlots != 0u) {
        at[atGlassQueue() + 1u + atomicAdd(at[atGlassQueue()], 1u)] = pixelIndex | (glassSlots << 24u);
        atWriteFeedback(at[11], atPixel(pixel), 3u, feedback);
        imageStore(outputColor, pixel, vec4(radiance, 1.0));
    } else {
        luminaFinishPixel(pixel, pixelIndex, radiance, feedback, 1.0);
    }
    LUMINA_PROFILE_FLUSH();
}

void luminaGlassShadowPassMain() {
    uint index = luminaCompactGroupFirst() + gl_LocalInvocationIndex;
    uint queue = atGlassQueue();
    if (index >= at[queue]) return;
    uint entry = at[queue + 1u + index];
    uint pixelIndex = entry & 0xffffffu;
    uint header = at[atHdr(30) + pixelIndex];
    uint slots = entry >> 24u;
    ivec2 size = textureSize(positionTex, 0);
    ivec2 pixel = ivec2(int(pixelIndex) % size.x, int(pixelIndex) / size.x);
    LUMINA_PROFILE_INIT(pixel, size, samplingInfo.y);
    vec3 radiance = imageLoad(outputColor, pixel).rgb;
    AtFeedback feedback = atReadFeedback(at[11], atPixel(pixel), 3u, false);
    uint tile = atTile(pixel);
    uint seed = luminaPixelSeed(uvec2(pixel), uint(size.x), uint(samplingInfo.y), 0xE5Au + uint(luminaSampleIndex()) * 0x1000u);
    uint sharcEntry = SHARC_NONE;
    vec3 sharcTail = vec3(0.0);
    uint first = (header & AT_REQUEST_SKIP_FIRST) != 0u ? 1u : 0u;
    for (uint slot = first; slot < 8u && (slots >> slot) != 0u; ++slot) {
        if ((slots & (1u << slot)) == 0u) {
            if (sharcEnabled() && sharcEntry == SHARC_NONE) {
                uint b = atRequestBase(pixelIndex, slot), stride = atHdr(16) * atHdr(17);
                sharcEntry = atDecodeCacheEntry(at[b + 7u * stride], at[b + 10u * stride] >> 24u);
            }
            continue;
        }
        AtRequest r = atLoadRequest(pixelIndex, slot);
        if (r.cacheEntry != SHARC_NONE) sharcEntry = r.cacheEntry;
        float ratio;
        AtLightSample chosen = atLoadChosen(pixelIndex, slot, r, ratio);
        LUMINA_PROFILE_BEGIN(nee);
        vec3 origin = atShadowOrigin(r.position, r.geometricNormal, chosen.vertexDirection, r.material);
        vec3 transmission;
        int connectionRays;
        bool inGlass;
        LUMINA_PROFILE_SCOPE_BEGIN(shadow, TAKER_SCOPE_SHADOW);
        bool visible = atTraceChosen(origin, chosen, r.remaining, r.inMedium, r.water, r.mediumIor,
            transmission, connectionRays, inGlass);
        LUMINA_PROFILE_SCOPE_END(12, shadow, TAKER_SCOPE_SHADOW);
        if (visible) {
            if (slot == atPrimarySlot(header) && atLightLineSplats())
                atSplatLightLine(r, chosen, ratio, transmission, tile, seed);
            vec3 direct = r.throughput * atShadeChosen(chosen, ratio, transmission, connectionRays, inGlass,
                r.normal, r.outgoing, r.material, r.continuationMaterial, r.continuationRays,
                tile, r.screenCoherent, r.inMedium, r.water, r.mediumColor, r.throughput, 1.0, feedback, seed);
            if (sharcEntry != SHARC_NONE) sharcTail += direct;
            else radiance += direct;
        }
        LUMINA_PROFILE_END(9, nee);
    }
    sharcFinishTail(sharcEntry, sharcTail, radiance);
    luminaFinishPixel(pixel, pixelIndex, radiance, feedback, 1.0);
    LUMINA_PROFILE_FLUSH();
}

#endif
