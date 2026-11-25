#ifndef LUMINA_BSDF_GLSL
#define LUMINA_BSDF_GLSL

#include "normal_unpack.glsl"
#include "surface_guides.glsl"
#include "shading_normal.glsl"
#include "material_atlas_uv.glsl"

#ifndef LUMINA_BSDF_PI
#define LUMINA_BSDF_PI 3.14159265359
#endif

#ifndef LUMINA_RNG_GLSL
#define LUMINA_RNG_GLSL
uint luminaPcgHash(uint seed) {
    uint state = seed * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

uint luminaPcg32(inout uint state) {
    state = state * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

uint luminaPixelSeed(uvec2 pixel, uint rowWidth, uint frame, uint pass) {
    return luminaPcgHash(pixel.y * rowWidth + pixel.x ^ luminaPcgHash(frame ^ pass));
}

float luminaNextFloat(inout uint seed) {
    return float(luminaPcg32(seed) >> 8u) * (1.0 / 16777216.0);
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
    float misPdf;
    bool specular;
    bool exactDelta;
};

struct LuminaBsdfLobes {
    vec3 diffuse;
    vec3 specular;
    float diffusePdf;
    float specularPdf;
};

struct LuminaDielectricSample {
    vec3 direction;
    bool valid;
    bool refracted;
};

layout(set = 0, binding = 10) uniform sampler2DArray luminaMaterialAtlas;

struct LuminaHitSurface {
    LuminaSurface material;
    vec3 shadingNormal;
    float atlasEmission;
};

float luminaLuminance(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

vec3 luminaTranslucentTransmittance(vec3 linearColor, float alpha) {
    float tintWeight = sqrt(clamp(alpha, 0.0, 1.0));
    return mix(vec3(1.0), clamp(linearColor, vec3(0.0), vec3(1.0)), tintWeight);
}

const float LUMINA_WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0;
const vec3 LUMINA_WATER_ABSORPTION = vec3(0.035, 0.005, 0.001);

vec3 luminaBeerLambert(vec3 linearColor, float distance) {
    vec3 absorption = max(-log(max(linearColor, vec3(1.0e-4))), vec3(0.0));
    const float volumeDensity = 1.0;
    return exp(-absorption * max(distance, 0.0) * volumeDensity);
}

vec3 luminaGlassBeerLambert(vec3 linearColor, float alpha, float distance) {
    vec3 absorption = max(-log(max(linearColor, vec3(1.0e-4))), vec3(0.0)) * clamp(alpha, 0.0, 1.0);
    return exp(-absorption * max(distance, 0.0));
}

vec3 luminaWaterBeerLambert(float distance) {
    return exp(-LUMINA_WATER_ABSORPTION * max(distance, 0.0));
}

float luminaSlabReflectance(float reflectance) { return 2.0 * reflectance / (1.0 + reflectance); }

struct LuminaInterfaceEvent {
    vec3 refracted;
    float reflectance;
    bool totalInternal;
    vec2 ior;
    float radianceScale;
};

LuminaInterfaceEvent luminaInterfaceEvent(vec3 direction, vec3 normal, bool water, bool back, bool submerged,
    bool pane, bool seam, float glassIor) {
    float outside = submerged ? LUMINA_WATER_IOR : 1.0;
    float n1 = water ? (back ? LUMINA_WATER_IOR : 1.0) : (back || seam ? glassIor : outside);
    float n2 = water ? (back ? 1.0 : LUMINA_WATER_IOR) : (back ? outside : glassIor);
    LuminaInterfaceEvent event;
    event.refracted = pane ? direction : refract(direction, normal, n1 / n2);
    event.totalInternal = dot(event.refracted, event.refracted) <= 0.0;
    float cosIncident = clamp(dot(-direction, normal), 0.0, 1.0);
    float fresnel = event.totalInternal ? 1.0
        : luminaDielectricFresnel(cosIncident, pane ? outside : n1, pane ? glassIor : n2);
    event.reflectance = pane ? luminaSlabReflectance(fresnel) : fresnel;
    if (!event.totalInternal) event.refracted = normalize(event.refracted);
    event.ior = pane ? vec2(outside) : vec2(n1, n2);
    // Camera paths carry radiance, which scales by (n1/n2)^2 across a refracting boundary (PBRT 4e, 9.5.2).
    event.radianceScale = (event.ior.x / event.ior.y) * (event.ior.x / event.ior.y);
    return event;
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

float luminaGgxDistribution(vec3 normal, vec3 halfVector, float a2) {
    vec3 difference = normal - halfVector;
    float oneMinusCos = min(0.5 * dot(difference, difference), 1.0);
    float sinSquared = oneMinusCos * (2.0 - oneMinusCos);
    float d = sinSquared + a2 * (1.0 - sinSquared);
    return a2 / (LUMINA_BSDF_PI * d * d);
}

float luminaGgxD(vec3 normal, vec3 halfVector, float alpha) {
    return luminaGgxDistribution(normal, halfVector, alpha * alpha);
}

float luminaSmithDenominator(float nDotX, float alpha) {
    float a2 = alpha * alpha;
    return nDotX + sqrt(a2 + (1.0 - a2) * nDotX * nDotX);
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
float luminaSunHorizonOverlap(float sunElevation, float horizonElevation, float diskRadius) {
    float r = max(diskRadius, 1.0e-5);
    float d = (sunElevation - horizonElevation) / r;
    if (d >= 1.0) return 1.0;
    if (d <= -1.0) return 0.0;
    return clamp((acos(-d) + d * sqrt(max(0.0, 1.0 - d * d))) / 3.141592653589793, 0.0, 1.0);
}
#endif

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

bool luminaExactDelta(LuminaSurface material) {
    return material.linearRoughness <= 0.0
        && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1.0e-8;
}

const float LUMINA_GLOSSY_ROUGHNESS = 0.2;

bool luminaGlossy(LuminaSurface material) {
    return material.linearRoughness < LUMINA_GLOSSY_ROUGHNESS;
}

float luminaSmoothDiffuseCeiling(LuminaSurface material) {
    float smoothFactor = clamp(1.0 - luminaClampRoughness(material.linearRoughness) / LUMINA_GLOSSY_ROUGHNESS, 0.0, 1.0);
    return 1.0 - 0.5 * smoothFactor;
}

float luminaDiffuseSpecularMix(LuminaSurface material, float nDotV) {
    float diffuseStrength = luminaLuminance(material.diffuseAlbedo) * clamp(material.diffuseWeight, 0.0, 1.0);
    if (nDotV <= 0.0) {
        return diffuseStrength > 1.0e-8 ? 1.0 : 0.0;
    }
    if (luminaLuminance(material.specularF0) <= 1.0e-8) return 1.0;
    if (diffuseStrength <= 1.0e-8) return 0.0;
    float specWeight = luminaLuminance(luminaSchlickFresnel(material.specularF0, nDotV));
    float diffuseWeight = diffuseStrength * (1.0 - specWeight);
    float pDiffuse = clamp(diffuseWeight / (diffuseWeight + specWeight), 0.001, 0.999);
#ifdef LUMINA_NO_GLOSSY_DIFFUSE_CEILING
    return pDiffuse;
#else
    return min(pDiffuse, luminaSmoothDiffuseCeiling(material));
#endif
}

bool luminaBsdfDirectionValid(LuminaSurface material, vec3 normal, vec3 geometricNormal, vec3 incoming) {
    float geometricCosine = dot(geometricNormal, incoming);
    float shadingCosine = dot(normal, incoming);
    if (shadingCosine > 0.0) return geometricCosine > 0.0;
    return shadingCosine < 0.0 && geometricCosine < 0.0 && material.transmissionWeight > 0.0;
}

LuminaBsdfLobes luminaEvaluateBsdfLobes(LuminaSurface material, vec3 normal, vec3 outgoing, vec3 incoming) {
    LuminaBsdfLobes lobes = LuminaBsdfLobes(vec3(0.0), vec3(0.0), 0.0, 0.0);
    float nDotV = dot(normal, outgoing);
    float nDotL = dot(normal, incoming);
    if (abs(nDotL) <= 1.0e-8) return lobes;
    float tTrans = 0.5 * clamp(material.transmissionWeight, 0.0, 1.0);
    float diffuseScale = (nDotL > 0.0 ? 1.0 - tTrans : tTrans) / LUMINA_BSDF_PI;
    lobes.diffusePdf = diffuseScale * abs(nDotL);
    lobes.diffuse = material.diffuseAlbedo * (clamp(material.diffuseWeight, 0.0, 1.0) * diffuseScale);
    if (luminaLuminance(material.specularF0) <= 1.0e-8) return lobes;

    if (tTrans > 0.0) {
        float diffuseCosine = min(abs(nDotV), abs(nDotL));
        lobes.diffuse *= vec3(1.0) - luminaSchlickFresnel(material.specularF0, diffuseCosine);
    }
    if (nDotL < 0.0) return lobes;

    vec3 h = outgoing + incoming;
    float hLen2 = dot(h, h);
    if (hLen2 < 1.0e-12) return lobes;
    h *= inversesqrt(hLen2);
    float vDotH = dot(outgoing, h);
    if (tTrans == 0.0) {
        lobes.diffuse *= vec3(1.0) - luminaSchlickFresnel(material.specularF0, vDotH);
    }
    if (nDotV <= 0.0) return lobes;

    float alpha = luminaClampRoughness(material.linearRoughness);
    float fresnelCosine = tTrans > 0.0 ? max(vDotH, max(nDotV, nDotL)) : vDotH;
    vec3 fresnel = luminaSchlickFresnel(material.specularF0, fresnelCosine);
    lobes.specularPdf = 0.5 * luminaGgxD(normal, h, alpha) / luminaSmithDenominator(nDotV, alpha);
    lobes.specular = fresnel * (2.0 * lobes.specularPdf / luminaSmithDenominator(nDotL, alpha));
    return lobes;
}

float luminaBsdfMixturePdf(LuminaSurface material, float nDotV, LuminaBsdfLobes lobes) {
    if (luminaExactDelta(material) || (luminaLuminance(material.specularF0) <= 1.0e-8
        && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1.0e-8)) return 0.0;

    float pDiffuse = luminaDiffuseSpecularMix(material, nDotV);
    return pDiffuse * lobes.diffusePdf + (1.0 - pDiffuse) * lobes.specularPdf;
}

vec3 luminaEvaluateBsdf(LuminaSurface material, vec3 normal, vec3 outgoing, vec3 incoming) {
    LuminaBsdfLobes lobes = luminaEvaluateBsdfLobes(material, normal, outgoing, incoming);
    return lobes.diffuse + lobes.specular;
}

vec3 luminaEvaluateBsdfAndPdf(LuminaSurface material, vec3 normal, vec3 outgoing, vec3 incoming, out float pdf) {
    LuminaBsdfLobes lobes = luminaEvaluateBsdfLobes(material, normal, outgoing, incoming);
    pdf = luminaBsdfMixturePdf(material, dot(normal, outgoing), lobes);
    return lobes.diffuse + lobes.specular;
}

float luminaBsdfPdf(LuminaSurface material, vec3 normal, vec3 outgoing, vec3 incoming) {
    LuminaBsdfLobes lobes = luminaEvaluateBsdfLobes(material, normal, outgoing, incoming);
    return luminaBsdfMixturePdf(material, dot(normal, outgoing), lobes);
}

#ifndef LUMINA_INV_PI
#define LUMINA_INV_PI (1.0 / 3.14159265359)
#endif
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
    if (luminaExactDelta(material) ||
        (luminaLuminance(material.specularF0) <= 1e-8 && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight <= 1e-8)) {
        return LuminaBsdfVertex(nDotV, 0.0, 0.0, 0.0, 0.0, 0.0);
    }
    float pDiffuse = luminaDiffuseSpecularMix(material, nDotV);
    float alpha = luminaClampRoughness(material.linearRoughness);
    float a2 = alpha * alpha;
    float specPdfScale = nDotV > 0.0 ? (1.0 - pDiffuse) * 0.5 / luminaSmithDenominator(nDotV, alpha) : 0.0;
    return LuminaBsdfVertex(nDotV, pDiffuse, alpha, a2, specPdfScale, tTrans);
}

float luminaBsdfPdfPrepared(LuminaBsdfVertex v, vec3 normal, vec3 outgoing, vec3 incoming) {
    float nDotL = dot(normal, incoming);
    if (abs(nDotL) <= 1.0e-8) return 0.0;
    if (nDotL < -1.0e-8) {
        return v.tTrans > 0.0 ? v.pDiffuse * v.tTrans * (-nDotL) * LUMINA_INV_PI : 0.0;
    }
    float diffPdf = (1.0 - v.tTrans) * nDotL * LUMINA_INV_PI;
    float specPdf = 0.0;
    if (v.specPdfScale > 0.0) {
        vec3 halfVec = normalize(outgoing + incoming);
        float nDotH = max(dot(normal, halfVec), 0.0);
        if (nDotH > 0.0) {
            specPdf = luminaGgxDistribution(normal, halfVec, v.a2) * v.specPdfScale;
        }
    }
    return v.pDiffuse * diffPdf + specPdf;
}

vec3 luminaSampleDiffuseDirection(LuminaSurface material, vec3 normal, inout uint seed) {
    vec3 direction = luminaToWorld(luminaSampleCosineHemisphere(seed), normal);
    float tTrans = 0.5 * clamp(material.transmissionWeight, 0.0, 1.0);
    if (tTrans > 0.0 && luminaNextFloat(seed) < tTrans) direction -= 2.0 * dot(normal, direction) * normal;
    return direction;
}

const int LUMINA_SSS_STEPS = 4;

vec3 luminaSampleSphere(inout uint seed) {
    float z = 1.0 - 2.0 * luminaNextFloat(seed);
    float phi = 2.0 * LUMINA_BSDF_PI * luminaNextFloat(seed);
    float r = sqrt(max(1.0 - z * z, 0.0));
    return vec3(r * cos(phi), r * sin(phi), z);
}

vec3 luminaSssFaceNormal(uint face) {
    if (face == 0u) return vec3(1.0, 0.0, 0.0);
    if (face == 1u) return vec3(-1.0, 0.0, 0.0);
    if (face == 2u) return vec3(0.0, 1.0, 0.0);
    if (face == 3u) return vec3(0.0, -1.0, 0.0);
    if (face == 4u) return vec3(0.0, 0.0, 1.0);
    return vec3(0.0, 0.0, -1.0);
}

vec3 luminaClampSssExit(vec3 position, vec3 boxMin, vec3 boxMax, uint exitFace) {
    vec3 margin = min((boxMax - boxMin) * 0.25, vec3(1.0e-3));
    vec3 clamped = clamp(position, boxMin + margin, boxMax - margin);
    if (exitFace == 0u) clamped.x = boxMax.x;
    else if (exitFace == 1u) clamped.x = boxMin.x;
    else if (exitFace == 2u) clamped.y = boxMax.y;
    else if (exitFace == 3u) clamped.y = boxMin.y;
    else if (exitFace == 4u) clamped.z = boxMax.z;
    else clamped.z = boxMin.z;
    return clamped;
}

vec3 luminaSubsurfaceWalk(
    vec3 entry,
    vec3 normal,
    uint exposedMask,
    float yMinFrac,
    float yMaxFrac,
    float meanFreePath,
    inout uint seed,
    out vec3 exitNormal,
    out int scatterCount
) {
    vec3 cell = floor(entry - normal * 1.0e-3);
    vec3 boxMin = cell + vec3(0.0, yMinFrac, 0.0);
    vec3 boxMax = cell + vec3(1.0, yMaxFrac, 1.0);
    vec3 position = clamp(entry, boxMin, boxMax);
    vec3 direction = luminaToWorld(luminaSampleCosineHemisphere(seed), -normal);
    scatterCount = 0;

    for (int scatter = 0; scatter < LUMINA_SSS_STEPS; ++scatter) {
        float remaining = -log(1.0 - luminaNextFloat(seed)) * meanFreePath;
        for (int bounce = 0; bounce < 4; ++bounce) {
            float tHit = remaining;
            uint hitFace = 6u;

            if (direction.x > 1.0e-6) {
                float t = (boxMax.x - position.x) / direction.x;
                if (t < tHit) { tHit = t; hitFace = 0u; }
            } else if (direction.x < -1.0e-6) {
                float t = (boxMin.x - position.x) / direction.x;
                if (t < tHit) { tHit = t; hitFace = 1u; }
            }
            if (direction.y > 1.0e-6) {
                float t = (boxMax.y - position.y) / direction.y;
                if (t < tHit) { tHit = t; hitFace = 2u; }
            } else if (direction.y < -1.0e-6) {
                float t = (boxMin.y - position.y) / direction.y;
                if (t < tHit) { tHit = t; hitFace = 3u; }
            }
            if (direction.z > 1.0e-6) {
                float t = (boxMax.z - position.z) / direction.z;
                if (t < tHit) { tHit = t; hitFace = 4u; }
            } else if (direction.z < -1.0e-6) {
                float t = (boxMin.z - position.z) / direction.z;
                if (t < tHit) { tHit = t; hitFace = 5u; }
            }

            position = clamp(position + direction * max(tHit, 0.0), boxMin, boxMax);
            if (hitFace == 6u) {
                break;
            }
            if ((exposedMask & (1u << hitFace)) != 0u) {
                exitNormal = luminaSssFaceNormal(hitFace);
                return luminaClampSssExit(position, boxMin, boxMax, hitFace);
            }
            remaining = max(remaining - max(tHit, 0.0), 0.0);
            uint axis = hitFace >> 1u;
            if (axis == 0u) direction.x = -direction.x;
            else if (axis == 1u) direction.y = -direction.y;
            else direction.z = -direction.z;
        }
        direction = luminaSampleSphere(seed);
        scatterCount++;
    }

    uint bestFace = 0u;
    float bestDist = 1.0e30;
    float dists[6] = float[6](
        boxMax.x - position.x,
        position.x - boxMin.x,
        boxMax.y - position.y,
        position.y - boxMin.y,
        boxMax.z - position.z,
        position.z - boxMin.z
    );
    for (uint f = 0u; f < 6u; ++f) {
        if ((exposedMask & (1u << f)) != 0u && dists[f] < bestDist) {
            bestDist = dists[f];
            bestFace = f;
        }
    }
    exitNormal = luminaSssFaceNormal(bestFace);
    return luminaClampSssExit(position, boxMin, boxMax, bestFace);
}

LuminaBsdfSample luminaSampleBsdf(
    LuminaSurface material,
    vec3 normal,
    vec3 geometricNormal,
    vec3 outgoing,
    vec2 lobeProbabilities,
    bool splitLobes,
    bool allowDelta,
    inout uint seed
) {
    LuminaBsdfSample sampleValue = LuminaBsdfSample(vec3(0.0), vec3(0.0), 0.0, 0.0, false, false);
    float nDotV = dot(normal, outgoing);
    if (allowDelta && luminaExactDelta(material)) {
        if (lobeProbabilities.y <= 0.0 || nDotV <= 0.0) return sampleValue;
        sampleValue.direction = reflect(-outgoing, normal);
        float nDotL = dot(normal, sampleValue.direction);
        if (nDotL <= 1.0e-8 || dot(geometricNormal, sampleValue.direction) <= 0.0) return sampleValue;
        sampleValue.specular = true;
        sampleValue.exactDelta = true;
        sampleValue.pdf = 1.0;
        sampleValue.f = luminaSchlickFresnel(material.specularF0, nDotV) / nDotL;
        return sampleValue;
    }

    float probabilitySum = lobeProbabilities.x + lobeProbabilities.y;
    if (probabilitySum <= 0.0) return sampleValue;
    bool pickDiffuse = lobeProbabilities.x > 0.0
        && (lobeProbabilities.y == 0.0 || luminaNextFloat(seed) * probabilitySum < lobeProbabilities.x);
    if (pickDiffuse) {
        sampleValue.direction = luminaSampleDiffuseDirection(material, normal, seed);
    } else {
        float alpha = luminaClampRoughness(material.linearRoughness);
        vec3 hLocal = luminaSampleGgxVndf(luminaToLocal(outgoing, normal), alpha, seed);
        vec3 h = luminaToWorld(hLocal, normal);
        sampleValue.direction = reflect(-outgoing, h);
        if (dot(normal, sampleValue.direction) <= 1.0e-8) return sampleValue;
        sampleValue.specular = true;
    }
    if (!luminaBsdfDirectionValid(material, normal, geometricNormal, sampleValue.direction)) return sampleValue;

    LuminaBsdfLobes lobes = luminaEvaluateBsdfLobes(material, normal, outgoing, sampleValue.direction);
    vec2 lobePdf = lobeProbabilities * vec2(lobes.diffusePdf, lobes.specularPdf);
    sampleValue.misPdf = lobePdf.x + lobePdf.y;
    if (splitLobes) {
        sampleValue.pdf = pickDiffuse ? lobePdf.x : lobePdf.y;
        sampleValue.f = pickDiffuse ? lobes.diffuse : lobes.specular;
    } else {
        sampleValue.pdf = sampleValue.misPdf;
        sampleValue.f = lobes.diffuse + lobes.specular;
    }
    if (!(sampleValue.pdf > 0.0) || any(isnan(sampleValue.f)) || any(isinf(sampleValue.f))) {
        sampleValue.pdf = 0.0;
    }
    return sampleValue;
}

LuminaBsdfSample luminaSampleBsdf(LuminaSurface material, vec3 normal, vec3 geometricNormal, vec3 outgoing,
    int diffuseRemaining, int bouncesRemaining, inout uint seed) {
    float nDotV = dot(normal, outgoing);
    bool hasDiffuse = diffuseRemaining > 0 && luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight > 1.0e-8;
    bool hasSpecular = nDotV > 0.0 && luminaLuminance(material.specularF0) > 1.0e-8;
    float pDiffuse = hasDiffuse ? (hasSpecular ? luminaDiffuseSpecularMix(material, nDotV) : 1.0) : 0.0;
    float pSpecular = hasSpecular ? 1.0 - pDiffuse : 0.0;
    return luminaSampleBsdf(material, normal, geometricNormal, outgoing, vec2(pDiffuse, pSpecular),
        diffuseRemaining < bouncesRemaining, true, seed);
}

LuminaBsdfSample luminaSampleBsdf(LuminaSurface material, vec3 normal, vec3 outgoing, inout uint seed) {
    return luminaSampleBsdf(material, normal, normal, outgoing, 1, 1, seed);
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
            vec3(0.531229, 0.512357, 0.495829),
            vec3(0.944230, 0.776102, 0.373402),
            vec3(0.912298, 0.913851, 0.919681),
            vec3(0.555597, 0.554537, 0.554779),
            vec3(0.925952, 0.720902, 0.504154),
            vec3(0.632484, 0.625937, 0.641479),
            vec3(0.678849, 0.642401, 0.588410),
            vec3(0.962000, 0.949468, 0.922073)
        );
        return METALS[code - 230u];
    } else {
        return vec3(float(code) / 255.0);
    }
}
#endif

const float LUMINA_FILM_ROUGHNESS = 0.04;
const float LUMINA_FILM_F0 = 0.02;
const float LUMINA_WATER_DIFFUSE_REFLECTANCE = 0.066;

struct LuminaWetness {
    float amount;
    float coverage;
    bool submerged;
};

LuminaWetness luminaDry() {
    return LuminaWetness(0.0, 0.0, false);
}

float luminaWetHash(ivec2 cell) {
    uvec2 u = uvec2(cell & 255);
    uint h = luminaPcgHash(u.x ^ luminaPcgHash(u.y + 0x9E3779B9u));
    return float(h & 0xFFFFFFu) / 16777216.0;
}

float luminaWetValueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    ivec2 c = ivec2(i);
    float a = luminaWetHash(c);
    float b = luminaWetHash(c + ivec2(1, 0));
    float d = luminaWetHash(c + ivec2(0, 1));
    float e = luminaWetHash(c + ivec2(1, 1));
    return mix(mix(a, b, u.x), mix(d, e, u.x), u.y);
}

float luminaWetBreakup(vec3 worldPos, float height, float coverage) {
    if (coverage <= 0.0) return 0.0;
    if (coverage >= 1.0) return 1.0;
    vec2 p = worldPos.xz + vec2(worldPos.y, -worldPos.y);
    float n = 0.65 * luminaWetValueNoise(p * 0.25) + 0.35 * luminaWetValueNoise(p);
    float bias = clamp(n * 0.65 + clamp(height, 0.0, 1.0) * 0.35, 0.0, 1.0);
    return smoothstep(bias * 0.55, bias * 0.55 + 0.45, coverage);
}

vec3 luminaUnderWaterAlbedo(vec3 albedo) {
    float trapped = 1.0 - (1.0 - LUMINA_WATER_DIFFUSE_REFLECTANCE) / (LUMINA_WATER_IOR * LUMINA_WATER_IOR);
    return albedo * (1.0 - trapped) / (1.0 - trapped * albedo);
}

void luminaApplyWetness(inout LuminaHitSurface hit, vec3 n, LuminaWetness wet, float porosity, bool metal) {
    if (wet.amount <= 0.0 || wet.coverage <= 0.0) return;
    float absorbed = min(wet.amount, porosity);
    float saturation = porosity > 0.0 ? absorbed / porosity : 0.0;
    float standing = wet.submerged ? 0.0 : wet.amount - absorbed;
    float film = wet.coverage * clamp(standing / max(hit.material.linearRoughness, LUMINA_FILM_ROUGHNESS), 0.0, 1.0);
    if (!metal) {
        vec3 albedo = max(hit.material.diffuseAlbedo, vec3(0.0));
        hit.material.diffuseAlbedo = mix(albedo, luminaUnderWaterAlbedo(albedo), max(wet.coverage * saturation, film));
        hit.material.specularF0 = mix(hit.material.specularF0, max(hit.material.specularF0, vec3(LUMINA_FILM_F0)), film);
    }
    float roughness = hit.material.linearRoughness;
    if (roughness > LUMINA_FILM_ROUGHNESS) {
        float perceptual = mix(sqrt(roughness), sqrt(LUMINA_FILM_ROUGHNESS), film);
        hit.material.linearRoughness = perceptual * perceptual;
    }
    hit.shadingNormal = normalize(mix(hit.shadingNormal, n, film));
}

LuminaHitSurface luminaSurfaceFromHit(
    vec4 baseTexel,
    vec3 tint,
    vec2 uv,
    vec3 geometricNormal,
    vec3 tangent,
    float tangentHandedness,
    vec3 outgoingDirection,
    float lod,
    LuminaWetness wet,
    vec3 worldPosition,
    bool applyBreakup
) {
    vec4 normalAo;
    vec4 materialProps;
    luminaSampleMaterialLayersLod(luminaMaterialAtlas, uv, lod, normalAo, materialProps);

    vec3 n = normalize(geometricNormal);
    vec3 t = tangent - n * dot(n, tangent);
    float tLength2 = dot(t, t);
    if (tLength2 <= 1.0e-12) {
        vec3 unusedBitangent;
        luminaOrthonormalBasis(n, t, unusedBitangent);
    } else {
        t *= inversesqrt(tLength2);
    }
    vec3 b = -cross(n, t) * tangentHandedness;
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
    if (normalAo.a < 0.999) hit.material.diffuseAlbedo *= clamp(normalAo.a, 0.15, 1.0);
    bool porosityKind = (packedProperties & 128u) != 0u;
    hit.material.transmissionWeight = isWater ? 1.0 : (porosityKind ? 0.0 : float(packedProperties & 63u) / 63.0);
    hit.material.ior = surfaceIor;
    hit.atlasEmission = materialProps.g;
    float porosity = porosityKind ? float(packedProperties & 63u) / 63.0 : 0.0;
    if (isWater) wet.amount = 0.0;
    if (applyBreakup && !wet.submerged && wet.amount > 0.0) {
        wet.coverage = luminaWetBreakup(worldPosition, normalAo.b, wet.coverage);
    }
    luminaApplyWetness(hit, n, wet, porosity, metalCode >= 230u);
    return hit;
}

LuminaHitSurface luminaSurfaceFromHit(
    vec4 baseTexel, vec3 tint, vec2 uv, vec3 geometricNormal,
    vec3 tangent, float tangentHandedness, vec3 outgoingDirection, float lod
) {
    return luminaSurfaceFromHit(baseTexel, tint, uv, geometricNormal,
        tangent, tangentHandedness, outgoingDirection, lod, luminaDry(), vec3(0.0), false);
}


LuminaHitSurface luminaSurfaceFromHit(
    vec4 baseTexel, vec3 tint, vec2 uv, vec3 geometricNormal,
    vec3 tangent, float tangentHandedness, vec3 outgoingDirection
) {
    return luminaSurfaceFromHit(baseTexel, tint, uv, geometricNormal,
        tangent, tangentHandedness, outgoingDirection, 0.0);
}

#endif
