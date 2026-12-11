#ifndef LUMINA_LIGHT_ATMOSPHERE_GLSL
#define LUMINA_LIGHT_ATMOSPHERE_GLSL

#include "light/sky.glsl"

const float PLANET_RADIUS = 6371000.0;
const float ATMOS_RADIUS = 6471000.0;
const float HR = 8000.0;
const float HM = 1200.0;
const float HO_PEAK = 25000.0;
const float HO_WIDTH = 15000.0;

const vec3 BETA_R = vec3(5.802e-6, 13.558e-6, 33.100e-6);
const vec3 BETA_M_SCAT = vec3(3.996e-6);
const vec3 BETA_M_EXT = vec3(4.440e-6);
const vec3 BETA_O_ABS = vec3(0.650e-6, 1.881e-6, 0.085e-6);
const float MIE_G = 0.76;

const float ISOTROPIC_PHASE = 1.0 / (4.0 * PI);
const float MS_FACTOR = 0.65;

vec3 toAtmosphereDir(vec3 dir) {
    float lenXZ = length(dir.xz);
    if (lenXZ < 1.0e-6) {
        return dir.y >= 0.0 ? vec3(0.0, 1.0, 0.0) : vec3(0.0, -1.0, 0.0);
    }
    float elevation = asin(clamp(dir.y, -1.0, 1.0));
    const float HALF_PI = 0.5 * PI;
    float effElevation = (elevation >= HORIZON_OFFSET)
    ? (HALF_PI / (HALF_PI - HORIZON_OFFSET)) * (elevation - HORIZON_OFFSET)
    : (HALF_PI / (HALF_PI + HORIZON_OFFSET)) * (elevation - HORIZON_OFFSET);
    float cosEff = cos(effElevation);
    float sinEff = sin(effElevation);
    return vec3(dir.x * (cosEff / lenXZ), sinEff, dir.z * (cosEff / lenXZ));
}

float rayleighPhase(float cosTheta) {
    return (3.0 / (16.0 * PI)) * (1.0 + cosTheta * cosTheta);
}

float cornetteShanksPhase(float cosTheta, float g) {
    float g2 = g * g;
    float denom = 1.0 + g2 - 2.0 * g * cosTheta;
    return (3.0 / (8.0 * PI)) * ((1.0 - g2) * (1.0 + cosTheta * cosTheta))
    / max((2.0 + g2) * denom * sqrt(max(denom, 1.0e-5)), 1.0e-6);
}

bool intersectAtmosphere(vec3 ro, vec3 rd, float rad, out float t0, out float t1) {
    float b = dot(ro, rd);
    float c = dot(ro, ro) - rad * rad;
    float d = b * b - c;
    if (d < 0.0) return false;
    float s = sqrt(d);
    t0 = -b - s;
    t1 = -b + s;
    return true;
}

float densityIntegral(float altitude, float verticalCosine, float distance, float scaleHeight) {
    float x = 0.5 * distance * verticalCosine / scaleHeight;
    float correction = abs(x) < 0.001 ? 1.0 + x * x / 6.0 : sinh(x) / x;
    return exp(-altitude / scaleHeight) * distance * correction;
}

vec3 opticalDepthToSun(vec3 p, vec3 sunDir) {
    float t0, t1;
    if (intersectAtmosphere(p, sunDir, PLANET_RADIUS, t0, t1) && t1 > 0.0 && t0 > 0.0) {
        return vec3(1.0e10);
    }
    if (!intersectAtmosphere(p, sunDir, ATMOS_RADIUS, t0, t1) || t1 <= 0.0) {
        return vec3(0.0);
    }
    const float stepWeights[4] = float[4](0.0625, 0.1875, 0.3125, 0.4375);
    const float startSquares[4] = float[4](0.0, 0.0625, 0.25, 0.5625);
    vec3 depth = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        float stepSize = t1 * stepWeights[i];
        vec3 samplePos = p + sunDir * (t1 * startSquares[i] + 0.5 * stepSize);
        float h = length(samplePos) - PLANET_RADIUS;
        if (h < 0.0) return vec3(1.0e10);

        float verticalCosine = dot(normalize(samplePos), sunDir);
        float dR = densityIntegral(h, verticalCosine, stepSize, HR);
        float dM = densityIntegral(h, verticalCosine, stepSize, HM);
        float dO = max(0.0, 1.0 - abs(h - HO_PEAK) / HO_WIDTH) * stepSize;

        depth += BETA_R * dR + BETA_M_EXT * dM + BETA_O_ABS * dO;
    }
    return depth;
}

vec3 celestialTransmittance(vec3 dir) {
    vec3 ro = vec3(0.0, PLANET_RADIUS + 100.0, 0.0);
    vec3 atDir = toAtmosphereDir(normalize(dir));
    vec3 safeDir = atDir.y >= 0.0 ? atDir
    : (length(atDir.xz) > 1.0e-6 ? normalize(vec3(atDir.x, 0.0, atDir.z)) : vec3(1.0, 0.0, 0.0));
    return exp(-opticalDepthToSun(ro, safeDir));
}

vec3 atmosphereScatteringRaw(
    vec3 atRd,
    vec3 atSun,
    float sunIntensity,
    vec3 atMoon,
    float moonIntensity,
    float cosThetaSun,
    float cosThetaMoon
) {
    vec3 ro = vec3(0.0, PLANET_RADIUS + 100.0, 0.0);

    float effY = max(atRd.y, 0.0);
    vec2 horiz = atRd.xz;
    float horizLen = length(horiz);
    vec3 scatRd = horizLen < 1.0e-5
    ? vec3(0.0, 1.0, 0.0)
    : normalize(vec3(atRd.x, effY, atRd.z));

    float t0, t1;
    if (!intersectAtmosphere(ro, scatRd, ATMOS_RADIUS, t0, t1) || t1 <= 0.0) {
        return vec3(0.0);
    }
    t0 = max(t0, 0.0);

    const int STEPS = 8;
    vec3 opticalDepth = vec3(0.0);
    vec3 skyRadiance = vec3(0.0);

    float sunPhaseR = rayleighPhase(cosThetaSun);
    float sunPhaseM = cornetteShanksPhase(cosThetaSun, MIE_G);
    float moonPhaseR = rayleighPhase(cosThetaMoon);
    float moonPhaseM = cornetteShanksPhase(cosThetaMoon, MIE_G);

    float sunMultiScatFactor = (sunIntensity > 1.0e-5)
    ? (ISOTROPIC_PHASE * (MS_FACTOR + max(atSun.y, 0.0) * 0.15))
    : 0.0;
    float moonMultiScatFactor = (moonIntensity > 1.0e-5)
    ? (ISOTROPIC_PHASE * (MS_FACTOR + max(atMoon.y, 0.0) * 0.15))
    : 0.0;

    for (int i = 0; i < STEPS; i++) {
        float start = float(i) * 0.125;
        float end = float(i + 1) * 0.125;
        float stepSize = (t1 - t0) * (end * end - start * start);
        vec3 p = ro + scatRd * (t0 + (t1 - t0) * start * start + 0.5 * stepSize);
        float h = length(p) - PLANET_RADIUS;
        if (h < 0.0) break;

        float verticalCosine = dot(normalize(p), scatRd);
        float dR = densityIntegral(h, verticalCosine, stepSize, HR);
        float dM = densityIntegral(h, verticalCosine, stepSize, HM);
        float dO = max(0.0, 1.0 - abs(h - HO_PEAK) / HO_WIDTH) * stepSize;

        vec3 scatCoeff = BETA_R * dR + BETA_M_SCAT * dM;
        vec3 stepExtinction = scatCoeff + (BETA_M_EXT - BETA_M_SCAT) * dM + BETA_O_ABS * dO;
        vec3 viewTransmittance = exp(-(opticalDepth + 0.5 * stepExtinction));
        opticalDepth += stepExtinction;

        if (sunIntensity > 1.0e-5) {
            vec3 sunDepth = opticalDepthToSun(p, atSun);
            vec3 sunAtten = exp(-sunDepth) * sunIntensity;
            vec3 singleScat = BETA_R * dR * sunPhaseR + BETA_M_SCAT * dM * sunPhaseM;
            vec3 multiScat = scatCoeff * sunMultiScatFactor;
            skyRadiance += (singleScat + multiScat) * viewTransmittance * sunAtten;
        }

        if (moonIntensity > 1.0e-5) {
            vec3 moonDepth = opticalDepthToSun(p, atMoon);
            vec3 moonAtten = exp(-moonDepth) * (moonIntensity * vec3(0.75, 0.88, 1.15));
            vec3 singleScat = BETA_R * dR * moonPhaseR + BETA_M_SCAT * dM * moonPhaseM;
            vec3 multiScat = scatCoeff * moonMultiScatFactor;
            skyRadiance += (singleScat + multiScat) * viewTransmittance * moonAtten;
        }
    }
    return skyRadiance;
}

vec3 atmosphereScattering(
    vec3 rd,
    vec3 sunDir,
    float sunIntensity,
    vec3 moonDir,
    float moonIntensity
) {
    vec3 nRd = normalize(rd);
    float horizontal = length(nRd.xz);
    if (horizontal < 1.0e-5) nRd = nRd.y >= 0.0 ? nRd : vec3(0.0, 1.0, 0.0);
    else if (nRd.y < sin(HORIZON_OFFSET))
    nRd = vec3(nRd.xz * (cos(HORIZON_OFFSET) / horizontal), sin(HORIZON_OFFSET)).xzy;
    vec3 nSun = normalize(sunDir);
    vec3 nMoon = normalize(moonDir);
    return atmosphereScatteringRaw(toAtmosphereDir(nRd), toAtmosphereDir(nSun), sunIntensity,
                                         toAtmosphereDir(nMoon), moonIntensity, dot(nRd, nSun), dot(nRd, nMoon));
}

#endif
