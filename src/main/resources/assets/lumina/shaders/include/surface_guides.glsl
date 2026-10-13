#ifndef LUMINA_SURFACE_GUIDES_GLSL
#define LUMINA_SURFACE_GUIDES_GLSL

float luminaClampRoughness(float linearRoughness) {
    // Match the canonical 8-bit alpha precision without broadening glossy materials to 0.045.
    return clamp(linearRoughness, 1.0 / 255.0, 1.0);
}

// EnvBRDF directional specular albedo polynomial approximation (Ray Tracing Gems, Chapter 32 / Karis)
vec3 luminaEnvBRDFApprox(vec3 specularF0, float alpha, float nDotV) {
    nDotV = clamp(abs(nDotV), 0.0, 1.0);
    alpha = clamp(alpha, 0.0, 1.0);
    vec4 X = vec4(1.0, nDotV, nDotV * nDotV, nDotV * nDotV * nDotV);
    vec4 Y = vec4(1.0, alpha, alpha * alpha, alpha * alpha * alpha);

    float m1_x = 0.99044 * X.x - 1.28514 * X.y;
    float m1_y = 1.29678 * X.x - 0.755907 * X.y;
    float biasNum = m1_x * Y.x + m1_y * Y.y;

    float m2_x = 1.0 * X.x + 2.92338 * X.y + 59.4188 * X.w;
    float m2_y = 20.3225 * X.x - 27.0302 * X.y + 222.592 * X.w;
    float m2_w = 121.563 * X.x + 626.13 * X.y + 316.627 * X.w;
    float biasDen = m2_x * Y.x + m2_y * Y.y + m2_w * Y.w;

    float m3_x = 0.0365463 * X.x + 3.32707 * X.y;
    float m3_y = 9.0632 * X.x - 9.04756 * X.y;
    float scaleNum = m3_x * Y.x + m3_y * Y.y;

    float m4_x = 1.0 * X.x + 3.59685 * X.z - 1.36772 * X.w;
    float m4_y = 9.04401 * X.x - 16.3174 * X.z + 9.22949 * X.w;
    float m4_w = 5.56589 * X.x + 19.7886 * X.z - 20.2123 * X.w;
    float scaleDen = m4_x * Y.x + m4_y * Y.y + m4_w * Y.w;

    float bias = biasNum / max(biasDen, 1.0e-7);
    float scale = scaleNum / max(scaleDen, 1.0e-7);
    bias *= clamp(specularF0.g * 50.0, 0.0, 1.0);
    return clamp(specularF0 * max(0.0, scale) + max(0.0, bias), 0.0, 1.0);
}

vec3 luminaSchlickFresnel(vec3 f0, float cosTheta) {
    float m = clamp(1.0 - cosTheta, 0.0, 1.0);
    float m2 = m * m;
    float m5 = m2 * m2 * m;
    return f0 + (vec3(1.0) - f0) * m5;
}

float luminaDielectricFresnel(float cosIncident, float n1, float n2) {
    float eta = n1 / max(n2, 1.0e-4);
    float sinTransmittedSquared = eta * eta * max(1.0 - cosIncident * cosIncident, 0.0);
    if (sinTransmittedSquared >= 1.0) return 1.0;
    float cosTransmitted = sqrt(max(1.0 - sinTransmittedSquared, 0.0));
    float rs = (n1 * cosIncident - n2 * cosTransmitted)
        / max(n1 * cosIncident + n2 * cosTransmitted, 1.0e-8);
    float rp = (n1 * cosTransmitted - n2 * cosIncident)
        / max(n1 * cosTransmitted + n2 * cosIncident, 1.0e-8);
    return clamp(0.5 * (rs * rs + rp * rp), 0.0, 1.0);
}

#endif
