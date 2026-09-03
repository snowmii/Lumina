#ifndef LUMINA_GIVER_TAKER_GI_GLSL
#define LUMINA_GIVER_TAKER_GI_GLSL

// Keep these layouts in lockstep with HardwareGiverTakerGiLayout.
#define LUMINA_PRIMARY_CAPACITY 4096u
#define LUMINA_SOURCE_STRIDE_BYTES 64u
#define LUMINA_PRIMARY_PROBE_COUNT 8u
#define LUMINA_ACCUMULATION_BINDING 19
#define LUMINA_SOURCE_CHANGE_CAPACITY 256u
#define LUMINA_SOURCE_CHANGES_BINDING 20
#define LUMINA_SECTION_HASH_BINDING 22
#define LUMINA_STATE_EMPTY 0u
#define LUMINA_STATE_WRITING 1u
#define LUMINA_STATE_VALID 2u

// 64 bytes. Key = dimension epoch + section + section geometry + packed primitive ref.
// Dense table indices are frame-local and never persist in source records.
struct LuminaPrimarySource {
    ivec4 sectionKey;   // dimension epoch, section x, section y, section z
    uvec4 triangleKey;  // geometry index, packed primitive ref, section revision, state
    uvec4 geometryInfo; // reserved, physical primitive index, BLAS revision, last update frame
    vec4 radiance;      // emitted RGB, reserved
};

struct LuminaGiverTakerControlDebug {
    uvec4 registry;
    uvec4 valid;
    uvec4 dispatch;
    uvec4 discoveries;
    uvec4 rejects;
    uvec4 projection;
    uvec4 transport;
    uvec4 accumulation; // w: per-frame giver source admission tickets
};

// Maintenance may invalidate this table before transport; transport treats it as read-only afterwards.
layout(std430, set = 0, binding = 14) buffer LuminaPrimaryRead {
    LuminaPrimarySource primaryRead[];
};
layout(std430, set = 0, binding = 15) buffer LuminaPrimaryWrite {
    LuminaPrimarySource primaryWrite[];
};
// Maintenance may invalidate this table before transport; transport treats it as read-only afterwards.
layout(std430, set = 0, binding = 18) buffer LuminaGiverTakerControl {
    LuminaGiverTakerControlDebug controlDebug;
};
bool luminaFinite(float value);
bool luminaFinite(vec3 value);

layout(std430, set = 0, binding = LUMINA_ACCUMULATION_BINDING) buffer LuminaGiverAccumulation {
    uint giverAccumulation[];
};
layout(std430, set = 0, binding = LUMINA_SOURCE_CHANGES_BINDING) readonly buffer LuminaSourceChanges {
    uvec4 sourceChangeHeader; // x: valid record count
    ivec4 sourceChanges[LUMINA_SOURCE_CHANGE_CAPACITY]; // xyz: section coordinates
};
struct LuminaSectionHashEntry {
    ivec4 sectionAndDenseIndex;
    uvec4 reserved;
};
layout(std430, set = 0, binding = LUMINA_SECTION_HASH_BINDING) readonly buffer LuminaSectionHash {
    LuminaSectionHashEntry sectionHashEntries[];
};

uint luminaSectionHash(ivec3 section) {
    uint hash = uint(section.x) * 0x1f1f1f1fu;
    hash = (hash ^ uint(section.y)) * 0x5bd1e995u;
    return (hash ^ uint(section.z)) * 0x27d4eb2du;
}

bool luminaSectionDenseIndex(ivec3 section, out uint denseIndex) {
    uint capacity = uint(sectionHashEntries.length());
    if (capacity == 0u) return false;
    uint slot = luminaSectionHash(section) & (capacity - 1u);
    for (uint probe = 0u; probe < capacity; ++probe) {
        ivec4 entry = sectionHashEntries[slot].sectionAndDenseIndex;
        if (entry.w < 0) return false;
        if (all(equal(entry.xyz, section))) {
            denseIndex = uint(entry.w);
            return true;
        }
        slot = (slot + 1u) & (capacity - 1u);
    }
    return false;
}

const float LUMINA_ACCUMULATION_SCALE = 256.0;

void luminaAccumulate(uint pixelIndex, vec3 radiance) {
    // Accumulation descriptor can lag target resize by an in-flight frame.
    uint base = pixelIndex * 4u;
    if (base > uint(giverAccumulation.length()) - 4u) {
        atomicAdd(controlDebug.rejects.w, 1u);
        return;
    }
    if (!luminaFinite(radiance) || dot(radiance, radiance) <= 1.0e-16) return;
    radiance = clamp(radiance, vec3(0.0), vec3(65504.0));
    uvec3 fixedRadiance = uvec3(round(radiance * LUMINA_ACCUMULATION_SCALE));
    atomicAdd(giverAccumulation[base], fixedRadiance.x);
    atomicAdd(giverAccumulation[base + 1u], fixedRadiance.y);
    atomicAdd(giverAccumulation[base + 2u], fixedRadiance.z);
    atomicAdd(giverAccumulation[base + 3u], 1u);
    atomicAdd(controlDebug.accumulation.x, 1u);
}

struct LuminaSourceKey {
    uint dimensionEpoch;
    ivec3 section;
    uint geometryIndex;
    uint packedPrimitiveRef;
};

LuminaSourceKey luminaMakeSourceKey(
    uint dimensionEpoch,
    ivec3 section,
    uint geometryIndex,
    uint packedPrimitiveRef
) {
    LuminaSourceKey key;
    key.dimensionEpoch = dimensionEpoch;
    key.section = section;
    key.geometryIndex = geometryIndex;
    key.packedPrimitiveRef = packedPrimitiveRef;
    return key;
}

uint luminaHashWord(uint hash, uint value) {
    return (hash ^ value) * 16777619u;
}

// FNV-1a feed plus avalanche. Integer casts preserve signed section-coordinate bits.
uint luminaSourceKeyHash(LuminaSourceKey key) {
    uint hash = 2166136261u;
    hash = luminaHashWord(hash, key.dimensionEpoch);
    hash = luminaHashWord(hash, uint(key.section.x));
    hash = luminaHashWord(hash, uint(key.section.y));
    hash = luminaHashWord(hash, uint(key.section.z));
    hash = luminaHashWord(hash, key.geometryIndex);
    hash = luminaHashWord(hash, key.packedPrimitiveRef);
    hash = (hash ^ (hash >> 16u)) * 2246822519u;
    hash = (hash ^ (hash >> 13u)) * 3266489917u;
    return hash ^ (hash >> 16u);
}

bool luminaSourceKeyMatches(LuminaPrimarySource source, LuminaSourceKey key) {
    return source.sectionKey == ivec4(int(key.dimensionEpoch), key.section)
        && source.triangleKey.x == key.geometryIndex
        && source.triangleKey.y == key.packedPrimitiveRef;
}

bool luminaFinite(vec3 value) {
    return !any(isnan(value)) && !any(isinf(value));
}

bool luminaFinite(float value) {
    return !isnan(value) && !isinf(value);
}

void luminaPublishPrimarySource(
    uint slot,
    LuminaSourceKey key,
    uint tableIndex,
    uint physicalPrimitiveIndex,
    uint blasRevision,
    vec3 radiance,
    uint sectionRevision,
    uint lastUpdateFrame
) {
    primaryWrite[slot].sectionKey = ivec4(int(key.dimensionEpoch), key.section);
    primaryWrite[slot].triangleKey = uvec4(key.geometryIndex, key.packedPrimitiveRef, sectionRevision, LUMINA_STATE_WRITING);
    primaryWrite[slot].geometryInfo = uvec4(0u, physicalPrimitiveIndex, blasRevision, lastUpdateFrame);
    primaryWrite[slot].radiance = vec4(radiance, 0.0);
    memoryBarrierBuffer();
    atomicExchange(primaryWrite[slot].triangleKey.w, LUMINA_STATE_VALID);
}

bool luminaRegisterPrimarySource(
    LuminaSourceKey key,
    uint tableIndex,
    uint physicalPrimitiveIndex,
    uint blasRevision,
    vec3 radiance,
    uint sectionRevision,
    uint lastUpdateFrame
) {
    if (!luminaFinite(radiance) || dot(radiance, radiance) <= 1.0e-12) {
        atomicAdd(controlDebug.rejects.z, 1u);
        return false;
    }

    uint start = luminaSourceKeyHash(key) % LUMINA_PRIMARY_CAPACITY;
    uint oldestSlot = LUMINA_PRIMARY_CAPACITY;
    uint oldestFrame = 0xffffffffu;
    for (uint probe = 0u; probe < LUMINA_PRIMARY_PROBE_COUNT; ++probe) {
        uint slot = (start + probe) % LUMINA_PRIMARY_CAPACITY;
        uint state = atomicAdd(primaryWrite[slot].triangleKey.w, 0u);
        if (state == LUMINA_STATE_EMPTY) {
            if (atomicCompSwap(primaryWrite[slot].triangleKey.w, LUMINA_STATE_EMPTY, LUMINA_STATE_WRITING)
                == LUMINA_STATE_EMPTY) {
                luminaPublishPrimarySource(
                    slot, key, tableIndex, physicalPrimitiveIndex, blasRevision,
                    radiance, sectionRevision, lastUpdateFrame
                );
                atomicAdd(controlDebug.discoveries.x, 1u);
                return true;
            }
            atomicAdd(controlDebug.rejects.w, 1u);
            continue;
        }
        if (state != LUMINA_STATE_VALID) continue;

        LuminaPrimarySource source = primaryWrite[slot];
        if (luminaSourceKeyMatches(source, key)) {
            // Section recapture invalidates stale records before transport. Duplicate hits only refresh LRU age.
            if (source.geometryInfo.w != lastUpdateFrame) {
                atomicMax(primaryWrite[slot].geometryInfo.w, lastUpdateFrame);
            }
            return true;
        }

        atomicAdd(controlDebug.rejects.y, 1u);
        uint frame = source.geometryInfo.w;
        if (oldestSlot == LUMINA_PRIMARY_CAPACITY || frame < oldestFrame) {
            oldestSlot = slot;
            oldestFrame = frame;
        }
    }

    atomicAdd(controlDebug.rejects.x, 1u);
    if (oldestSlot == LUMINA_PRIMARY_CAPACITY) return false;
    if (atomicCompSwap(primaryWrite[oldestSlot].triangleKey.w, LUMINA_STATE_VALID, LUMINA_STATE_WRITING)
        != LUMINA_STATE_VALID) {
        atomicAdd(controlDebug.rejects.w, 1u);
        return false;
    }
    luminaPublishPrimarySource(
        oldestSlot, key, tableIndex, physicalPrimitiveIndex, blasRevision,
        radiance, sectionRevision, lastUpdateFrame
    );
    atomicAdd(controlDebug.discoveries.z, 1u);
    return true;
}

// Project a section-origin-space hit onto raster and validate against visible G-buffer
// position. Giver-only use: no transport or cache lookup happens here.
bool luminaProjectGiverHit(
    vec3 sceneHit,
    vec3 cameraOffset,
    mat3 viewToWorld,
    mat4 projection,
    sampler2D rasterPositionTexture,
    sampler2D rasterNormalTexture,
    out ivec2 pixel
) {
    atomicAdd(controlDebug.projection.x, 1u);
    pixel = ivec2(0);

    vec3 viewHit = transpose(viewToWorld) * (sceneHit - cameraOffset);
    vec4 clip = projection * vec4(viewHit, 1.0);
    if (!luminaFinite(viewHit) || !luminaFinite(clip.xyz) || !luminaFinite(clip.w)
        || viewHit.z >= 0.0 || clip.w <= 0.0) {
        atomicAdd(controlDebug.projection.w, 1u);
        return false;
    }
    vec3 ndc = clip.xyz / clip.w;
    if (!luminaFinite(ndc) || ndc.z < 0.0 || any(greaterThan(ndc, vec3(1.0)))
        || any(lessThan(ndc.xy, vec2(-1.0)))) {
        atomicAdd(controlDebug.projection.w, 1u);
        return false;
    }

    ivec2 size = textureSize(rasterPositionTexture, 0);
    pixel = ivec2(floor((ndc.xy * 0.5 + 0.5) * vec2(size)));
    if (any(lessThan(pixel, ivec2(0))) || any(greaterThanEqual(pixel, size))) {
        atomicAdd(controlDebug.projection.w, 1u);
        return false;
    }

    // Perspective projection gives one pixel's view-space footprint at this depth.
    float depth = max(abs(viewHit.z), 1.0e-4);
    float footprintX = 2.0 * depth / max(abs(projection[0][0]) * float(size.x), 1.0e-4);
    float footprintY = 2.0 * depth / max(abs(projection[1][1]) * float(size.y), 1.0e-4);
    float pixelFootprint = 1.5 * length(vec2(footprintX, footprintY));
    vec4 raster = texelFetch(rasterPositionTexture, pixel, 0);
    vec3 rasterNormal = texelFetch(rasterNormalTexture, pixel, 0).xyz;
    vec3 delta = viewHit - raster.xyz;
    float planeTolerance = max(0.002, pixelFootprint * 0.005);
    bool behindVisiblePlane = dot(rasterNormal, rasterNormal) > 1.0e-8
        && abs(dot(delta, normalize(rasterNormal))) > planeTolerance;
    if (raster.w <= 0.0 || !luminaFinite(raster.xyz) || !luminaFinite(rasterNormal)
        || distance(viewHit, raster.xyz) > pixelFootprint || behindVisiblePlane) {
        atomicAdd(controlDebug.projection.z, 1u);
        return false;
    }

    atomicAdd(controlDebug.projection.y, 1u);
    return true;
}

#ifdef LUMINA_GIVER_ACCUMULATION
vec3 receiverScenePosition(ivec2 pixel) {
    vec4 position = texelFetch(positionTex, pixel, 0);
    return cameraOffset.xyz + mat3(viewToWorld) * position.xyz;
}

void accumulateVisibleHit(vec3 incident, vec3 direction, vec3 hitPosition) {
    ivec2 pixel;
    if (!luminaProjectGiverHit(
        hitPosition, cameraOffset.xyz, mat3(viewToWorld), projection,
        positionTex, normalTex, pixel
    )) return;
    ivec2 outputSize = textureSize(positionTex, 0);
    if (any(lessThan(pixel, ivec2(0))) || any(greaterThanEqual(pixel, outputSize))) return;
    atomicAdd(controlDebug.transport.y, 1u);
    vec4 normalTexel = texelFetch(normalTex, pixel, 0);
    vec4 materialTexel = texelFetch(primaryMaterialTex, pixel, 0);
    vec4 specularTexel = texelFetch(specularTex, pixel, 0);
    vec3 receiverPosition = receiverScenePosition(pixel);
    vec3 receiverNormal = normalize(mat3(viewToWorld) * normalTexel.xyz);
    vec3 eyePosition = cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz;
    vec3 outgoing = normalize(eyePosition - receiverPosition);
    LuminaSurface material = luminaSurfaceFromPrimary(
        materialTexel.rgb, specularTexel.rgb, normalTexel.w, materialTexel.a
    );
    vec3 incoming = normalize(-direction);
    vec3 visible = incident * luminaEvaluateBsdf(material, receiverNormal, outgoing, incoming)
        * max(dot(receiverNormal, incoming), 0.0);
    if (luminaFinite(visible) && dot(visible, visible) > 1.0e-16) {
        uint pixelIndex = uint(pixel.y * outputSize.x + pixel.x);
        luminaAccumulate(pixelIndex, visible);
    }
}

void luminaTraceGiverRay(
    vec3 origin,
    vec3 direction,
    vec3 throughput,
    int maxBounces,
    float maxDistance,
    float blockLightIntensity,
    bool inMedium,
    float mediumIor,
    vec3 mediumColor,
    bool hollowGlass,
    inout uint seed
) {
    int scatterDepth = 0;
    for (int queryStep = 0; queryStep < 16; ++queryStep) {
        if (!luminaFinite(throughput) || dot(throughput, throughput) <= 1.0e-16) break;
        LuminaBounceHit path;
        if (!luminaRayQueryNearestMaterial(origin, direction, maxDistance, path)) {
            throughput *= inMedium ? luminaBeerLambert(mediumColor, maxDistance) : vec3(1.0);
            atomicAdd(controlDebug.transport.w, 1u);
            break;
        }
        throughput *= inMedium ? luminaBeerLambert(mediumColor, path.distance) : vec3(1.0);
        if (!luminaFinite(throughput) || dot(throughput, throughput) <= 1.0e-16) break;

        LuminaHitSurface hitSurface = luminaSurfaceFromHit(
            path.texel, path.tint, path.uv,
            dot(path.geometricNormal, direction) > 0.0 ? -path.geometricNormal : path.geometricNormal,
            path.tangent,
            dot(path.geometricNormal, direction) > 0.0 ? -path.tangentHandedness : path.tangentHandedness
        );
        vec3 emitted = hitSurface.emissionRadiance * blockLightIntensity;
        if (dot(emitted, emitted) <= 1.0e-12) {
            emitted = luminaDirectBrightness(path.texel, path.emissionLevel, blockLightIntensity);
        }
        if (dot(emitted, emitted) > 1.0e-12) {
            atomicAdd(controlDebug.transport.z, 1u);
            break;
        }
        if (path.translucentLayer) {
            bool entering = dot(direction, path.geometricNormal) < 0.0;
            vec3 interfaceNormal = entering ? normalize(path.geometricNormal) : -normalize(path.geometricNormal);
            LuminaDielectricSample dielectric = hollowGlass
                ? luminaSampleThinDielectric(
                    direction, interfaceNormal, path.ior, path.transmissionWeight, seed
                )
                : luminaSampleDielectric(
                    direction, interfaceNormal, inMedium ? mediumIor : 1.0,
                    entering ? path.ior : 1.0, path.transmissionWeight, seed
                );
            if (!dielectric.valid) break;
            vec3 boundaryColor = luminaTranslucentTransmittance(
                luminaSrgbToLinear(clamp(path.texel.rgb * path.tint, vec3(0.0), vec3(1.0))),
                path.texel.a
            );
            if (dielectric.refracted && hollowGlass) {
                throughput *= boundaryColor;
            } else if (dielectric.refracted) {
                if (entering) {
                    inMedium = true;
                    mediumIor = path.ior;
                    mediumColor = boundaryColor;
                } else {
                    inMedium = false;
                    mediumIor = 1.0;
                    mediumColor = vec3(1.0);
                }
            }
            direction = dielectric.direction;
            origin = luminaOffsetRayOrigin(
                path.position, normalize(path.geometricNormal), dielectric.direction
            );
            atomicAdd(controlDebug.accumulation.z, 1u);
            continue;
        }

        atomicAdd(controlDebug.transport.x, 1u);
        vec3 hitNormal = path.geometricNormal;
        float handedness = path.tangentHandedness;
        if (dot(hitNormal, direction) > 0.0) {
            hitNormal = -hitNormal;
            handedness = -handedness;
        }
        accumulateVisibleHit(throughput, direction, path.position);
        if (scatterDepth >= maxBounces) break;

        LuminaBsdfSample bsdfSample = luminaSampleBsdf(
            hitSurface.material, hitSurface.shadingNormal, normalize(-direction), seed
        );
        float nDotL = max(dot(hitSurface.shadingNormal, bsdfSample.direction), 0.0);
        if (!(bsdfSample.pdf > 1.0e-8) || nDotL <= 1.0e-8) break;
        throughput *= bsdfSample.f * nDotL / bsdfSample.pdf;
        if (!luminaFinite(throughput)) break;
        direction = bsdfSample.direction;
        origin = luminaOffsetRayOrigin(path.position, hitNormal, direction);
        scatterDepth++;
        atomicAdd(controlDebug.accumulation.z, 1u);
    }
}
#endif

#endif
