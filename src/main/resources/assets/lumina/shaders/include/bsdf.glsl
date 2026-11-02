#ifndef LUMINA_BSDF_GLSL
#define LUMINA_BSDF_GLSL

#include "normal_unpack.glsl"
#include "surface_guides.glsl"
#include "shading_normal.glsl"

#ifndef LUMINA_BSDF_PI
#define LUMINA_BSDF_PI 3.14159265359
#endif

#ifndef LUMINA_RNG_GLSL
#define LUMINA_RNG_GLSL
uint luminaWangHash(uint seed) {
    seed = (seed ^ 61u) ^ (seed >> 16u);
    seed *= 9u;
    seed ^= seed >> 4u;
    seed *= 0x27d4eb2du;
    seed ^= seed >> 15u;
    return seed;
}

uint luminaPixelSeed(uvec2 pixel, uint rowWidth, uint frame, uint pass) {
    // The linear index and Wang permutation are injective within each dispatched frame.
    return luminaWangHash(pixel.y * rowWidth + pixel.x ^ luminaWangHash(frame ^ pass));
}

float luminaNextFloat(inout uint seed) {
    seed = luminaWangHash(seed);
    return float(seed >> 8u) * (1.0 / 16777216.0);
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
    bool exactDelta;
};

struct LuminaDielectricSample {
    vec3 direction;
    bool valid;
    bool refracted;
};

// Same layer order as the raster LuminaMaterials sampler.
layout(set = 0, binding = 10) uniform sampler2DArray luminaMaterialAtlas;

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

// PbrMaterialAtlases encodes 1.333 in the canonical seven-bit IOR field.
const float LUMINA_WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0;
const vec3 LUMINA_WATER_ABSORPTION = vec3(0.035, 0.005, 0.001);

vec3 luminaBeerLambert(vec3 linearColor, float distance) {
    vec3 absorption = max(-log(max(linearColor, vec3(1.0e-4))), vec3(0.0));
    // Non-hollow mode treats texture transmission as one block of volume extinction.
    const float volumeDensity = 1.0;
    return exp(-absorption * max(distance, 0.0) * volumeDensity);
}

vec3 luminaWaterBeerLambert(float distance) {
    return exp(-LUMINA_WATER_ABSORPTION * max(distance, 0.0));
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


float luminaGgxD(float nDotH, float alpha) {
    float a2 = alpha * alpha;
    float d = nDotH * nDotH * (a2 - 1.0) + 1.0;
    return a2 / max(LUMINA_BSDF_PI * d * d, 1.0e-12);
}

float luminaSmithG1(float nDotX, float alpha) {
    float a2 = alpha * alpha;
    // G1 must approach zero at the horizon; a positive cosine floor makes
    // G1 / NdotV diverge and creates bright grazing seams.
    float c = clamp(nDotX, 0.0, 1.0);
    float cos2 = c * c;
    return c > 0.0 ? (2.0 * c) / (c + sqrt(a2 + (1.0 - a2) * cos2)) : 0.0;
}

float luminaSmithG2(float nDotL, float nDotV, float alpha) {
    return luminaSmithG1(nDotL, alpha) * luminaSmithG1(nDotV, alpha);
}

float luminaSmithHeightCorrelatedG2(float nDotV, float nDotL, float alpha) {
    float a2 = alpha * alpha;
    float cv = clamp(nDotV, 1.0e-3, 1.0);
    float cl = clamp(nDotL, 1.0e-3, 1.0);
    float lambdaV = cl * sqrt(a2 + (1.0 - a2) * cv * cv);
    float lambdaL = cv * sqrt(a2 + (1.0 - a2) * cl * cl);
    return (2.0 * cv * cl) / max(lambdaV + lambdaL, 1.0e-5);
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


const float LUMINA_HORIZON_DIP = -0.07;

#ifndef LUMINA_SUN_HORIZON_OVERLAP
#define LUMINA_SUN_HORIZON_OVERLAP
// Computes the continuous C1 geometric area fraction of a celestial disk (radius diskRadius)
// visible above horizonElevation. Eliminates sharp step cutoffs as sun/moon set.
float luminaSunHorizonOverlap(float sunElevation, float horizonElevation, float diskRadius) {
    float r = max(diskRadius, 1.0e-5);
    float d = (sunElevation - horizonElevation) / r;
    if (d >= 1.0) return 1.0;
    if (d <= -1.0) return 0.0;
    return clamp((acos(-d) + d * sqrt(max(0.0, 1.0 - d * d))) / 3.141592653589793, 0.0, 1.0);
}
#endif

// Lighting paths must see the same integrated sun energy as the direct sun pass.
// The limb profile averages 0.8 over the projected disk; shrinking the disk
// increases radiance instead of removing reflected/refracted illumination.
vec3 luminaSunDiskRadiance(vec3 direction, vec3 sunDir, float intensity, float diskRadius) {
    float radius = diskRadius > 1.0e-5 ? diskRadius : 0.00465;
    float cosine = dot(normalize(direction), normalize(sunDir));
    if (intensity <= 0.0 || cosine < cos(radius)) return vec3(0.0);
    float projectedRadiusSquared = max(sin(radius) * sin(radius), 1.0e-8);
    float sinSquared = max(0.0, 1.0 - cosine * cosine);
    float limb = 0.4 + 0.6 * sqrt(max(0.0, 1.0 - sinSquared / projectedRadiusSquared));
    float horizonFade = smoothstep(LUMINA_HORIZON_DIP - 0.002, LUMINA_HORIZON_DIP + 0.002, direction.y);
    return vec3((intensity * horizonFade) * limb / (LUMINA_BSDF_PI * projectedRadiusSquared * 0.8));
}

// Samples a direction uniformly within the cone of half-angle diskRadius centered at sunDir.
// Uses a numerically stable formulation to avoid FP32 catastrophic cancellation at small angles.
vec3 luminaSampleSunDirection(vec3 sunDir, float diskRadius, inout uint seed) {
    if (diskRadius <= 1.0e-5) {
        return normalize(sunDir);
    }
    float u1 = luminaNextFloat(seed);
    float u2 = luminaNextFloat(seed);
    float sinHalf = sin(0.5 * diskRadius);
    float delta = 2.0 * u1 * sinHalf * sinHalf;
    float cosTheta = 1.0 - delta;
    float sinTheta = sqrt(max(0.0, delta * (2.0 - delta)));
    float phi = 2.0 * LUMINA_BSDF_PI * u2;
    vec3 localDir = vec3(cos(phi) * sinTheta, sin(phi) * sinTheta, cosTheta);
    return luminaToWorld(localDir, normalize(sunDir));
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

bool luminaExactDelta(LuminaSurface material) {
    return material.linearRoughness <= 1.0 / 255.0
        && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1.0e-8;
}

float luminaDiffuseSpecularMix(LuminaSurface material, float nDotV) {
    // A shading normal can face away while its geometric face remains visible.
    // Retain its authored diffuse lighting; GGX has no outgoing lobe there.
    // This is a normal-mapping approximation, not rounded displacement geometry.
    if (nDotV <= 0.0) {
        return luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight > 1.0e-8 ? 1.0 : 0.0;
    }
    // F0 = 0 is pure Lambert in the sampler and evaluator; Schlick's grazing term would split it.
    if (luminaLuminance(material.specularF0) <= 1.0e-8) return 1.0;
    float specWeight = luminaLuminance(luminaSchlickFresnel(material.specularF0, nDotV));
    float diffWeight = clamp(material.diffuseWeight, 0.0, 1.0)
        * luminaLuminance(material.diffuseAlbedo) * (1.0 - specWeight);
    float sum = diffWeight + specWeight;
    if (sum <= 1.0e-8) {
        return 1.0;
    }
    float pDiffuse = clamp(diffWeight / sum, 0.0, 1.0);
    // Smooth low-F0 surfaces (polished quartz) would sample their reflection a few % of frames,
    // each sample boosted ~20x, which RR smears. Smooth surfaces sample it at least half the time.
    float smoothFactor = clamp(1.0 - luminaClampRoughness(material.linearRoughness) / 0.2, 0.0, 1.0);
    return min(pDiffuse, 1.0 - 0.5 * smoothFactor);
}

vec3 luminaEvaluateBsdf(
    LuminaSurface material,
    vec3 normal,
    vec3 outgoing,
    vec3 incoming
) {
    float nDotV = dot(normal, outgoing);
    float nDotL = dot(normal, incoming);
    if (abs(nDotL) <= 1.0e-8 || (nDotV <= 0.0 && luminaExactDelta(material))) {
        return vec3(0.0);
    }

    // Thin-sheet SSS: a share of diffuse light passes through the leaf. Only NEE connects
    // through it (the sampler never transmits), so backlit leaves glow without canopy paths.
    float tTrans = 0.5 * clamp(material.transmissionWeight, 0.0, 1.0);

    // Back hemisphere incoming light (transmission)
    if (nDotL < 0.0) {
        if (tTrans <= 0.0 || luminaExactDelta(material)) return vec3(0.0);
        return material.diffuseAlbedo * (1.0 / LUMINA_BSDF_PI)
            * clamp(material.diffuseWeight, 0.0, 1.0) * tTrans;
    }

    // Front hemisphere incoming light (reflection)
    // Default materials are pure Lambert; skip all GGX work.
    if (luminaLuminance(material.specularF0) <= 1.0e-8) {
        return material.diffuseAlbedo * (1.0 / LUMINA_BSDF_PI)
            * clamp(material.diffuseWeight, 0.0, 1.0) * (1.0 - tTrans);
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
    float g = nDotV > 0.0 ? luminaSmithG2(nDotL, nDotV, alpha) : 0.0;
    vec3 specular = nDotV > 0.0 ? f * luminaSafeDiv(d * g, 4.0 * nDotV * nDotL) : vec3(0.0);
    vec3 diffuse = material.diffuseAlbedo * (1.0 / LUMINA_BSDF_PI)
        * (vec3(1.0) - f)
        * clamp(material.diffuseWeight, 0.0, 1.0) * (1.0 - tTrans);

    return diffuse + specular;
}

// Same continuous mixture as luminaSampleBsdf, including the smooth-material lobe floor.
// The sampler never transmits, so the back hemisphere has zero BSDF-sampling density.
float luminaBsdfPdf(LuminaSurface material, vec3 normal, vec3 outgoing, vec3 incoming) {
    if (luminaLuminance(material.specularF0) <= 1e-8
        && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1e-8) return 0.0;
    float nDotV = dot(normal, outgoing);
    float nDotL = dot(normal, incoming);
    if (nDotL <= 1.0e-8 || luminaExactDelta(material)) return 0.0;

    float pDiffuse = luminaDiffuseSpecularMix(material, nDotV);
    float pdfDiffuse = nDotL / LUMINA_BSDF_PI;
    if (luminaLuminance(material.specularF0) <= 1.0e-8 || nDotV <= 0.0) return pDiffuse * pdfDiffuse;
    vec3 h = normalize(outgoing + incoming);
    float pdfSpecular = luminaSpecularSamplePdf(max(dot(normal, h), 0.0), nDotV,
        nDotL, max(dot(outgoing, h), 0.0), luminaClampRoughness(material.linearRoughness));
    return pDiffuse * pdfDiffuse + (1.0 - pDiffuse) * pdfSpecular;
}

bool luminaIsPureDeltaReflection(LuminaSurface material) { return luminaExactDelta(material); }
#ifndef LUMINA_INV_PI
#define LUMINA_INV_PI (1.0 / 3.14159265359)
#endif
float luminaGgxDistribution(float nDotH, float a2) {
    float d = nDotH * nDotH * (a2 - 1.0) + 1.0;
    return a2 / max(LUMINA_BSDF_PI * d * d, 1.0e-12);
}

struct LuminaBsdfVertex {
    float nDotV;
    float pDiffuse;
    float alpha;
    float a2;
    float specPdfScale;
    float tTrans;
};

LuminaBsdfVertex luminaPrepareBsdfVertex(LuminaSurface material, vec3 normal, vec3 outgoing) {
    float nDotV = dot(normal, outgoing);
    float tTrans = 0.5 * clamp(material.transmissionWeight, 0.0, 1.0);
    if (luminaIsPureDeltaReflection(material) ||
        (luminaLuminance(material.specularF0) <= 1e-8 && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1e-8)) {
        return LuminaBsdfVertex(nDotV, 0.0, 0.0, 0.0, 0.0, 0.0);
    }
    float pDiffuse = luminaDiffuseSpecularMix(material, nDotV);
    float alpha = luminaClampRoughness(material.linearRoughness);
    float a2 = alpha * alpha;
    float g1V = nDotV > 0.0 ? luminaSmithG1(nDotV, alpha) : 0.0;
    float specPdfScale = (1.0 - pDiffuse) * g1V / (4.0 * max(nDotV, 1.0e-8));
    return LuminaBsdfVertex(nDotV, pDiffuse, alpha, a2, specPdfScale, tTrans);
}

// NEE candidate target only: the back hemisphere keeps a transmission proxy so backlit
// leaves can pick sun/sky candidates; MIS uses luminaBsdfPdf, which is zero there.
float luminaBsdfPdfPrepared(LuminaBsdfVertex v, vec3 normal, vec3 outgoing, vec3 incoming) {
    float nDotL = dot(normal, incoming);
    if (abs(nDotL) <= 1.0e-8) return 0.0;
    if (nDotL < -1.0e-8) {
        return v.tTrans > 0.0 ? v.pDiffuse * v.tTrans * (-nDotL) * LUMINA_INV_PI : 0.0;
    }
    float diffPdf = nDotL * LUMINA_INV_PI;
    float specPdf = 0.0;
    if (v.specPdfScale > 0.0) {
        vec3 halfVec = normalize(outgoing + incoming);
        float nDotH = max(dot(normal, halfVec), 0.0);
        if (nDotH > 0.0) {
            specPdf = luminaGgxDistribution(nDotH, v.a2) * v.specPdfScale;
        }
    }
    return v.pDiffuse * diffPdf + specPdf;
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
    sampleValue.exactDelta = false;

    if (luminaLuminance(material.specularF0) <= 1e-8
        && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1e-8) return sampleValue;

    float nDotV = dot(normal, outgoing);
    if (nDotV <= 0.0 && (luminaExactDelta(material)
        || luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1.0e-8)) {
        return sampleValue;
    }

    if (luminaExactDelta(material)) {
        sampleValue.direction = reflect(-outgoing, normal);
        float nDotL = max(dot(normal, sampleValue.direction), 0.0);
        if (nDotL <= 1.0e-8) return sampleValue;
        sampleValue.specular = true;
        sampleValue.exactDelta = true;
        sampleValue.pdf = 1.0;
        sampleValue.f = luminaSchlickFresnel(material.specularF0, nDotV) / nDotL;
        return sampleValue;
    }

    // Pure Lambert needs one cosine sample; f * cos / pdf then reduces to diffuse albedo.
    if (luminaLuminance(material.specularF0) <= 1.0e-8) {
        sampleValue.direction = luminaToWorld(luminaSampleCosineHemisphere(seed), normal);
        float nDotL = dot(normal, sampleValue.direction);
        if (nDotL <= 1.0e-8) return sampleValue;
        // Closed form of luminaEvaluateBsdf / luminaBsdfPdf; SSS keeps its share for NEE.
        sampleValue.f = material.diffuseAlbedo * (1.0 / LUMINA_BSDF_PI)
            * clamp(material.diffuseWeight, 0.0, 1.0) * (1.0 - 0.5 * clamp(material.transmissionWeight, 0.0, 1.0));
        sampleValue.pdf = nDotL * (1.0 / LUMINA_BSDF_PI);
        return sampleValue;
    }

    float alpha = luminaClampRoughness(material.linearRoughness);
    float pDiffuse = luminaDiffuseSpecularMix(material, nDotV);
    float lobeSelect = luminaNextFloat(seed);

    if (lobeSelect < pDiffuse) {
        sampleValue.direction = luminaToWorld(luminaSampleCosineHemisphere(seed), normal);
        if (dot(normal, sampleValue.direction) <= 1.0e-8) {
            return sampleValue;
        }
        sampleValue.specular = false;
        sampleValue.f = luminaEvaluateBsdf(material, normal, outgoing, sampleValue.direction);
        sampleValue.pdf = luminaBsdfPdf(material, normal, outgoing, sampleValue.direction);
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
        sampleValue.pdf = luminaBsdfPdf(material, normal, outgoing, sampleValue.direction);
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

#ifndef LUMINA_SRGB_TO_LINEAR_DEFINED
#define LUMINA_SRGB_TO_LINEAR_DEFINED
vec3 luminaSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}
#endif

#ifndef LUMINA_DECODE_METAL_F0_DEFINED
#define LUMINA_DECODE_METAL_F0_DEFINED
vec3 luminaDecodeMetalF0(uint code, vec3 baseColor) {
    if (code >= 238u) {
        return baseColor;
    } else if (code >= 230u) {
        const vec3 METALS[8] = vec3[8](
            vec3(0.556, 0.547, 0.518), // 230: Iron
            vec3(0.970, 0.816, 0.443), // 231: Gold
            vec3(0.916, 0.920, 0.925), // 232: Aluminium
            vec3(0.557, 0.554, 0.559), // 233: Chrome
            vec3(0.949, 0.778, 0.596), // 234: Copper
            vec3(0.640, 0.638, 0.665), // 235: Lead
            vec3(0.702, 0.676, 0.655), // 236: Platinum
            vec3(0.977, 0.959, 0.906)  // 237: Silver
        );
        return METALS[code - 230u];
    } else {
        return vec3(float(code) / 255.0);
    }
}
#endif

LuminaHitSurface luminaSurfaceFromHit(
    vec4 baseTexel,
    vec3 tint,
    vec2 uv,
    vec3 geometricNormal,
    vec3 tangent,
    float tangentHandedness,
    vec3 outgoingDirection,
    float lod
) {
    vec4 normalAo = textureLod(luminaMaterialAtlas, vec3(uv, 0.0), lod);
    vec4 materialProps = textureLod(luminaMaterialAtlas, vec3(uv, 1.0), lod);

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
    vec3 tangentNormal = luminaDecodeNormalXY(normalAo.rg);

    LuminaHitSurface hit;
    vec3 baseColor = luminaSrgbToLinear(
        clamp(baseTexel.rgb * tint, vec3(0.0), vec3(1.0))
    );
    uint packedProperties = uint(round(materialProps.a * 255.0));
    bool isWater = (packedProperties & 64u) != 0u;
    float surfaceIor = isWater ? LUMINA_WATER_IOR : 1.5;
    uint metalCode = uint(round(materialProps.b * 255.0));
    float diffuseWeight = (isWater || metalCode >= 230u) ? 0.0 : 1.0;
    if (surfaceIor < 1.38) {
        baseColor = vec3(1.0);
        diffuseWeight = 0.0;
    }
    // Flat canonical normal is geometric normal; no availability marker needed.
    hit.shadingNormal = normalize(
        t * tangentNormal.x + b * tangentNormal.y + n * tangentNormal.z
    );
    hit.shadingNormal = luminaAdaptShadingNormal(hit.shadingNormal, n, outgoingDirection);
    hit.material = luminaSurfaceFromPrimary(
        baseColor,
        clamp(luminaDecodeMetalF0(metalCode, baseColor), vec3(0.0), vec3(1.0)),
        materialProps.r,
        diffuseWeight
    );
    hit.material.transmissionWeight = isWater ? 1.0 : float(packedProperties & 63u) / 63.0;
    hit.material.ior = surfaceIor;
    hit.emissionRadiance = baseColor * materialProps.g;
    return hit;
}


LuminaHitSurface luminaSurfaceFromHit(
    vec4 baseTexel, vec3 tint, vec2 uv, vec3 geometricNormal,
    vec3 tangent, float tangentHandedness, vec3 outgoingDirection
) {
    return luminaSurfaceFromHit(baseTexel, tint, uv, geometricNormal,
        tangent, tangentHandedness, outgoingDirection, 0.0);
}

#endif
