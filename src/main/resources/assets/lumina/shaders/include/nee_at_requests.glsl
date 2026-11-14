#ifndef LUMINA_NEE_AT_REQUESTS_GLSL
#define LUMINA_NEE_AT_REQUESTS_GLSL

uint atPackDirection(vec3 n) {
    n /= abs(n.x) + abs(n.y) + abs(n.z);
    vec2 p = n.z >= 0.0 ? n.xy : (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    return packSnorm2x16(p);
}

vec3 atUnpackDirection(uint packed) {
    vec2 p = unpackSnorm2x16(packed);
    vec3 n = vec3(p, 1.0 - abs(p.x) - abs(p.y));
    if (n.z < 0.0) n.xy = (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    return normalize(n);
}

const uint AT_REQUEST_WORDS = 19u;
const uint AT_FLAG_CACHE_VERTEX = 16u;
const uint AT_FLAG_VOLUME = 32u;
const uint AT_REQUEST_SKIP_FIRST = 0x40000000u;

uint atRequestBase(uint pixelIndex, uint slot) {
    uint pixels = atHdr(16) * atHdr(17);
    return atHdr(30) + pixels + slot * AT_REQUEST_WORDS * pixels + pixelIndex;
}

uint atGlassQueueOf(uint requestBase, uint pixels, uint slots) {
    return requestBase + pixels * (1u + slots * AT_REQUEST_WORDS);
}

uint atGlassQueue() {
    return atGlassQueueOf(atHdr(30), atHdr(16) * atHdr(17), atHdr(31));
}

uint luminaCompactGroupFirst() {
    return (gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x) * 64u;
}

struct AtRequest {
    vec3 position, normal, geometricNormal, outgoing, throughput, mediumColor;
    LuminaSurface material, continuationMaterial;
    int continuationRays;
    bool screenCoherent, inMedium, water;
    uint cacheEntry;
    float remaining, mediumIor;
};

uint atDecodeCacheEntry(uint packedBlue, uint flags) {
    if ((flags & AT_FLAG_CACHE_VERTEX) == 0u) return SHARC_NONE;
    return (packedBlue >> 16u) | ((flags >> 6u) << 16u);
}

AtRequest atLoadRequest(uint pixelIndex, uint slot) {
    uint b = atRequestBase(pixelIndex, slot), stride = atHdr(16) * atHdr(17);
    AtRequest r;
    r.position = vec3(uintBitsToFloat(at[b]), uintBitsToFloat(at[b + 1u * stride]), uintBitsToFloat(at[b + 2u * stride]));
    r.normal = atUnpackDirection(at[b + 3u * stride]);
    r.geometricNormal = atUnpackDirection(at[b + 4u * stride]);
    r.outgoing = atUnpackDirection(at[b + 5u * stride]);
    vec2 rg = unpackHalf2x16(at[b + 6u * stride]);
    uint packedBlue = at[b + 7u * stride];
    r.throughput = vec3(rg, unpackHalf2x16(packedBlue).x);
    vec4 albedo = unpackUnorm4x8(at[b + 9u * stride]);
    uint word10 = at[b + 10u * stride];
    uint flags = word10 >> 24u;
    vec2 roughness = unpackUnorm2x16(at[b + 11u * stride]);
    uint word13 = at[b + 13u * stride];
    r.material.diffuseAlbedo = albedo.rgb;
    r.material.transmissionWeight = albedo.a;
    r.material.specularF0 = unpackUnorm4x8(word10).rgb;
    r.material.linearRoughness = roughness.x;
    r.material.diffuseWeight = roughness.y;
    r.material.ior = (flags & AT_FLAG_VOLUME) != 0u ? -1.0 : 1.5;
    r.continuationMaterial = r.material;
    if ((flags & 1u) != 0u) r.continuationMaterial.diffuseWeight = 0.0;
    r.continuationRays = int(word13 >> 24u);
    r.screenCoherent = (flags & 2u) != 0u;
    r.remaining = uintBitsToFloat(at[b + 8u * stride]);
    r.inMedium = (flags & 4u) != 0u;
    r.water = (flags & 8u) != 0u;
    r.cacheEntry = atDecodeCacheEntry(packedBlue, flags);
    r.mediumIor = uintBitsToFloat(at[b + 12u * stride]);
    r.mediumColor = unpackUnorm4x8(word13).rgb;
    return r;
}

void atStoreChosen(uint pixelIndex, uint slot, AtLightSample chosen, float ratio) {
    uint b = atRequestBase(pixelIndex, slot), stride = atHdr(16) * atHdr(17);
    at[b + 14u * stride] = chosen.light | (chosen.localSource ? 0x80000000u : 0u);
    at[b + 15u * stride] = atPackDirection(chosen.direction);
    at[b + 16u * stride] = packUnorm2x16(chosen.emitterBarycentric);
    at[b + 17u * stride] = floatBitsToUint(ratio);
    at[b + 18u * stride] = floatBitsToUint(chosen.distance);
}

AtLightSample atLoadChosen(uint pixelIndex, uint slot, AtRequest r, out float ratio) {
    uint b = atRequestBase(pixelIndex, slot), stride = atHdr(16) * atHdr(17);
    uint word14 = at[b + 14u * stride];
    AtLightSample s;
    s.light = word14 & 0x7fffffffu;
    s.localSource = (word14 & 0x80000000u) != 0u;
    s.direction = atUnpackDirection(at[b + 15u * stride]);
    s.emitterBarycentric = unpackUnorm2x16(at[b + 16u * stride]);
    ratio = uintBitsToFloat(at[b + 17u * stride]);
    s.distance = uintBitsToFloat(at[b + 18u * stride]);
    s.globalPdf = -1.0;
    s.radianceOverPdf = 0.0;
    s.vertexDirection = s.direction;
    s.jacobian = 1.0;
    if (r.inMedium && r.water && s.light < AT_DISTANT)
        atWaterDirection(s.direction, vec3(0, 1, 0), r.mediumIor, s.vertexDirection, s.jacobian);
    return s;
}

void atStoreRequest(uint pixelIndex, uint slot, vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing,
    LuminaSurface material, bool continuationDiffuseOff, int continuationRays, bool screenCoherent,
    float remaining, bool inMedium, bool water, float mediumIor, vec3 mediumColor, vec3 throughput, uint cacheEntry) {
    if (slot >= atHdr(31)) return;
    uint b = atRequestBase(pixelIndex, slot), stride = atHdr(16) * atHdr(17);
    vec3 t = min(throughput, vec3(65504.0));
    uint flags = (continuationDiffuseOff ? 1u : 0u) | (screenCoherent ? 2u : 0u) | (inMedium ? 4u : 0u) |
        (water ? 8u : 0u) | (atVolumeVertex(material) ? AT_FLAG_VOLUME : 0u);
    uint packedBlue = packHalf2x16(vec2(t.b, 0.0));
    if (cacheEntry != SHARC_NONE) {
        flags |= AT_FLAG_CACHE_VERTEX | ((cacheEntry >> 16u) << 6u);
        packedBlue |= (cacheEntry & 0xffffu) << 16u;
    }
    at[b] = floatBitsToUint(position.x);
    at[b + 1u * stride] = floatBitsToUint(position.y);
    at[b + 2u * stride] = floatBitsToUint(position.z);
    at[b + 3u * stride] = atPackDirection(normal);
    at[b + 4u * stride] = atPackDirection(geometricNormal);
    at[b + 5u * stride] = atPackDirection(outgoing);
    at[b + 6u * stride] = packHalf2x16(t.rg);
    at[b + 7u * stride] = packedBlue;
    at[b + 8u * stride] = floatBitsToUint(remaining);
    at[b + 9u * stride] = packUnorm4x8(vec4(material.diffuseAlbedo, material.transmissionWeight));
    at[b + 10u * stride] = packUnorm4x8(vec4(material.specularF0, 0.0)) | (flags << 24u);
    at[b + 11u * stride] = packUnorm2x16(vec2(material.linearRoughness, material.diffuseWeight));
    at[b + 12u * stride] = floatBitsToUint(mediumIor);
    at[b + 13u * stride] = packUnorm4x8(vec4(mediumColor, 0.0)) | (uint(clamp(continuationRays, 0, 255)) << 24u);
}

void atStoreVolumeRequest(uint pixelIndex, uint slot, vec3 position, vec3 outgoing, int continuationRays,
    bool screenCoherent, float remaining, bool water, vec3 throughput) {
    LuminaSurface volume = LuminaSurface(vec3(0.0), vec3(0.0), 1.0, 0.0, 0.0, -1.0);
    atStoreRequest(pixelIndex, slot, position, outgoing, outgoing, outgoing, volume, false, continuationRays,
        screenCoherent, remaining, water, water, water ? LUMINA_WATER_IOR : 1.0, vec3(1.0), throughput, SHARC_NONE);
}

void atConsiderViewSegment(uint pixelIndex, inout LuminaVolumeReservoir volume, vec3 origin, vec3 direction,
    float distance, float remaining, bool water, vec3 throughput, inout uint seed) {
    if (!atEnabled()) {
        luminaConsiderVolumeSegment(volume, origin, direction, distance, remaining, water, throughput, seed);
        return;
    }
    LuminaVolumeReservoir candidate;
    candidate.weight = volume.weight;
    if (luminaConsiderVolumeSegment(candidate, origin, direction, distance, remaining, water, throughput, seed))
        atStoreVolumeRequest(pixelIndex, 0u, candidate.position, -candidate.direction, 0,
            true, candidate.remaining, candidate.water, candidate.color);
    volume.weight = candidate.weight;
}

void atScaleViewRequest(uint pixelIndex, float weight) {
    uint b = atRequestBase(pixelIndex, 0u), stride = atHdr(16) * atHdr(17);
    vec2 rg = unpackHalf2x16(at[b + 6u * stride]);
    float blue = unpackHalf2x16(at[b + 7u * stride]).x;
    vec3 throughput = min(vec3(rg, blue) * weight, vec3(65504.0));
    at[b + 6u * stride] = packHalf2x16(throughput.rg);
    at[b + 7u * stride] = packHalf2x16(vec2(throughput.b, 0.0));
}

bool atLightLineSplats() { return atEnabled() && luminaTyndallEnabled() && (samplingInfo.z & 128) != 0; }

uint atPrimarySlot(uint header) { return ((header >> 8u) & 15u) - 1u; }

void atClearSplat(uint pixelIndex) {
    uint b = atRequestBase(pixelIndex, 0u), stride = atHdr(16) * atHdr(17);
    for (uint channel = 0u; channel < 3u; ++channel) at[b + channel * stride] = 0u;
}

float atViewAxisCos(vec3 fromEye) {
    return -(transpose(mat3(viewToWorld)) * fromEye).z / length(fromEye);
}

bool atProjectToPixel(vec3 fromEye, ivec2 size, out ivec2 pixel) {
    vec3 view = transpose(mat3(viewToWorld)) * fromEye;
    if (!(view.z < 0.0)) return false;
    vec2 ndc = vec2(projection[0][0] * view.x + projection[2][0] * view.z,
        projection[1][1] * view.y + projection[2][1] * view.z) / -view.z;
    pixel = ivec2(floor((ndc * 0.5 + 0.5) * vec2(size)));
    return all(greaterThanEqual(pixel, ivec2(0))) && all(lessThan(pixel, size));
}

void atSplatLightLine(AtRequest r, AtLightSample chosen, float ratio, vec3 transmission, uint tile, inout uint seed) {
    float density = luminaTyndallDensity();
    if (r.inMedium || !(density > 0.0)) return;
    vec3 eye = cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz;
    vec3 toLight = chosen.vertexDirection;
    float lineEnd = chosen.light >= AT_DISTANT ? chosen.distance : r.remaining;
    vec3 sourceFromEye = r.position - eye;
    float along = dot(sourceFromEye, toLight);
    float disc = along * along - dot(sourceFromEye, sourceFromEye) + LUMINA_HAZE_RANGE * LUMINA_HAZE_RANGE;
    if (!(disc > 0.0)) return;
    float near = max(-along - sqrt(disc), 0.0), far = min(-along + sqrt(disc), lineEnd);
    if (!(far > near)) return;
    float t = mix(near, far, luminaNextFloat(seed));
    vec3 scatterFromEye = sourceFromEye + toLight * t;
    float scatterDistance = length(scatterFromEye);
    ivec2 size = textureSize(positionTex, 0);
    ivec2 target;
    if (scatterDistance < LUMINA_CAMERA_FOG_START || !atProjectToPixel(scatterFromEye, size, target)) return;
    PrimarySurface blocker;
    if (reconstructPrimarySurface(target, blocker) && distance(eye, blocker.surfacePos) <= scatterDistance) return;
    float sourceDistance = length(sourceFromEye);
    float facing = max(dot(r.geometricNormal, -sourceFromEye / sourceDistance), 0.05);
    float footprint = max(dot(r.geometricNormal, toLight), 0.0) / facing
        * pow(atViewAxisCos(sourceFromEye) / atViewAxisCos(scatterFromEye), 3.0)
        * (sourceDistance * sourceDistance) / (scatterDistance * scatterDistance);
    vec3 glow = atChosenEmitted(chosen, transmission) * atChosenCoefficient(chosen, ratio, tile, r.screenCoherent)
        * luminaMediumTransmittance(scatterDistance, traceParams.x, false)
        * luminaMediumTransmittance(lineEnd - t, traceParams.x - scatterDistance, false)
        * (density * luminaTyndallPhase(dot(toLight, scatterFromEye) / scatterDistance, false) * (far - near) * footprint
            / float(luminaSamplesPerPixel()));
    if (!luminaFinite(glow)) return;
    uint b = atRequestBase(uint(target.y * size.x + target.x), 0u), stride = atHdr(16) * atHdr(17);
    atomicAdd(atFloat[b], glow.r);
    atomicAdd(atFloat[b + stride], glow.g);
    atomicAdd(atFloat[b + 2u * stride], glow.b);
}

void luminaResolveLightLineSplatsMain() {
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
    ivec2 size = textureSize(positionTex, 0);
    if (any(greaterThanEqual(pixel, size)) || referenceComplete()) return;
    uint pixelIndex = uint(pixel.y * size.x + pixel.x);
    uint b = atRequestBase(pixelIndex, 0u), stride = atHdr(16) * atHdr(17);
    vec3 glow = vec3(atFloat[b], atFloat[b + stride], atFloat[b + 2u * stride]);
    if (!(dot(glow, glow) > 0.0)) return;
    vec4 color = imageLoad(outputColor, pixel);
    if (LUMINA_REFERENCE_MODE && samplingInfo.w >= 0 && luminaSampleIndex() == luminaSamplesPerPixel() - 1) {
        color.rgb = referenceMean[pixelIndex].rgb + glow / float(samplingInfo.w + 1);
        referenceMean[pixelIndex] = vec4(color.rgb, 1.0);
    } else {
        color.rgb += glow;
    }
    imageStore(outputColor, pixel, vec4(clamp(color.rgb, vec3(0.0), vec3(65504.0)), color.a));
}

#endif
