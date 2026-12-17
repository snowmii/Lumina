const int TONEMAP_ACES = 0;
const int TONEMAP_REINHARD = 1;
const int TONEMAP_REINHARD_MODIFIED = 2;
const int TONEMAP_HABLE_UC2 = 3;
const int TONEMAP_HEJI_HABLE_ALU = 4;
const int TONEMAP_KHRONOS_NEUTRAL = 5;
const int TONEMAP_AGX = 6;
const int TONEMAP_LINEAR = 7;

vec3 compressHighlights(vec3 radiance, float exposure) {
    if (any(isnan(radiance)) || any(isinf(radiance))) return vec3(0.0);
    vec3 color = max(radiance, vec3(0.0)) * max(exposure, 1.0e-4);
    float lum = dot(color, vec3(0.2126, 0.7152, 0.0722));
    return lum <= 0.3 ? color : color * ((0.3 + 0.15 * log(1.0 + (lum - 0.3) / 0.15)) / lum);
}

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

vec3 acesSdr(vec3 c) {
    c = max(c, vec3(0.0));
    return clamp((c * (2.51 * c + 0.03)) / (c * (2.43 * c + 0.59) + 0.14), 0.0, 1.0);
}

vec3 acesHdr(vec3 c, float r) {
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
    vec3 mapped = filmicHdr(v, acesSdr(v), -1.905622, 1.126336, r);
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
        return clamp(mix(c / (1.0 + dot(c, vec3(0.2126, 0.7152, 0.0722)) / r), tc, tc / r), 0.0, r);
    }
    if (op == TONEMAP_REINHARD_MODIFIED) {
        c *= 1.3;
        float lum = dot(c, vec3(0.2126, 0.7152, 0.0722));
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
        float startCompression = 0.8 * r - 0.04;
        float peak = max(c.r, max(c.g, c.b));
        if (peak < startCompression) return max(c, vec3(0.0));
        float d = r - startCompression;
        float np = r - (d * d) / (peak + d - startCompression);
        return clamp(mix(c * (np / peak), vec3(np), 1.0 - 1.0 / (0.15 * (peak - np) / r + 1.0)), 0.0, r);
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
    return r <= 1.0001 ? acesSdr(c) : acesHdr(c, r);
}

vec3 displayColor(vec3 radiance, float exposure, int op, ivec2 pixel, float headroom) {
    float r = max(headroom, 1.0);
    vec3 color;
    if (op == TONEMAP_ACES && r <= 1.0001) {
        color = acesSdr(compressHighlights(radiance, exposure));
    } else if (any(isnan(radiance)) || any(isinf(radiance))) {
        color = vec3(0.0);
    } else {
        color = toneMap(max(radiance, vec3(0.0)) * (exposure > 0.0 ? exposure : 1.0), op, r);
    }
    color = max(color, vec3(0.0));
    vec3 srgb = mix(1.055 * pow(color, vec3(1.0 / 2.4)) - 0.055, color * 12.92, lessThanEqual(color, vec3(0.0031308)));
    if (r > 1.0001) return max(srgb, vec3(0.0));
    float dither = fract(52.9829189 * fract(dot(vec2(pixel), vec2(0.06711056, 0.00583715))));
    return clamp(srgb + (dither - 0.5) / 255.0, 0.0, 1.0);
}
