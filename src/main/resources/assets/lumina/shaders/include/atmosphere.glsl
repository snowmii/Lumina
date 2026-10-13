#ifndef LUMINA_ATMOSPHERE_GLSL
#define LUMINA_ATMOSPHERE_GLSL

// ============================================================================
// Physical Constants & Scattering Coefficients
// ============================================================================

const float LUMINA_PLANET_RADIUS   = 6371000.0; // 6371 km
const float LUMINA_ATMOS_RADIUS    = 6471000.0; // 100 km atmosphere thickness
const float LUMINA_HR              = 8000.0;    // Rayleigh scale height (8 km)
const float LUMINA_HM              = 1200.0;    // Mie scale height (1.2 km)
const float LUMINA_HO_PEAK         = 25000.0;   // Ozone layer peak altitude (25 km)
const float LUMINA_HO_WIDTH        = 15000.0;   // Ozone layer half-width (15 km)

// Standard sea-level scattering coefficients (m^-1)
const vec3 LUMINA_BETA_R           = vec3(5.802e-6, 13.558e-6, 33.100e-6); // Rayleigh (RGB ~680, 550, 440nm)
const vec3 LUMINA_BETA_M_SCAT      = vec3(3.996e-6);                        // Mie scattering
const vec3 LUMINA_BETA_M_EXT       = vec3(4.440e-6);                        // Mie extinction (scat / 0.9)
const vec3 LUMINA_BETA_O_ABS       = vec3(0.650e-6, 1.881e-6, 0.085e-6);   // Ozone Chappuis absorption
const float LUMINA_MIE_G           = 0.76;                                  // Mie forward asymmetry

const float LUMINA_PI              = 3.141592653589793;
const float LUMINA_ISOTROPIC_PHASE = 1.0 / (4.0 * LUMINA_PI);
const float LUMINA_MS_FACTOR       = 0.65; // Isotropic multiple-scattering ratio
const vec3 LUMINA_GROUND_ALBEDO    = vec3(0.15, 0.20, 0.10); // Average terrain reflectance

// ============================================================================
// Atmospheric Phase Functions
// ============================================================================

float luminaRayleighPhase(float cosTheta) {
    return (3.0 / (16.0 * LUMINA_PI)) * (1.0 + cosTheta * cosTheta);
}

float luminaMiePhase(float cosTheta, float g) {
    float g2 = g * g;
    float denom = 1.0 + g2 - 2.0 * g * cosTheta;
    return (1.0 / (4.0 * LUMINA_PI)) * ((1.0 - g2) / max(denom * sqrt(max(denom, 1.0e-5)), 1.0e-6));
}

// Ray - sphere intersection returning distance to exit atmosphere
bool luminaIntersectAtmosphere(vec3 ro, vec3 rd, float rad, out float t0, out float t1) {
    float b = dot(ro, rd);
    float c = dot(ro, ro) - rad * rad;
    float d = b * b - c;
    if (d < 0.0) return false;
    float s = sqrt(d);
    t0 = -b - s;
    t1 = -b + s;
    return true;
}

// Optical depth from point P toward light source direction L
vec3 luminaOpticalDepthToSun(vec3 p, vec3 sunDir) {
    float t0, t1;
    // Intersections behind the observer do not occlude the light. Checking
    // analytically also catches planet crossings between integration samples.
    if (luminaIntersectAtmosphere(p, sunDir, LUMINA_PLANET_RADIUS, t0, t1) && t1 > 0.0 && t0 > 0.0) {
        return vec3(1.0e10);
    }
    if (!luminaIntersectAtmosphere(p, sunDir, LUMINA_ATMOS_RADIUS, t0, t1) || t1 <= 0.0) {
        return vec3(0.0);
    }
    const float stepWeights[4] = float[4](0.0625, 0.1875, 0.3125, 0.4375);
    const float startSquares[4] = float[4](0.0, 0.0625, 0.25, 0.5625);
    vec3 depth = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        // Concentrate samples in the dense lower atmosphere (Mie scale: 1.2 km).
        float stepSize = t1 * stepWeights[i];
        vec3 samplePos = p + sunDir * (t1 * startSquares[i] + 0.5 * stepSize);
        float h = length(samplePos) - LUMINA_PLANET_RADIUS;
        if (h < 0.0) return vec3(1.0e10); // Blocked by planet

        float dR = exp(-h / LUMINA_HR) * stepSize;
        float dM = exp(-h / LUMINA_HM) * stepSize;
        float dO = max(0.0, 1.0 - abs(h - LUMINA_HO_PEAK) / LUMINA_HO_WIDTH) * stepSize;

        depth += LUMINA_BETA_R * dR + LUMINA_BETA_M_EXT * dM + LUMINA_BETA_O_ABS * dO;
    }
    return depth;
}

// The narrow celestial disks stay analytic so a low-resolution sky cache cannot blur them.
vec3 luminaAtmosphereDisks(vec3 viewDir, vec3 sunDir, float sunIntensity,
    vec3 moonDir, float moonIntensity, float diskRadius) {
    vec3 rd = normalize(viewDir);
    vec3 ro = vec3(0.0, LUMINA_PLANET_RADIUS + 100.0, 0.0);
    bool hitsPlanet = rd.y < 0.0;
    vec3 skyRadiance = vec3(0.0);
    // Direct sun disk with solar limb darkening
    if (diskRadius > 0.0 && sunIntensity > 1.0e-5 && !hitsPlanet) {
        float r = diskRadius;
        float cosDisk = cos(r);
        float cosThetaSunActual = dot(rd, sunDir);
        if (cosThetaSunActual >= cosDisk) {
            // Solar limb darkening: I(theta) = I0 * (1 - u * (1 - sqrt(1 - sin^2/sin^2_max)))
            float sin2Dist = max(0.0, 1.0 - cosThetaSunActual * cosThetaSunActual);
            float sin2Max = max(1.0e-7, 1.0 - cosDisk * cosDisk);
            float mu = sqrt(max(0.0, 1.0 - sin2Dist / sin2Max));
            float limb = 1.0 - 0.6 * (1.0 - mu);

            // Direct solar transmittance through entire atmosphere
            vec3 sunTransmittance = exp(-luminaOpticalDepthToSun(ro, sunDir));
            skyRadiance += sunTransmittance * sunIntensity * (150.0 * limb);
        }
    }

    // Direct moon disk with soft lunar illumination
    if (diskRadius > 0.0 && moonIntensity > 1.0e-5 && !hitsPlanet) {
        float rMoon = diskRadius;
        float cosDiskMoon = cos(rMoon);
        float cosThetaMoonActual = dot(rd, moonDir);
        if (cosThetaMoonActual >= cosDiskMoon) {
            vec3 moonTransmittance = exp(-luminaOpticalDepthToSun(ro, moonDir));
            skyRadiance += moonTransmittance * moonIntensity * (20.0 * vec3(0.85, 0.92, 1.1));
        }
    }

    return skyRadiance;
}

vec3 luminaAtmosphereGroundTint(float elevation, vec3 skyRadiance) {
    // Smooth ground transition below horizon
    if (elevation < 0.0) {
        float t = clamp(-elevation / 0.6, 0.0, 1.0);
        float smoothT = t * t * (3.0 - 2.0 * t);
        vec3 groundTint = mix(vec3(1.0), LUMINA_GROUND_ALBEDO * 1.5, 0.5);
        vec3 groundTarget = skyRadiance * groundTint * 0.25;
        skyRadiance = mix(skyRadiance, groundTarget, smoothT);
    }

    return skyRadiance;
}

// ============================================================================
// Core Atmospheric Scattering Evaluator
// ============================================================================

/**
 * Evaluates spectral sky radiance along viewDir given celestial parameters.
 * Updated once per ray direction in O(1) time without extra scene rays.
 */
vec3 luminaEvaluateAtmosphere(
    vec3 viewDir,
    vec3 sunDir,
    float sunIntensity,
    vec3 moonDir,
    float moonIntensity,
    float diskRadius
) {
    vec3 rd = normalize(viewDir);
    vec3 ro = vec3(0.0, LUMINA_PLANET_RADIUS + 100.0, 0.0); // Ground observer (~100m above sea level)

    // For atmospheric scattering, smoothly clamp elevation at the horizon
    // to eliminate the artificial sharp horizon cutoff.
    float effY = max(rd.y, 0.0);
    vec2 horiz = rd.xz;
    float horizLen = length(horiz);
    vec3 scatRd = horizLen < 1.0e-5
        ? vec3(0.0, 1.0, 0.0)
        : normalize(vec3(rd.x, effY, rd.z));

    float t0, t1;
    if (!luminaIntersectAtmosphere(ro, scatRd, LUMINA_ATMOS_RADIUS, t0, t1) || t1 <= 0.0) {
        return vec3(0.0);
    }
    t0 = max(t0, 0.0);

    const int STEPS = 8;
    vec3 opticalDepth = vec3(0.0);
    vec3 skyRadiance = vec3(0.0);

    float cosThetaSun = dot(scatRd, sunDir);
    float cosThetaMoon = dot(scatRd, moonDir);
    float sunPhaseR = luminaRayleighPhase(cosThetaSun);
    float sunPhaseM = luminaMiePhase(cosThetaSun, LUMINA_MIE_G);
    float moonPhaseR = luminaRayleighPhase(cosThetaMoon);
    float moonPhaseM = luminaMiePhase(cosThetaMoon, LUMINA_MIE_G);

    float sunMultiScatFactor = (sunIntensity > 1.0e-5)
        ? (LUMINA_ISOTROPIC_PHASE * (LUMINA_MS_FACTOR + max(sunDir.y, 0.0) * 0.15))
        : 0.0;
    float moonMultiScatFactor = (moonIntensity > 1.0e-5)
        ? (LUMINA_ISOTROPIC_PHASE * (LUMINA_MS_FACTOR + max(moonDir.y, 0.0) * 0.15))
        : 0.0;

    for (int i = 0; i < STEPS; i++) {
        float start = float(i) * 0.125;
        float end = float(i + 1) * 0.125;
        float stepSize = (t1 - t0) * (end * end - start * start);
        vec3 p = ro + scatRd * (t0 + (t1 - t0) * start * start + 0.5 * stepSize);
        float h = length(p) - LUMINA_PLANET_RADIUS;
        if (h < 0.0) break;

        float dR = exp(-h / LUMINA_HR) * stepSize;
        float dM = exp(-h / LUMINA_HM) * stepSize;
        float dO = max(0.0, 1.0 - abs(h - LUMINA_HO_PEAK) / LUMINA_HO_WIDTH) * stepSize;

        vec3 scatCoeff = LUMINA_BETA_R * dR + LUMINA_BETA_M_SCAT * dM;
        vec3 stepExtinction = scatCoeff + (LUMINA_BETA_M_EXT - LUMINA_BETA_M_SCAT) * dM + LUMINA_BETA_O_ABS * dO;
        vec3 viewTransmittance = exp(-(opticalDepth + 0.5 * stepExtinction));
        opticalDepth += stepExtinction;

        // Sunlight in-scattering
        if (sunIntensity > 1.0e-5) {
            vec3 sunDepth = luminaOpticalDepthToSun(p, sunDir);
            vec3 sunAtten = exp(-sunDepth) * sunIntensity;
            vec3 singleScat = LUMINA_BETA_R * dR * sunPhaseR + LUMINA_BETA_M_SCAT * dM * sunPhaseM;
            vec3 multiScat = scatCoeff * sunMultiScatFactor;
            skyRadiance += (singleScat + multiScat) * viewTransmittance * sunAtten;
        }

        // Moonlight in-scattering (night atmosphere glow)
        if (moonIntensity > 1.0e-5) {
            vec3 moonDepth = luminaOpticalDepthToSun(p, moonDir);
            vec3 moonAtten = exp(-moonDepth) * (moonIntensity * vec3(0.75, 0.88, 1.15)); // Cool lunar tint
            vec3 singleScat = LUMINA_BETA_R * dR * moonPhaseR + LUMINA_BETA_M_SCAT * dM * moonPhaseM;
            vec3 multiScat = scatCoeff * moonMultiScatFactor;
            skyRadiance += (singleScat + multiScat) * viewTransmittance * moonAtten;
        }
    }

    skyRadiance += luminaAtmosphereDisks(rd, sunDir, sunIntensity, moonDir, moonIntensity, diskRadius);
    return luminaAtmosphereGroundTint(rd.y, skyRadiance);
}
 
#endif
