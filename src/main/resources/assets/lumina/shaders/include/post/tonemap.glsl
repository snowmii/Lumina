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

vec3 aces(vec3 c) {
    c = max(c, vec3(0.0));
    return clamp((c * (2.51 * c + 0.03)) / (c * (2.43 * c + 0.59) + 0.14), 0.0, 1.0);
}

vec3 uc2Curve(vec3 x) {
    return ((x * (0.22 * x + 0.03) + 0.002) / (x * (0.22 * x + 0.30) + 0.06)) - (0.01 / 0.30);
}

vec3 toneMap(vec3 c, int op) {
    c = max(c, vec3(0.0));
    if (op == TONEMAP_REINHARD) {
        c *= 1.3;
        vec3 tc = c / (1.0 + c);
        return clamp(mix(c / (1.0 + dot(c, vec3(0.2126, 0.7152, 0.0722))), tc, tc), 0.0, 1.0);
    }
    if (op == TONEMAP_REINHARD_MODIFIED) {
        c *= 1.3;
        float lum = dot(c, vec3(0.2126, 0.7152, 0.0722));
        return lum <= 1.0e-6 ? vec3(0.0) : clamp(c * ((1.0 + lum / 12.25) / (1.0 + lum)), 0.0, 1.0);
    }
    if (op == TONEMAP_HABLE_UC2) return clamp(uc2Curve(2.0 * c) / uc2Curve(vec3(5.1)), 0.0, 1.0);
    if (op == TONEMAP_HEJI_HABLE_ALU) {
        vec3 x = max(vec3(0.0), c * 1.5 - 0.004);
        return clamp(pow((x * (6.2 * x + 0.5)) / (x * (6.2 * x + 1.7) + 0.06), vec3(2.2)), 0.0, 1.0);
    }
    if (op == TONEMAP_KHRONOS_NEUTRAL) {
        float x = min(c.r, min(c.g, c.b));
        c -= x < 0.08 ? x - 6.25 * x * x : 0.04;
        float peak = max(c.r, max(c.g, c.b));
        if (peak < 0.76) return max(c, vec3(0.0));
        float np = 1.0 - (0.24 * 0.24) / (peak + 0.24 - 0.76);
        return clamp(mix(c * (np / peak), vec3(np), 1.0 - 1.0 / (0.15 * (peak - np) + 1.0)), 0.0, 1.0);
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
        vec3 x = (clamp(log2(max(AGX_IN * (c * (1.0 / 0.18)), vec3(1.0e-5))), -10.0, 6.5) + 10.0) * (1.0 / 16.5);
        x = clamp((((((15.5 * x - 40.14) * x + 31.96) * x - 6.868) * x + 0.4298) * x + 0.1191) * x - 0.00232, 0.0, 1.0);
        return pow(clamp(AGX_OUT * x, 0.0, 1.0), vec3(2.2));
    }
    return op == TONEMAP_LINEAR ? clamp(c, 0.0, 1.0) : aces(c);
}

vec3 displayColor(vec3 radiance, float exposure, int op, ivec2 pixel) {
    vec3 color = op == TONEMAP_ACES
        ? aces(compressHighlights(radiance, exposure))
        : (any(isnan(radiance)) || any(isinf(radiance)) ? vec3(0.0) : toneMap(max(radiance, vec3(0.0)) * (exposure > 0.0 ? exposure : 1.0), op));
    color = max(color, vec3(0.0));
    vec3 srgb = mix(1.055 * pow(color, vec3(1.0 / 2.4)) - 0.055, color * 12.92, lessThanEqual(color, vec3(0.0031308)));
    float dither = fract(52.9829189 * fract(dot(vec2(pixel), vec2(0.06711056, 0.00583715))));
    return clamp(srgb + (dither - 0.5) / 255.0, 0.0, 1.0);
}
