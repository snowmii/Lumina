#include "core/math.glsl"

const int TONEMAP_ACES = 0;
const int TONEMAP_REINHARD = 1;
const int TONEMAP_REINHARD_MODIFIED = 2;
const int TONEMAP_HABLE_UC2 = 3;
const int TONEMAP_HEJI_HABLE_ALU = 4;
const int TONEMAP_KHRONOS_NEUTRAL = 5;
const int TONEMAP_AGX = 6;
const int TONEMAP_LINEAR = 7;

const float NEUTRAL_COMPRESSION_START = 0.8;
const float NEUTRAL_DESATURATION = 0.15;

vec3 log2Shoulder(vec3 u, float dy, float dx, float slope) {
    float ux = dy / slope;
    float span = max(dx, 2.01 * ux);
    float a = span - 2.0 * ux;
    vec3 uc = clamp(u, vec3(0.0), vec3(span));
    vec3 s = (-ux + sqrt(max(ux * ux + a * uc, vec3(0.0)))) / a;
    return (2.0 * s * (1.0 - s) + s * s) * dy;
}

vec3 filmicHdr(vec3 c, vec3 toe, float log2MidY, float slope, float r) {
    float log2R = log2(r);
    vec3 ev = log2(max(c * (1.0 / 0.18), vec3(1.0)));
    vec3 shoulder = exp2(log2MidY + log2Shoulder(ev, log2R - log2MidY, 6.5 + 1.5 * log2R, slope));
    return mix(toe, shoulder, greaterThan(c, vec3(0.18)));
}

vec3 acesToe(vec3 v) {
    return clamp((v * (2.51 * v + 0.03)) / (v * (2.43 * v + 0.59) + 0.14), 0.0, 1.0);
}

vec3 aces(vec3 c, float r) {
    const mat3 ACES_IN = mat3(
        0.59719, 0.07600, 0.02840,
        0.35458, 0.90834, 0.13383,
        0.04823, 0.01566, 0.83777
    );
    const mat3 ACES_OUT = mat3(
         1.60475, -0.10208, -0.00327,
        -0.53108,  1.10813, -0.07276,
        -0.07367, -0.00605,  1.07602
    );
    vec3 v = max(ACES_IN * c, vec3(0.0));
    vec3 mapped = filmicHdr(v, acesToe(v), -1.905622, 1.126336, r);
    return clamp(ACES_OUT * mapped, 0.0, r);
}

vec3 uc2Curve(vec3 x) {
    return ((x * (0.22 * x + 0.03) + 0.002) / (x * (0.22 * x + 0.30) + 0.06)) - (0.01 / 0.30);
}

vec3 uc2Sdr(vec3 c) {
    return clamp(uc2Curve(2.0 * c) * (1.0 / uc2Curve(vec3(5.1))), 0.0, 1.0);
}

vec3 hejlSdr(vec3 c) {
    vec3 x = max(vec3(0.0), c * 1.5 - 0.004);
    return clamp(pow((x * (6.2 * x + 0.5)) / (x * (6.2 * x + 1.7) + 0.06), vec3(2.2)), 0.0, 1.0);
}

vec3 agxPoly6(vec3 x) {
    return clamp((((((15.5 * x - 40.14) * x + 31.96) * x - 6.868) * x + 0.4298) * x + 0.1191) * x - 0.00232, 0.0, 1.0);
}

vec3 toneMap(vec3 c, int op, float r) {
    c = max(c, vec3(0.0));
    if (op == TONEMAP_REINHARD) {
        c *= 1.3;
        vec3 tc = c / (1.0 + c / r);
        return clamp(mix(c / (1.0 + luminance(c) / r), tc, tc / r), 0.0, r);
    }
    if (op == TONEMAP_REINHARD_MODIFIED) {
        c *= 1.3;
        float lum = luminance(c);
        return lum <= 1.0e-6 ? vec3(0.0) : clamp(c * ((1.0 + lum / (12.25 * r)) / (1.0 + lum / r)), 0.0, r);
    }
    if (op == TONEMAP_HABLE_UC2) {
        vec3 toe = uc2Sdr(c);
        return r <= 1.0001 ? toe : clamp(filmicHdr(c, toe, -2.122767, 0.953109, r), 0.0, r);
    }
    if (op == TONEMAP_HEJI_HABLE_ALU) {
        vec3 toe = hejlSdr(c);
        return r <= 1.0001 ? toe : clamp(filmicHdr(c, toe, -1.615043, 0.824344, r), 0.0, r);
    }
    if (op == TONEMAP_KHRONOS_NEUTRAL) {
        float x = min(c.r, min(c.g, c.b));
        c -= x < 0.08 ? x - 6.25 * x * x : 0.04;
        float startCompression = NEUTRAL_COMPRESSION_START * r - 0.04;
        float peak = max(c.r, max(c.g, c.b));
        if (peak < startCompression) return max(c, vec3(0.0));
        float d = r - startCompression;
        float np = r - (d * d) / (peak + d - startCompression);
        return clamp(mix(c * (np / peak), vec3(np), 1.0 - 1.0 / (NEUTRAL_DESATURATION * (peak - np) / r + 1.0)), 0.0, r);
    }
    if (op == TONEMAP_AGX) {
        const mat3 AGX_IN = mat3(
            0.842479062253094,  0.0423282422610123, 0.0423756549057051,
            0.0784335996993431, 0.8784686364945728, 0.0784336121205283,
            0.0792237451477642, 0.0791661274605434, 0.8791429734169974
        );
        const mat3 AGX_OUT = mat3(
             1.1968790242583057, -0.05289685175753,   -0.0529716355084725,
            -0.0980208811401368,  1.15190312990417,   -0.0980434501171241,
            -0.0990297440797205, -0.09896117685894,    1.1510736726418468
        );
        vec3 ev = log2(max(AGX_IN * (c * (1.0 / 0.18)), vec3(1.0e-5)));
        if (r <= 1.0001) {
            vec3 x = agxPoly6((clamp(ev, -10.0, 6.5) + 10.0) * (1.0 / 16.5));
            return pow(clamp(AGX_OUT * x, 0.0, 1.0), vec3(2.2));
        }
        const float LOG2_MID_Y = -2.220822;
        const float MID_LOG2_SLOPE = 0.796678;
        float log2R = log2(r);
        vec3 low = agxPoly6((clamp(ev, -10.0, 0.0) + 10.0) * (1.0 / 16.5));
        vec3 highLin = exp2(LOG2_MID_Y + log2Shoulder(max(ev, vec3(0.0)), log2R - LOG2_MID_Y, 6.5 + 1.5 * log2R, MID_LOG2_SLOPE));
        vec3 high = pow(highLin, vec3(1.0 / 2.2));
        vec3 x = mix(low, high, greaterThan(ev, vec3(0.0)));
        float maxGamma = pow(r, 1.0 / 2.2);
        return pow(clamp(AGX_OUT * x, 0.0, maxGamma), vec3(2.2));
    }
    if (op == TONEMAP_LINEAR) return clamp(c, 0.0, r);
    return aces(c, r);
}

vec3 toneMapLinear(vec3 radiance, float exposure, int op, float headroom) {
    if (any(isnan(radiance)) || any(isinf(radiance))) return vec3(0.0);
    float r = max(headroom, 1.0);
    vec3 exposed = max(radiance, vec3(0.0)) * (exposure > 0.0 ? exposure : 1.0);
    return max(toneMap(exposed, op, r), vec3(0.0));
}

vec3 encodeSrgb(vec3 c) {
    vec3 a = clamp(c, 0.0, 1.0);
    return mix(1.055 * pow(a, vec3(1.0 / 2.4)) - 0.055, a * 12.92, lessThanEqual(a, vec3(0.0031308)));
}

/** Interleaved gradient noise. */
float ditherNoise(ivec2 pixel) {
    return fract(52.9829189 * fract(dot(vec2(pixel), vec2(0.06711056, 0.00583715))));
}

vec3 displayColorSdr(vec3 radiance, float exposure, int op, ivec2 pixel) {
    vec3 color = toneMapLinear(radiance, exposure, op, 1.0);
    return clamp(encodeSrgb(color) + (ditherNoise(pixel) - 0.5) / 255.0, 0.0, 1.0);
}
