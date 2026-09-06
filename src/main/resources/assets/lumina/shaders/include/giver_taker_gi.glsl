#ifndef LUMINA_GIVER_TAKER_GI_GLSL
#define LUMINA_GIVER_TAKER_GI_GLSL

// Keep layout in lockstep with HardwareGiverTakerGiLayout.
#define LUMINA_ACCUMULATION_BINDING 15

#include "primary_depth.glsl"

bool luminaFinite(float value);
bool luminaFinite(vec3 value);

layout(std430, set = 0, binding = LUMINA_ACCUMULATION_BINDING) buffer LuminaGiverAccumulation {
    uint giverAccumulation[];
};

const float LUMINA_ACCUMULATION_SCALE = 256.0;

void luminaAccumulate(uint pixelIndex, vec3 radiance) {
    // Accumulation descriptor can lag target resize by an in-flight frame.
    uint base = pixelIndex * 4u;
    if (base > uint(giverAccumulation.length()) - 4u) {
        return;
    }
    if (!luminaFinite(radiance) || dot(radiance, radiance) <= 1.0e-16) return;
    radiance = clamp(radiance, vec3(0.0), vec3(65504.0));
    uvec3 fixedRadiance = uvec3(round(radiance * LUMINA_ACCUMULATION_SCALE));
    atomicAdd(giverAccumulation[base], fixedRadiance.x);
    atomicAdd(giverAccumulation[base + 1u], fixedRadiance.y);
    atomicAdd(giverAccumulation[base + 2u], fixedRadiance.z);
    atomicAdd(giverAccumulation[base + 3u], 1u);
}

bool luminaFinite(vec3 value) {
    return !any(isnan(value)) && !any(isinf(value));
}

bool luminaFinite(float value) {
    return !isnan(value) && !isinf(value);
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
    pixel = ivec2(0);

    vec3 viewHit = transpose(viewToWorld) * (sceneHit - cameraOffset);
    vec4 clip = projection * vec4(viewHit, 1.0);
    if (!luminaFinite(viewHit) || !luminaFinite(clip.xyz) || !luminaFinite(clip.w)
        || viewHit.z >= 0.0 || clip.w <= 0.0) {
        return false;
    }
    vec3 ndc = clip.xyz / clip.w;
    if (!luminaFinite(ndc) || ndc.z < 0.0 || any(greaterThan(ndc, vec3(1.0)))
        || any(lessThan(ndc.xy, vec2(-1.0)))) {
        return false;
    }

    ivec2 size = textureSize(rasterPositionTexture, 0);
    pixel = ivec2(floor((ndc.xy * 0.5 + 0.5) * vec2(size)));
    if (any(lessThan(pixel, ivec2(0))) || any(greaterThanEqual(pixel, size))) {
        return false;
    }

    // Perspective projection gives one pixel's view-space footprint at this depth.
    float depth = max(abs(viewHit.z), 1.0e-4);
    float footprintX = 2.0 * depth / max(abs(projection[0][0]) * float(size.x), 1.0e-4);
    float footprintY = 2.0 * depth / max(abs(projection[1][1]) * float(size.y), 1.0e-4);
    float pixelFootprint = max(3.0 * length(vec2(footprintX, footprintY)), 0.08);
    vec4 raster = texelFetch(rasterPositionTexture, pixel, 0);
    vec3 rasterNormal = texelFetch(rasterNormalTexture, pixel, 0).xyz;
    vec3 delta = viewHit - raster.xyz;
    float planeTolerance = max(0.06, pixelFootprint * 0.5);
    bool occluded = dot(rasterNormal, rasterNormal) > 1.0e-8
        && dot(delta, normalize(rasterNormal)) > planeTolerance;
    if (!luminaPrimaryDepthMatches(raster.w, texelFetch(sceneDepthTex, pixel, 0).r)
        || !luminaFinite(raster.xyz) || !luminaFinite(rasterNormal)
        || distance(viewHit, raster.xyz) > pixelFootprint || occluded) {
        return false;
    }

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
    vec4 normalTexel = texelFetch(normalTex, pixel, 0);
    vec4 materialTexel = texelFetch(primaryMaterialTex, pixel, 0);
    vec4 opticalTexel = texelFetch(primaryOpticalTex, pixel, 0);
    bool isDielectric = opticalTexel.x > 0.5;
    vec3 rawF0 = isDielectric
        ? vec3(pow((opticalTexel.z - 1.0) / max(opticalTexel.z + 1.0, 1.0e-4), 2.0))
        : opticalTexel.yzw;
    vec3 receiverPosition = receiverScenePosition(pixel);
    vec3 receiverNormal = normalize(mat3(viewToWorld) * normalTexel.xyz);
    vec3 eyePosition = cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz;
    vec3 outgoing = normalize(eyePosition - receiverPosition);
    float receiverAlpha = normalTexel.w * normalTexel.w;
    LuminaSurface material = luminaSurfaceFromPrimary(
        materialTexel.rgb, rawF0, receiverAlpha, materialTexel.a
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
            break;
        }
        throughput *= inMedium ? luminaBeerLambert(mediumColor, path.distance) : vec3(1.0);
        if (!luminaFinite(throughput) || dot(throughput, throughput) <= 1.0e-16) break;

        LuminaHitSurface hitSurface = luminaSurfaceFromHit(
            path.texel, path.tint, path.uv,
            dot(path.geometricNormal, direction) > 0.0 ? -path.geometricNormal : path.geometricNormal,
            path.tangent,
            dot(path.geometricNormal, direction) > 0.0 ? -path.tangentHandedness : path.tangentHandedness,
            normalize(-direction)
        );
        vec3 emitted = hitSurface.emissionRadiance * blockLightIntensity;
        if (dot(emitted, emitted) <= 1.0e-12) {
            emitted = luminaDirectBrightness(path.texel, path.emissionLevel, blockLightIntensity);
        }
        if (dot(emitted, emitted) > 1.0e-12) {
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
            continue;
        }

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
        if (dot(hitNormal, bsdfSample.direction) <= 1.0e-4) break;
        throughput *= bsdfSample.f * nDotL / bsdfSample.pdf;
        if (!luminaFinite(throughput)) break;
        direction = bsdfSample.direction;
        origin = luminaOffsetRayOrigin(path.position, hitNormal, direction);
        scatterDepth++;
    }
}
#endif

#endif
