#ifndef LUMINA_TYNDALL_GLSL
#define LUMINA_TYNDALL_GLSL

#include "height_fog.glsl"

vec3 luminaCameraRayDirection(vec2 uv) {
    vec2 ndc = uv * 2.0 - 1.0;
    // View ray at z = -1; [2][0] / [2][1] carry the sub-pixel jitter.
    vec3 viewRay = vec3((ndc.x + projection[2][0]) / projection[0][0], (ndc.y + projection[2][1]) / projection[1][1], -1.0);
    return normalize(mat3(viewToWorld) * viewRay);
}

vec3 luminaEvaluateSegmentTyndall(
    vec3 origin,
    vec3 direction,
    float maxDist,
    float density,
    bool inWater,
    inout uint seed
) {
    if (maxDist <= 0.0) return vec3(0.0);

    // Same horizon clipping as the sky-miss path: no shafts once the disk is below the terrain horizon.
    vec3 sunDir = normalize(sunDirection.xyz);
    float sunElevation = asin(clamp(sunDir.y, -1.0, 1.0));
    float sunIntensity = celestialParams.x * luminaSunHorizonOverlap(sunElevation, LUMINA_HORIZON_OFFSET, celestialParams.z);
    float moonIntensity = celestialParams.y * luminaSunHorizonOverlap(-sunElevation, LUMINA_HORIZON_OFFSET, celestialParams.z);
    float totalIntensity = sunIntensity + moonIntensity;
    if (!(totalIntensity > 1.0e-5)) return vec3(0.0);

    // Pick sun or moon according to relative energy
    bool moon = luminaNextFloat(seed) * totalIntensity >= sunIntensity;
    float lightIntensity = moon ? moonIntensity : sunIntensity;
    if (!(lightIntensity > 0.0)) return vec3(0.0);

    vec3 externalDirection = moon ? -sunDir : sunDir;
    vec3 internalDirection = externalDirection;
    float jacobian = 1.0;

    float t;
    vec3 scatterWeight;
    float phase;

    if (inWater) {
        // --- Underwater transport: preserved for vivid ocean crepuscular rays ---
        float sigma_s = luminaWaterTyndallDensity();
        vec3 extinction = LUMINA_WATER_ABSORPTION + vec3(sigma_s);
        float rate = min(extinction.r, min(extinction.g, extinction.b));
        float opticalDepth = rate * maxDist;
        float fraction = 1.0 - exp(-opticalDepth);
        float u = luminaNextFloat(seed);
        t = opticalDepth < 0.001 ? u * maxDist : -log(max(1.0 - u * fraction, 1.0e-7)) / rate;

        scatterWeight = opticalDepth < 0.001
            ? vec3(sigma_s * maxDist) * exp(-extinction * t)
            : (sigma_s * fraction / rate) * exp(-(extinction - vec3(rate)) * t);

        if (!atWaterDirection(externalDirection, vec3(0, 1, 0), LUMINA_WATER_IOR,
            internalDirection, jacobian)) return vec3(0.0);

        phase = luminaMiePhase(dot(direction, internalDirection), 0.85);
    } else {
        // --- Air transport: world-anchored height fog ---
        // Distance follows sigma(t) T(0, t) exactly, so the weight is the segment's scattered fraction.
        float h0 = luminaFogHeight(origin);
        float opticalDepth = density * luminaFogPath(h0, direction.y, maxDist);
        float u = luminaNextFloat(seed);
        if (opticalDepth < 1.0e-6) {
            t = u * maxDist;
            scatterWeight = vec3(density * luminaFogRelativeDensity(h0 + direction.y * t) * maxDist);
        } else {
            float fraction = luminaOneMinusExp(opticalDepth);
            float depth = -luminaLog1p(-u * fraction);
            t = clamp(luminaFogPathInverse(h0, direction.y, depth / density), 0.0, maxDist);
            scatterWeight = vec3(fraction);
        }

        // Balanced phase function: brilliant forward halo towards sun + visible side beams
        float cosTheta = dot(direction, internalDirection);
        phase = mix(luminaMiePhase(cosTheta, 0.68), LUMINA_ISOTROPIC_PHASE, 0.25);
    }

    vec3 samplePos = origin + direction * t;

    // Connect to celestial source through scene geometry (and water interface if submerged)
    vec3 transmission;
    float boundary;
    int rays;
    bool inGlass;
    if (!atTraceDistantConnection(samplePos, internalDirection, traceParams.x,
        inWater ? LUMINA_WATER_IOR : 0.0, moon ? 1u : 0u, externalDirection,
        transmission, boundary, rays, inGlass)) return vec3(0.0);

    if (inWater) {
        transmission *= vec3(exp(-luminaWaterTyndallDensity() * boundary));
    } else {
        transmission *= exp(-density * luminaFogPath(luminaFogHeight(samplePos), internalDirection.y, boundary));
    }

    // Atmospheric transmittance shared with the sky disks and direct light; the moon keeps its cool tint.
    vec3 lightColor = luminaCachedCelestialTransmittance(moon) * (moon ? vec3(0.75, 0.88, 1.15) : vec3(1.0));

    vec3 inScattered = scatterWeight * transmission * lightColor * totalIntensity * jacobian * phase;
    if (!luminaFinite(inScattered)) inScattered = vec3(0.0);
    return inScattered;
}

#endif
