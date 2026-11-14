#ifndef LUMINA_SCENE_RADIANCE_GLSL
#define LUMINA_SCENE_RADIANCE_GLSL

vec3 luminaInverseAces(vec3 y) {
    vec3 clampedY = clamp(y, vec3(0.0), vec3(1.0));
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;

    vec3 bMinusDy = vec3(b) - d * clampedY;
    vec3 discr = bMinusDy * bMinusDy + 4.0 * (vec3(a) - c * clampedY) * (e * clampedY);
    vec3 denom = bMinusDy + sqrt(max(discr, vec3(0.0)));
    vec3 x = (2.0 * e * clampedY) / max(denom, vec3(1.0e-7));
    return mix(vec3(0.0), x, greaterThan(y, vec3(0.0)));
}

#ifndef LUMINA_SRGB_TO_LINEAR_DEFINED
#define LUMINA_SRGB_TO_LINEAR_DEFINED
vec3 luminaSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}
#endif

vec3 luminaInverseReinhard(vec3 y) {
    vec3 clampedY = clamp(y, vec3(0.0), vec3(0.999));
    return (clampedY / max(vec3(1.0) - clampedY, vec3(0.001))) / 1.3;
}

vec3 luminaInverseReinhardModified(vec3 y) {
    vec3 clampedY = clamp(y, vec3(0.0), vec3(0.999));
    const float w = 3.5;
    const float invW2 = 1.0 / (w * w);
    vec3 b = vec3(1.0) - clampedY;
    vec3 discr = b * b + 4.0 * invW2 * clampedY;
    vec3 scaledX = (-b + sqrt(max(discr, vec3(0.0)))) / (2.0 * invW2);
    return scaledX / 1.3;
}

vec3 luminaInverseKhronosPbrNeutral(vec3 y) {
    vec3 clampedY = clamp(y, vec3(0.0), vec3(0.999));
    const float startCompression = 0.76;
    const float d = 0.24;
    vec3 compressedX = (d * d) / max(vec3(1.0) - clampedY, vec3(1.0e-5)) - d + startCompression;
    vec3 x = mix(clampedY, compressedX, greaterThanEqual(clampedY, vec3(startCompression)));
    return mix(x + 0.04, sqrt(x) / 2.5, lessThan(x, vec3(0.04)));
}

vec3 luminaInverseHableUc2(vec3 y) {
    const float A = 0.22;
    const float B = 0.30;
    const float C = 0.10;
    const float D = 0.20;
    const float E = 0.01;
    const float F = 0.30;
    const float w = 5.1;
    float whiteCurve = ((w * (A * w + C * B) + D * E) / (w * (A * w + B) + D * F)) - (E / F);
    vec3 t = clamp(y, vec3(0.0), vec3(0.999)) * whiteCurve + E / F;
    vec3 qa = A * (t - 1.0);
    vec3 qb = B * (t - C);
    vec3 qc = D * (F * t - E);
    vec3 discr = max(qb * qb - 4.0 * qa * qc, vec3(0.0));
    vec3 x = (2.0 * qc) / max(sqrt(discr) - qb, vec3(1.0e-7));
    return max(x, vec3(0.0)) / 2.0;
}

vec3 luminaInverseHejiHableAlu(vec3 y) {
    vec3 s = pow(clamp(y, vec3(0.0), vec3(0.999)), vec3(1.0 / 2.2));
    vec3 qa = 6.2 * (s - 1.0);
    vec3 qb = 1.7 * s - 0.5;
    vec3 qc = 0.06 * s;
    vec3 discr = max(qb * qb - 4.0 * qa * qc, vec3(0.0));
    vec3 x = (2.0 * qc) / max(sqrt(discr) - qb, vec3(1.0e-7));
    return (max(x, vec3(0.0)) + 0.004) / 1.5 * vec3(greaterThan(y, vec3(0.0)));
}

vec3 luminaInverseAgX(vec3 y) {
    const mat3 agxInput = mat3(
        0.842479062253094, 0.0423282422610123, 0.0423756549057051,
        0.0784335996993431, 0.8784686364945728, 0.0784336121205283,
        0.0792237451477642, 0.0791661274605434, 0.8791429734169974
    );
    const mat3 agxOutput = mat3(
        1.1968790242583057, -0.05289685175753, -0.0529716355084725,
        -0.0980208811401368, 1.15190312990417, -0.0980434501171241,
        -0.0990297440797205, -0.09896117685894, 1.1510736726418468
    );
    vec3 target = clamp(inverse(agxOutput) * pow(clamp(y, vec3(0.0), vec3(1.0)), vec3(1.0 / 2.2)), vec3(0.0), vec3(0.999));
    vec3 lo = vec3(0.0);
    vec3 hi = vec3(1.0);
    for (int i = 0; i < 16; i++) {
        vec3 v = 0.5 * (lo + hi);
        vec3 v2 = v * v;
        vec3 v4 = v2 * v2;
        vec3 f = 15.5 * v4 * v2 - 40.14 * v4 * v + 31.96 * v4 - 6.868 * v2 * v + 0.4298 * v2 + 0.1191 * v - 0.00232;
        bvec3 below = lessThan(f, target);
        lo = mix(lo, v, below);
        hi = mix(v, hi, below);
    }
    vec3 agx = exp2(0.5 * (lo + hi) * 16.5 - 10.0);
    return max(inverse(agxInput) * agx, vec3(0.0)) * 0.18 * vec3(greaterThan(y, vec3(0.0)));
}

vec3 luminaInverseLinear(vec3 y) {
    return clamp(y, vec3(0.0), vec3(1.0));
}

vec3 luminaInverseTonemap(vec3 linearColor, int op) {
    switch (op) {
        case 1:
            return luminaInverseReinhard(linearColor);
        case 2:
            return luminaInverseReinhardModified(linearColor);
        case 3:
            return luminaInverseHableUc2(linearColor);
        case 4:
            return luminaInverseHejiHableAlu(linearColor);
        case 5:
            return luminaInverseKhronosPbrNeutral(linearColor);
        case 6:
            return luminaInverseAgX(linearColor);
        case 7:
            return luminaInverseLinear(linearColor);
        case 0:
        default:
            return luminaInverseAces(linearColor);
    }
}

vec3 luminaSceneRadiance(vec3 srgb, int op) {
    vec3 clampedSrgb = clamp(srgb, vec3(0.0), vec3(1.0));
    vec3 linearColor = luminaSrgbToLinear(clampedSrgb);
    return luminaInverseTonemap(linearColor, op);
}

vec3 luminaSceneRadiance(vec3 srgb) {
    return luminaSceneRadiance(srgb, 0);
}

#endif
