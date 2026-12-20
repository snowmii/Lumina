#ifndef LUMINA_MATERIAL_BSDF_GLSL
#define LUMINA_MATERIAL_BSDF_GLSL

#include "core/math.glsl"

const float FILM_ROUGHNESS = 0.04;
const float FILM_F0 = 0.02;
const float WATER_DIFFUSE_REFLECTANCE = 0.066;
const float THIN_SHEET_TRANSMISSION = 0.4;
const float GLOSSY_ROUGHNESS = 0.2;
const float WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0;

struct Material {
    vec3 diffuseAlbedo;
    vec3 specularF0;
    float roughness;
    float diffuseWeight;
    float transmissionWeight;
};

struct Wetness {
    float amount;
    float coverage;
};

struct BsdfLobes {
    vec3 diffuse;
    vec3 specular;
    float diffusePdf;
    float specularPdf;
};

struct BsdfSample {
    vec3 direction;
    vec3 f;
    float pdf;
    bool diffusePick;
    bool specular;
    bool exactDelta;
};

float clampRoughness(float r) {
    return clamp(r, 1.0 / (255.0 * 255.0), 1.0);
}

float smithDenominator(float x, float a) {
    float a2 = a * a;
    return x + sqrt(a2 + (1.0 - a2) * x * x);
}

bool isExactDelta(Material m) {
    return m.roughness <= 0.0 && luminance(m.diffuseAlbedo) * m.diffuseWeight <= 1.0e-8;
}

vec3 schlickFresnel(vec3 f0, float c) {
    float m = clamp(1.0 - c, 0.0, 1.0);
    float m2 = m * m;
    return f0 + (1.0 - f0) * (m2 * m2 * m);
}

vec3 sampleGgxVndf(vec3 wo, float alpha, inout uint seed) {
    vec3 wi = normalize(vec3(alpha * wo.xy, wo.z));
    float phi = 2.0 * PI * nextFloat(seed);
    float z = fma(1.0 - nextFloat(seed), 1.0 + wi.z, -wi.z);
    float sinT = sqrt(clamp(1.0 - z * z, 0.0, 1.0));
    vec3 nh = vec3(sinT * cos(phi), sinT * sin(phi), z) + wi;
    vec3 h = vec3(alpha * nh.xy, max(nh.z, 0.0));
    return dot(h, h) > 1.0e-12 ? normalize(h) : vec3(0.0, 0.0, 1.0);
}

vec3 decodeMetalF0(uint code, vec3 baseColor) {
    if (code >= 238u) return baseColor;
    if (code < 230u) return vec3(float(code) / 255.0);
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
}

float wetNoise(vec2 p) {
    ivec2 c = ivec2(floor(p));
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    uint x0 = uint(c.x & 255) * 1664525u;
    uint x1 = uint((c.x + 1) & 255) * 1664525u;
    uint y0 = uint(c.y & 255);
    uint y1 = uint((c.y + 1) & 255);
    float n0 = mix(float(pcgHash(x0 ^ y0) & 0xFFFFFFu), float(pcgHash(x1 ^ y0) & 0xFFFFFFu), u.x);
    float n1 = mix(float(pcgHash(x0 ^ y1) & 0xFFFFFFu), float(pcgHash(x1 ^ y1) & 0xFFFFFFu), u.x);
    return mix(n0, n1, u.y) * (1.0 / 16777216.0);
}

void applyWetness(
    inout Material mat, inout vec3 shadingN, vec3 geomN, Wetness wet,
    float porosity, bool metal, vec3 worldPos, float height, bool applyBreakup
) {
    if (wet.amount <= 0.0 || wet.coverage <= 0.0) return;
    float cov = wet.coverage;
    if (applyBreakup && cov < 1.0) {
        vec2 p = worldPos.xz + vec2(worldPos.y, -worldPos.y);
        float noise = 0.65 * wetNoise(p * 0.25) + 0.35 * wetNoise(p);
        float b = clamp(noise * 0.65 + clamp(height, 0.0, 1.0) * 0.35, 0.0, 1.0) * 0.55;
        cov = smoothstep(b, b + 0.45, cov);
    }
    if (cov <= 0.0) return;

    float absorbed = min(wet.amount, porosity);
    float sat = porosity > 0.0 ? absorbed / porosity : 0.0;
    float film = cov * clamp((wet.amount - absorbed) / max(mat.roughness, FILM_ROUGHNESS), 0.0, 1.0);
    if (!metal) {
        vec3 a = max(mat.diffuseAlbedo, vec3(0.0));
        float trapped = 1.0 - (1.0 - WATER_DIFFUSE_REFLECTANCE) / (WATER_IOR * WATER_IOR);
        mat.diffuseAlbedo = mix(a, a * (1.0 - trapped) / (1.0 - trapped * a), max(cov * sat, film));
        mat.specularF0 = mix(mat.specularF0, max(mat.specularF0, vec3(FILM_F0)), film);
    }
    if (mat.roughness > FILM_ROUGHNESS) {
        float p = mix(sqrt(mat.roughness), sqrt(FILM_ROUGHNESS), film);
        mat.roughness = p * p;
    }
    shadingN = normalize(mix(shadingN, geomN, film));
}

float diffuseSpecularMix(Material mat, float nDotV, bool primarySurface) {
    float diffStr = luminance(mat.diffuseAlbedo) * clamp(mat.diffuseWeight, 0.0, 1.0);
    if (nDotV <= 0.0) return diffStr > 1.0e-8 ? 1.0 : 0.0;
    if (luminance(mat.specularF0) <= 1.0e-8) return 1.0;
    if (diffStr <= 1.0e-8) return 0.0;

    float specW = luminance(schlickFresnel(mat.specularF0, nDotV));
    float diffW = diffStr * (1.0 - specW);
    float pDiff = clamp(diffW / (diffW + specW), 0.001, 0.999);
    if (!primarySurface) return pDiff;
    return min(pDiff, 1.0 - 0.5 * clamp(1.0 - clampRoughness(mat.roughness) / GLOSSY_ROUGHNESS, 0.0, 1.0));
}

bool bsdfDirectionValid(Material m, vec3 n, vec3 gn, vec3 wi) {
    float g = dot(gn, wi);
    float s = dot(n, wi);
    return s > 0.0 ? g > 0.0 : (s < 0.0 && g < 0.0 && m.transmissionWeight > 0.0);
}

BsdfLobes evalBsdfLobes(Material mat, vec3 normal, vec3 outgoing, vec3 incoming) {
    BsdfLobes lobes = BsdfLobes(vec3(0.0), vec3(0.0), 0.0, 0.0);
    float nDotV = dot(normal, outgoing);
    float nDotL = dot(normal, incoming);
    if (abs(nDotL) <= 1.0e-8) return lobes;

    float tTrans = 0.5 * clamp(mat.transmissionWeight, 0.0, 1.0);
    float diffScale = (nDotL > 0.0 ? 1.0 - tTrans : tTrans) * INV_PI;
    lobes.diffusePdf = diffScale * abs(nDotL);
    lobes.diffuse = mat.diffuseAlbedo * (clamp(mat.diffuseWeight, 0.0, 1.0) * diffScale);
    if (luminance(mat.specularF0) <= 1.0e-8) return lobes;
    if (tTrans > 0.0) lobes.diffuse *= 1.0 - schlickFresnel(mat.specularF0, min(abs(nDotV), abs(nDotL)));
    if (nDotL < 0.0) return lobes;

    vec3 h = outgoing + incoming;
    float hLen2 = dot(h, h);
    if (hLen2 < 1.0e-12) return lobes;
    h *= inversesqrt(hLen2);
    float vDotH = dot(outgoing, h);
    vec3 fresnel = schlickFresnel(mat.specularF0, tTrans > 0.0 ? max(vDotH, max(nDotV, nDotL)) : vDotH);
    if (tTrans == 0.0) lobes.diffuse *= 1.0 - fresnel;
    if (nDotV <= 0.0) return lobes;

    float alpha = clampRoughness(mat.roughness);
    float a2 = alpha * alpha;
    vec3 diff = normal - h;
    float s = min(0.5 * dot(diff, diff), 1.0);
    float d = mix(a2, 1.0, s * (2.0 - s));
    lobes.specularPdf = (0.5 * a2 / (PI * d * d)) / smithDenominator(nDotV, alpha);
    lobes.specular = fresnel * (2.0 * lobes.specularPdf / smithDenominator(nDotL, alpha));
    return lobes;
}

vec2 lobeProbabilities(Material mat, float nDotV, int diffRem, bool primarySurface) {
    bool hasDiff = diffRem > 0 && luminance(mat.diffuseAlbedo) * mat.diffuseWeight > 1.0e-8;
    bool hasSpec = nDotV > 0.0 && luminance(mat.specularF0) > 1.0e-8 && (diffRem > 0 || mat.roughness < GLOSSY_ROUGHNESS);
    float pDiff = hasDiff ? (hasSpec ? diffuseSpecularMix(mat, nDotV, primarySurface) : 1.0) : 0.0;
    return vec2(pDiff, hasSpec ? 1.0 - pDiff : 0.0);
}

vec3 evalLightScattering(
    Material mat, vec3 normal, vec3 outgoing, vec3 incoming,
    int diffRem, int bounceRem, bool primarySurface, float lightPdf, out vec2 lp, out vec3 diffuseScattering
) {
    BsdfLobes l = evalBsdfLobes(mat, normal, outgoing, incoming);
    lp = lobeProbabilities(mat, dot(normal, outgoing), diffRem, primarySurface) * vec2(l.diffusePdf, l.specularPdf);
    if (diffRem >= bounceRem) {
        float w = lightPdf / max(lightPdf + lp.x + lp.y, 1.0e-30);
        diffuseScattering = l.diffuse * w;
        return (l.diffuse + l.specular) * w;
    }
    diffuseScattering = l.diffuse * (lightPdf / max(lightPdf + lp.x, 1.0e-30));
    return diffuseScattering + l.specular * (lightPdf / max(lightPdf + lp.y, 1.0e-30));
}

BsdfSample sampleBsdf(
    Material mat, vec3 normal, vec3 geomNormal, vec3 outgoing,
    int diffRem, int bounceRem, bool primarySurface, inout uint seed
) {
    BsdfSample res = BsdfSample(vec3(0.0), vec3(0.0), 0.0, false, false, false);
    float nDotV = dot(normal, outgoing);
    vec2 prob = lobeProbabilities(mat, nDotV, diffRem, primarySurface);
    if (isExactDelta(mat)) {
        vec3 dir = reflect(-outgoing, normal);
        float nDotL = dot(normal, dir);
        if (prob.y > 0.0 && nDotL > 1.0e-8 && dot(geomNormal, dir) > 0.0) {
            return BsdfSample(dir, schlickFresnel(mat.specularF0, nDotV) / nDotL, 1.0, false, true, true);
        }
        return res;
    }
    if (prob.x + prob.y <= 0.0) return res;

    vec3 t, b;
    orthonormalBasis(normal, t, b);
    bool pickDiff = prob.x > 0.0 && (prob.y == 0.0 || nextFloat(seed) * (prob.x + prob.y) < prob.x);
    res.diffusePick = pickDiff;
    if (pickDiff) {
        float u1 = nextFloat(seed);
        float phi = 2.0 * PI * nextFloat(seed);
        float r = sqrt(u1);
        res.direction = normalize(t * (r * cos(phi)) + b * (r * sin(phi)) + normal * sqrt(max(1.0 - u1, 0.0)));
        float tTrans = 0.5 * clamp(mat.transmissionWeight, 0.0, 1.0);
        if (tTrans > 0.0 && nextFloat(seed) < tTrans) res.direction -= 2.0 * dot(normal, res.direction) * normal;
    } else {
        vec3 hL = sampleGgxVndf(vec3(dot(outgoing, t), dot(outgoing, b), nDotV), clampRoughness(mat.roughness), seed);
        res.direction = reflect(-outgoing, normalize(t * hL.x + b * hL.y + normal * hL.z));
        if (dot(normal, res.direction) <= 1.0e-8) return res;
        res.specular = true;
    }
    if (!bsdfDirectionValid(mat, normal, geomNormal, res.direction)) return res;

    BsdfLobes l = evalBsdfLobes(mat, normal, outgoing, res.direction);
    vec2 lp = prob * vec2(l.diffusePdf, l.specularPdf);
    bool split = diffRem < bounceRem;
    res.pdf = split ? (pickDiff ? lp.x : lp.y) : (lp.x + lp.y);
    res.f = split ? (pickDiff ? l.diffuse : l.specular) : (l.diffuse + l.specular);
    if (!(res.pdf > 0.0) || !finiteVec3(res.f)) res.pdf = 0.0;
    return res;
}

bool survivesRussianRoulette(bool enabled, inout vec3 tp, inout uint seed) {
    float s = max(max(tp.r, tp.g), tp.b);
    float surv = max(s, 0.05);
    if (!enabled || s >= 1.0) return true;
    if (nextFloat(seed) >= surv) return false;
    tp /= surv;
    return true;
}

#endif
