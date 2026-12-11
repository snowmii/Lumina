#ifndef LUMINA_LIGHT_ATMOSPHERE_GLSL
#define LUMINA_LIGHT_ATMOSPHERE_GLSL

#include "light/sky.glsl"

const float PLANET_RADIUS = 6371000.0, ATMOS_RADIUS = 6471000.0, MIE_G = 0.76, MS_FACTOR = 0.65;
const vec3 BETA_R = vec3(5.802e-6, 13.558e-6, 33.100e-6), BETA_M_SCAT = vec3(3.996e-6);
const vec3 BETA_M_EXT = vec3(4.440e-6), BETA_O_ABS = vec3(0.650e-6, 1.881e-6, 0.085e-6);

vec3 toAtmosphereDir(vec3 d) {
    float lenXZ = length(d.xz);
    if (lenXZ < 1.0e-6) return vec3(0.0, d.y >= 0.0 ? 1.0 : -1.0, 0.0);
    float elev = asin(clamp(d.y, -1.0, 1.0)), halfPi = 0.5 * PI;
    float eff = (halfPi / (halfPi + (elev >= HORIZON_OFFSET ? -HORIZON_OFFSET : HORIZON_OFFSET))) * (elev - HORIZON_OFFSET);
    return vec3(d.x * (cos(eff) / lenXZ), sin(eff), d.z * (cos(eff) / lenXZ));
}

bool intersectAtmosphere(vec3 ro, vec3 rd, float rad, out float t0, out float t1) {
    float b = dot(ro, rd), d = b * b - (dot(ro, ro) - rad * rad);
    if (d < 0.0) return false;
    float s = sqrt(d); t0 = -b - s; t1 = -b + s;
    return true;
}

vec3 stepDensities(vec3 p, vec3 dir, float h, float ds) {
    float vCos = dot(normalize(p), dir);
    vec2 x = 0.5 * ds * vCos / vec2(8000.0, 1200.0);
    vec2 corr = mix(sinh(x) / mix(vec2(1.0), x, greaterThanEqual(abs(x), vec2(0.001))), 1.0 + x * x / 6.0, lessThan(abs(x), vec2(0.001)));
    return vec3(exp(-h / vec2(8000.0, 1200.0)) * ds * corr, max(0.0, 1.0 - abs(h - 25000.0) / 15000.0) * ds);
}

vec3 opticalDepthToSun(vec3 p, vec3 sunDir) {
    float t0, t1;
    if (intersectAtmosphere(p, sunDir, PLANET_RADIUS, t0, t1) && t1 > 0.0 && t0 > 0.0) return vec3(1.0e10);
    if (!intersectAtmosphere(p, sunDir, ATMOS_RADIUS, t0, t1) || t1 <= 0.0) return vec3(0.0);
    const float w[4] = float[4](0.0625, 0.1875, 0.3125, 0.4375), s2[4] = float[4](0.0, 0.0625, 0.25, 0.5625);
    vec3 depth = vec3(0.0);
    for (int i = 0; i < 4; ++i) {
        float ds = t1 * w[i];
        vec3 sp = p + sunDir * (t1 * s2[i] + 0.5 * ds);
        float h = length(sp) - PLANET_RADIUS;
        if (h < 0.0) return vec3(1.0e10);
        vec3 d = stepDensities(sp, sunDir, h, ds);
        depth += BETA_R * d.x + BETA_M_EXT * d.y + BETA_O_ABS * d.z;
    }
    return depth;
}

vec3 celestialTransmittance(vec3 dir) {
    vec3 atDir = toAtmosphereDir(normalize(dir));
    vec3 safeDir = atDir.y >= 0.0 ? atDir : (length(atDir.xz) > 1.0e-6 ? normalize(vec3(atDir.x, 0.0, atDir.z)) : vec3(1.0, 0.0, 0.0));
    return exp(-opticalDepthToSun(vec3(0.0, PLANET_RADIUS + 100.0, 0.0), safeDir));
}

vec3 atmosphereScattering(vec3 rd, vec3 sunDir, float sunInt, vec3 moonDir, float moonInt) {
    vec3 nRd = normalize(rd);
    float horiz = length(nRd.xz);
    if (horiz < 1.0e-5) nRd = nRd.y >= 0.0 ? nRd : vec3(0.0, 1.0, 0.0);
    else if (nRd.y < sin(HORIZON_OFFSET)) nRd = vec3(nRd.xz * (cos(HORIZON_OFFSET) / horiz), sin(HORIZON_OFFSET)).xzy;
    vec3 atRd = toAtmosphereDir(nRd), ro = vec3(0.0, PLANET_RADIUS + 100.0, 0.0);
    vec3 scatRd = length(atRd.xz) < 1.0e-5 ? vec3(0.0, 1.0, 0.0) : normalize(vec3(atRd.x, max(atRd.y, 0.0), atRd.z));
    float t0, t1;
    if (!intersectAtmosphere(ro, scatRd, ATMOS_RADIUS, t0, t1) || t1 <= 0.0) return vec3(0.0);
    t0 = max(t0, 0.0);

    vec3 nB[2] = vec3[2](normalize(sunDir), normalize(moonDir));
    vec3 atB[2] = vec3[2](toAtmosphereDir(nB[0]), toAtmosphereDir(nB[1]));
    vec3 bCol[2] = vec3[2](vec3(sunInt), moonInt * vec3(0.75, 0.88, 1.15));
    float bInt[2] = float[2](sunInt, moonInt), pR[2], pM[2], msF[2];
    for (int k = 0; k < 2; ++k) {
        float c = dot(nRd, nB[k]), g2 = MIE_G * MIE_G, den = 1.0 + g2 - 2.0 * MIE_G * c;
        pR[k] = (3.0 / (16.0 * PI)) * (1.0 + c * c);
        pM[k] = (3.0 / (8.0 * PI)) * ((1.0 - g2) * (1.0 + c * c)) / max((2.0 + g2) * den * sqrt(max(den, 1.0e-5)), 1.0e-6);
        msF[k] = (1.0 / (4.0 * PI)) * (MS_FACTOR + max(atB[k].y, 0.0) * 0.15);
    }

    vec3 od = vec3(0.0), rad = vec3(0.0);
    for (int i = 0; i < 8; ++i) {
        float s0 = float(i) * 0.125, s1 = float(i + 1) * 0.125, ds = (t1 - t0) * (s1 * s1 - s0 * s0);
        vec3 p = ro + scatRd * (t0 + (t1 - t0) * s0 * s0 + 0.5 * ds);
        float h = length(p) - PLANET_RADIUS;
        if (h < 0.0) break;
        vec3 d = stepDensities(p, scatRd, h, ds), scat = BETA_R * d.x + BETA_M_SCAT * d.y;
        vec3 ext = scat + (BETA_M_EXT - BETA_M_SCAT) * d.y + BETA_O_ABS * d.z, vt = exp(-(od + 0.5 * ext));
        od += ext;
        for (int k = 0; k < 2; ++k) {
            if (bInt[k] > 1.0e-5) {
                rad += (BETA_R * (d.x * pR[k]) + BETA_M_SCAT * (d.y * pM[k]) + scat * msF[k]) * vt * (exp(-opticalDepthToSun(p, atB[k])) * bCol[k]);
            }
        }
    }
    return rad;
}

#endif
