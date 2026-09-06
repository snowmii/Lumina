#ifndef LUMINA_BSDF_GLSL
#define LUMINA_BSDF_GLSL

#ifndef LUMINA_BSDF_PI
#define LUMINA_BSDF_PI 3.14159265359
#endif

#ifndef LUMINA_RNG_GLSL
#define LUMINA_RNG_GLSL
uint luminaWangHash(uint seed) {
    seed += seed << 10u;
    seed ^= seed >> 6u;
    seed += seed << 3u;
    seed ^= seed >> 11u;
    seed += seed << 15u;
    return seed;
}

float luminaNextFloat(inout uint seed) {
    seed = luminaWangHash(seed);
    return float(seed) * (1.0 / 4294967296.0);
}
#endif

struct LuminaSurface {
    vec3 diffuseAlbedo;
    vec3 specularF0;
    float linearRoughness;
    float diffuseWeight;
    float transmissionWeight;
    float ior;
};

struct LuminaBsdfSample {
    vec3 direction;
    vec3 f;
    float pdf;
    bool specular;
};

struct LuminaDielectricSample {
    vec3 direction;
    bool valid;
    bool refracted;
};

layout(set = 0, binding = 10) uniform sampler2D luminaNormalAoAtlas;
layout(set = 0, binding = 11) uniform sampler2D luminaSpecularRoughnessAtlas;
layout(set = 0, binding = 12) uniform sampler2D luminaPropertiesAtlas;

struct LuminaHitSurface {
    LuminaSurface material;
    vec3 shadingNormal;
    vec3 emissionRadiance;
};

float luminaLuminance(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

float luminaSafeDiv(float n, float d) {
    return n / max(d, 1.0e-8);
}

vec3 luminaTranslucentTransmittance(vec3 linearColor, float alpha) {
    float tintWeight = sqrt(clamp(alpha, 0.0, 1.0));
    return mix(vec3(1.0), clamp(linearColor, vec3(0.0), vec3(1.0)), tintWeight);
}

vec3 luminaBeerLambert(vec3 linearColor, float distance) {
    vec3 absorption = max(-log(max(linearColor, vec3(1.0e-4))), vec3(0.0));
    // Non-hollow mode treats texture transmission as one block of volume extinction.
    const float volumeDensity = 1.0;
    return exp(-absorption * max(distance, 0.0) * volumeDensity);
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

LuminaDielectricSample luminaSampleDielectric(
    vec3 direction,
    vec3 interfaceNormal,
    float n1,
    float n2,
    float transmissionWeight,
    inout uint seed
) {
    LuminaDielectricSample sampleValue;
    float cosIncident = clamp(-dot(direction, interfaceNormal), 0.0, 1.0);
    float reflectance = luminaDielectricFresnel(cosIncident, n1, n2);
    float transmittance = clamp(transmissionWeight, 0.0, 1.0) * (1.0 - reflectance);
    float selected = luminaNextFloat(seed);
    sampleValue.valid = selected < reflectance + transmittance;
    sampleValue.refracted = false;
    sampleValue.direction = reflect(direction, interfaceNormal);
    if (sampleValue.valid && selected >= reflectance) {
        vec3 transmitted = refract(direction, interfaceNormal, n1 / max(n2, 1.0e-4));
        if (dot(transmitted, transmitted) > 1.0e-8) {
            sampleValue.refracted = true;
            sampleValue.direction = normalize(transmitted);
        } else {
            sampleValue.valid = false;
        }
    }
    return sampleValue;
}

/** Parallel thin-wall approximation: reflected ray or straight transmission into air. */
LuminaDielectricSample luminaSampleThinDielectric(
    vec3 direction,
    vec3 interfaceNormal,
    float ior,
    float transmissionWeight,
    inout uint seed
) {
    LuminaDielectricSample sampleValue;
    float interfaceReflectance = luminaDielectricFresnel(
        clamp(-dot(direction, interfaceNormal), 0.0, 1.0), 1.0, ior
    );
    // Sum repeated reflections between two parallel interfaces.
    float reflectance = 2.0 * interfaceReflectance / (1.0 + interfaceReflectance);
    float transmittance = clamp(transmissionWeight, 0.0, 1.0) * (1.0 - reflectance);
    float selected = luminaNextFloat(seed);
    sampleValue.valid = selected < reflectance + transmittance;
    sampleValue.refracted = sampleValue.valid && selected >= reflectance;
    sampleValue.direction = sampleValue.refracted
        ? normalize(direction)
        : reflect(direction, interfaceNormal);
    return sampleValue;
}

float luminaClampRoughness(float linearRoughness) {
    return clamp(linearRoughness, 0.045, 1.0);
}

vec3 luminaSchlickFresnel(vec3 f0, float cosTheta) {
    float m = clamp(1.0 - cosTheta, 0.0, 1.0);
    float m2 = m * m;
    float m5 = m2 * m2 * m;
    return f0 + (vec3(1.0) - f0) * m5;
}

float luminaGgxD(float nDotH, float alpha) {
    float a2 = alpha * alpha;
    float d = nDotH * nDotH * (a2 - 1.0) + 1.0;
    return a2 / max(LUMINA_BSDF_PI * d * d, 1.0e-12);
}

float luminaSmithG1(float nDotX, float alpha) {
    float nDotXClamped = clamp(nDotX, 1.0e-8, 1.0);
    float a2 = alpha * alpha;
    float tan2 = (1.0 - nDotXClamped * nDotXClamped) / (nDotXClamped * nDotXClamped);
    return 2.0 / (1.0 + sqrt(1.0 + a2 * tan2));
}

float luminaSmithG2(float nDotL, float nDotV, float alpha) {
    return luminaSmithG1(nDotL, alpha) * luminaSmithG1(nDotV, alpha);
}

void luminaOrthonormalBasis(vec3 n, out vec3 t, out vec3 b) {
    vec3 up = abs(n.y) < 0.999 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
    t = normalize(cross(up, n));
    b = cross(n, t);
}

vec3 luminaToWorld(vec3 local, vec3 n) {
    vec3 t, b;
    luminaOrthonormalBasis(n, t, b);
    return normalize(t * local.x + b * local.y + n * local.z);
}

vec3 luminaToLocal(vec3 world, vec3 n) {
    vec3 t, b;
    luminaOrthonormalBasis(n, t, b);
    return vec3(dot(world, t), dot(world, b), dot(world, n));
}

vec3 luminaSampleCosineHemisphere(inout uint seed) {
    float u1 = luminaNextFloat(seed);
    float u2 = luminaNextFloat(seed);
    float r = sqrt(u1);
    float phi = 2.0 * LUMINA_BSDF_PI * u2;
    return vec3(r * cos(phi), r * sin(phi), sqrt(max(1.0 - u1, 0.0)));
}

// Heitz VNDF sampling over the visible GGX hemisphere (outgoing in local space).
vec3 luminaSampleGgxVndf(vec3 wo, float alpha, inout uint seed) {
    float u1 = luminaNextFloat(seed);
    float u2 = luminaNextFloat(seed);
    vec3 vh = normalize(vec3(alpha * wo.x, alpha * wo.y, wo.z));
    float lensq = vh.x * vh.x + vh.y * vh.y;
    vec3 t1 = lensq > 0.0 ? vec3(-vh.y, vh.x, 0.0) / sqrt(lensq) : vec3(1.0, 0.0, 0.0);
    vec3 t2 = cross(vh, t1);
    float r = sqrt(u1);
    float phi = 2.0 * LUMINA_BSDF_PI * u2;
    float t1Len = r * cos(phi);
    float t2Len = r * sin(phi);
    float s = 0.5 * (1.0 + vh.z);
    t2Len = (1.0 - s) * sqrt(max(1.0 - t1Len * t1Len, 0.0)) + s * t2Len;
    vec3 nh = t1 * t1Len + t2 * t2Len + vh * sqrt(max(1.0 - t1Len * t1Len - t2Len * t2Len, 0.0));
    return normalize(vec3(alpha * nh.x, alpha * nh.y, max(nh.z, 0.0)));
}

float luminaSpecularSamplePdf(float nDotH, float nDotV, float nDotL, float vDotH, float alpha) {
    float d = luminaGgxD(nDotH, alpha);
    float g1 = luminaSmithG1(nDotV, alpha);
    float pdfH = luminaSafeDiv(d * g1 * max(vDotH, 0.0), nDotV);
    return luminaSafeDiv(pdfH, 4.0 * max(vDotH, 1.0e-8));
}

vec3 luminaEvaluateBsdf(
    LuminaSurface material,
    vec3 normal,
    vec3 outgoing,
    vec3 incoming
) {
    float nDotV = dot(normal, outgoing);
    float nDotL = dot(normal, incoming);
    if (nDotV <= 0.0 || nDotL <= 0.0) {
        return vec3(0.0);
    }
    // Ideal mirrors are delta distributions; finite-direction NEE cannot evaluate them.
    if (
        material.linearRoughness <= 1.0 / 255.0 &&
        luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1.0e-8
    ) {
        return vec3(0.0);
    }

    // Default materials are pure Lambert; skip all GGX work.
    if (luminaLuminance(material.specularF0) <= 1.0e-8) {
        return material.diffuseAlbedo * (1.0 / LUMINA_BSDF_PI)
            * clamp(material.diffuseWeight, 0.0, 1.0);
    }

    vec3 h = outgoing + incoming;
    float hLen2 = dot(h, h);
    if (hLen2 < 1.0e-12) {
        return vec3(0.0);
    }
    h *= inversesqrt(hLen2);

    float nDotH = max(dot(normal, h), 0.0);
    float vDotH = max(dot(outgoing, h), 0.0);
    float alpha = luminaClampRoughness(material.linearRoughness);

    vec3 f = luminaSchlickFresnel(material.specularF0, vDotH);
    float d = luminaGgxD(nDotH, alpha);
    float g = luminaSmithG2(nDotL, nDotV, alpha);
    vec3 specular = f * luminaSafeDiv(d * g, 4.0 * nDotV * nDotL);
    vec3 diffuse = material.diffuseAlbedo * (1.0 / LUMINA_BSDF_PI)
        * (vec3(1.0) - f)
        * clamp(material.diffuseWeight, 0.0, 1.0);

    return diffuse + specular;
}

float luminaDiffuseSpecularMix(LuminaSurface material) {
    float diffWeight = clamp(material.diffuseWeight, 0.0, 1.0)
        * luminaLuminance(material.diffuseAlbedo);
    float specWeight = luminaLuminance(material.specularF0);
    float sum = diffWeight + specWeight;
    if (sum <= 1.0e-8) {
        return 1.0;
    }
    // Probability of choosing the diffuse lobe.
    return clamp(diffWeight / sum, 0.0, 1.0);
}

LuminaBsdfSample luminaSampleBsdf(
    LuminaSurface material,
    vec3 normal,
    vec3 outgoing,
    inout uint seed
) {
    LuminaBsdfSample sampleValue;
    sampleValue.direction = vec3(0.0);
    sampleValue.f = vec3(0.0);
    sampleValue.pdf = 0.0;
    sampleValue.specular = false;

    float nDotV = dot(normal, outgoing);
    if (nDotV <= 0.0) {
        return sampleValue;
    }

    if (
        material.linearRoughness <= 1.0 / 255.0 &&
        luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1.0e-8
    ) {
        sampleValue.direction = reflect(-outgoing, normal);
        float nDotL = max(dot(normal, sampleValue.direction), 0.0);
        if (nDotL <= 1.0e-8) return sampleValue;
        sampleValue.specular = true;
        sampleValue.pdf = 1.0;
        sampleValue.f = luminaSchlickFresnel(material.specularF0, nDotV) / nDotL;
        return sampleValue;
    }

    // Pure Lambert needs one cosine sample; f * cos / pdf then reduces to diffuse albedo.
    if (luminaLuminance(material.specularF0) <= 1.0e-8) {
        sampleValue.direction = luminaToWorld(luminaSampleCosineHemisphere(seed), normal);
        float nDotL = max(dot(normal, sampleValue.direction), 0.0);
        if (nDotL <= 1.0e-8) return sampleValue;
        sampleValue.f = material.diffuseAlbedo * (1.0 / LUMINA_BSDF_PI)
            * clamp(material.diffuseWeight, 0.0, 1.0);
        sampleValue.pdf = nDotL * (1.0 / LUMINA_BSDF_PI);
        return sampleValue;
    }

    float alpha = luminaClampRoughness(material.linearRoughness);
    float pDiffuse = luminaDiffuseSpecularMix(material);
    float lobeSelect = luminaNextFloat(seed);

    if (lobeSelect < pDiffuse) {
        vec3 wiLocal = luminaSampleCosineHemisphere(seed);
        sampleValue.direction = luminaToWorld(wiLocal, normal);
        float nDotL = max(dot(normal, sampleValue.direction), 0.0);
        if (nDotL <= 1.0e-8) {
            return sampleValue;
        }
        sampleValue.specular = false;
        sampleValue.f = luminaEvaluateBsdf(material, normal, outgoing, sampleValue.direction);
        float pdfDiffuse = nDotL * (1.0 / LUMINA_BSDF_PI);
        vec3 h = normalize(outgoing + sampleValue.direction);
        float nDotH = max(dot(normal, h), 0.0);
        float vDotH = max(dot(outgoing, h), 0.0);
        float pdfSpecular = luminaSpecularSamplePdf(nDotH, nDotV, nDotL, vDotH, alpha);
        sampleValue.pdf = pDiffuse * pdfDiffuse + (1.0 - pDiffuse) * pdfSpecular;
    } else {
        vec3 woLocal = luminaToLocal(outgoing, normal);
        vec3 hLocal = luminaSampleGgxVndf(woLocal, alpha, seed);
        vec3 h = luminaToWorld(hLocal, normal);
        sampleValue.direction = reflect(-outgoing, h);
        float nDotL = dot(normal, sampleValue.direction);
        if (nDotL <= 1.0e-8) {
            return sampleValue;
        }
        sampleValue.specular = true;
        sampleValue.f = luminaEvaluateBsdf(material, normal, outgoing, sampleValue.direction);
        float nDotH = max(dot(normal, h), 0.0);
        float vDotH = max(dot(outgoing, h), 0.0);
        float pdfSpecular = luminaSpecularSamplePdf(nDotH, nDotV, nDotL, vDotH, alpha);
        float pdfDiffuse = nDotL * (1.0 / LUMINA_BSDF_PI);
        sampleValue.pdf = pDiffuse * pdfDiffuse + (1.0 - pDiffuse) * pdfSpecular;
    }

    if (!(sampleValue.pdf > 0.0) || any(isnan(sampleValue.f)) || any(isinf(sampleValue.f))) {
        sampleValue.pdf = 0.0;
        sampleValue.f = vec3(0.0);
    }
    return sampleValue;
}

LuminaSurface luminaSurfaceFromPrimary(
    vec3 diffuseAlbedo,
    vec3 specularF0,
    float linearRoughness,
    float diffuseWeight
) {
    LuminaSurface surface;
    surface.diffuseAlbedo = diffuseAlbedo;
    surface.specularF0 = specularF0;
    surface.linearRoughness = linearRoughness;
    surface.diffuseWeight = diffuseWeight;
    surface.transmissionWeight = 0.0;
    surface.ior = 1.5;
    return surface;
}

vec3 luminaSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}

LuminaHitSurface luminaSurfaceFromHit(
    vec4 baseTexel,
    vec3 tint,
    vec2 uv,
    vec3 geometricNormal,
    vec3 tangent,
    float tangentHandedness,
    vec3 outgoingDirection
) {
    vec4 normalAo = textureLod(luminaNormalAoAtlas, uv, 0.0);
    vec4 specularRoughness = textureLod(luminaSpecularRoughnessAtlas, uv, 0.0);
    vec4 properties = textureLod(luminaPropertiesAtlas, uv, 0.0);

    vec3 n = normalize(geometricNormal);
    vec3 t = tangent - n * dot(n, tangent);
    float tLength2 = dot(t, t);
    if (tLength2 <= 1.0e-12) {
        vec3 unusedBitangent;
        luminaOrthonormalBasis(n, t, unusedBitangent);
    } else {
        t *= inversesqrt(tLength2);
    }
    vec3 b = -normalize(cross(n, t)) * tangentHandedness;
    vec3 tangentNormal = normalize(normalAo.rgb * 2.0 - 1.0);

    LuminaHitSurface hit;
    vec3 baseColor = luminaSrgbToLinear(
        clamp(baseTexel.rgb * tint, vec3(0.0), vec3(1.0))
    );
    // Flat canonical normal is geometric normal; no availability marker needed.
    hit.shadingNormal = normalize(
        t * tangentNormal.x + b * tangentNormal.y + n * tangentNormal.z
    );
    // ponytail: geometric fallback only for back-facing mapped normals; smoother normal adaptation only if transition becomes visible.
    if (dot(hit.shadingNormal, n) <= 0.0 || dot(hit.shadingNormal, outgoingDirection) <= 0.0) hit.shadingNormal = n;
    hit.material = luminaSurfaceFromPrimary(
        baseColor,
        clamp(specularRoughness.rgb, vec3(0.0), vec3(1.0)),
        specularRoughness.a,
        properties.r
    );
    hit.material.transmissionWeight = properties.b;
    uint packedProperties = uint(round(properties.a * 255.0));
    hit.material.ior = mix(1.0, 3.0, float(packedProperties & 127u) / 127.0);
    hit.emissionRadiance = baseColor * properties.g;
    return hit;
}

#endif
