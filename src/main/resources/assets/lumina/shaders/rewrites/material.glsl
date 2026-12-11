#ifndef LUMINA_REWRITE_MATERIAL_GLSL
#define LUMINA_REWRITE_MATERIAL_GLSL

// BSDF tuning constants: thin water film roughness/F0, water diffuse reflectance, thin sheet transmission, glossy cutoff.
const float BSDF_PI = 3.14159265359;
const float RAY_ORIGIN_EPSILON = 0.0001;
const float SPECULAR_SKY_DISTANCE = 65504.0;
const float BSDF_INV_PI = 1.0 / 3.14159265359;
const float FILM_ROUGHNESS = 0.04;
const float FILM_F0 = 0.02;
const float WATER_DIFFUSE_REFLECTANCE = 0.066;
const float THIN_SHEET_TRANSMISSION = 0.4;
const float GLOSSY_ROUGHNESS = 0.2;

// Water index of refraction (about 1.33).
const float WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0;

// Surface description: albedo, specular F0, roughness (alpha), and diffuse/transmission lobe weights.
struct Material {
    vec3 diffuseAlbedo;
    vec3 specularF0;
    float roughness;
    float diffuseWeight;
    float transmissionWeight;
};

// Wetness state at a surface: water amount, coverage fraction and whether submerged.
struct Wetness {
    float amount;
    float coverage;
    bool submerged;
};

// Evaluated lobes: diffuse and specular reflectance values with their sampling pdfs.
struct BsdfLobes {
    vec3 diffuse;
    vec3 specular;
    float diffusePdf;
    float specularPdf;
};

// A sampled direction with its BSDF value, pdf, and lobe type flags.
struct BsdfSample {
    vec3 direction;
    vec3 f;
    float pdf;
    bool specular;
    bool exactDelta;
};

// PCG random number generator and per-pixel seeding; nextFloat yields 24-bit uniform floats in [0,1).
uint pcg32(inout uint state) {
    state = state * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

uint pcgHash(uint seed) {
    return pcg32(seed);
}

uint pixelSeed(uvec2 pixel, uint rowWidth, uint frame, uint pass) {
    return pcgHash((pixel.y * rowWidth + pixel.x) ^ pcgHash(frame ^ pass));
}

float nextFloat(inout uint seed) {
    return float(pcg32(seed) >> 8u) * (1.0 / 16777216.0);
}

// Rec.709 luminance.
float luminance(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// Keep alpha at least one 8-bit step above zero to avoid degenerate GGX.
float clampRoughness(float r) {
    return clamp(r, 1.0 / (255.0 * 255.0), 1.0);
}

// Branchless orthonormal basis from a unit normal (Duff et al.).
void orthonormalBasis(vec3 n, out vec3 t, out vec3 b) {
    float s = n.z >= 0.0 ? 1.0 : -1.0;
    float a = -1.0 / (s + n.z);
    float c = n.x * n.y * a;
    t = vec3(1.0 + s * n.x * n.x * a, s * c, -s * n.x);
    b = vec3(c, s + n.y * n.y * a, -n.y);
}

// Cosine-weighted hemisphere sample in local space (z up); pdf = cos/pi.
vec3 sampleCosineHemisphere(inout uint seed) {
    float u1 = nextFloat(seed);
    float u2 = nextFloat(seed);
    float r = sqrt(u1);
    float phi = 2.0 * BSDF_PI * u2;
    return vec3(r * cos(phi), r * sin(phi), sqrt(max(1.0 - u1, 0.0)));
}

// Sample GGX visible normals (Heitz): stretch view, sample a warped disk, unstretch.
vec3 sampleGgxVndf(vec3 wo, float alpha, inout uint seed) {
    float u1 = nextFloat(seed);
    float u2 = nextFloat(seed);
    vec3 vh = normalize(vec3(alpha * wo.x, alpha * wo.y, wo.z));
    float lensq = vh.x * vh.x + vh.y * vh.y;
    vec3 t1 = lensq > 0.0 ? vec3(-vh.y, vh.x, 0.0) * inversesqrt(lensq) : vec3(1.0, 0.0, 0.0);
    vec3 t2 = cross(vh, t1);
    float r = sqrt(u1);
    float phi = 2.0 * BSDF_PI * u2;
    float t1Len = r * cos(phi);
    float t2Len = r * sin(phi);
    float s = 0.5 * (1.0 + vh.z);
    t2Len = (1.0 - s) * sqrt(max(1.0 - t1Len * t1Len, 0.0)) + s * t2Len;
    vec3 nh = t1 * t1Len + t2 * t2Len + vh * sqrt(max(1.0 - t1Len * t1Len - t2Len * t2Len, 0.0));
    return normalize(vec3(alpha * nh.x, alpha * nh.y, max(nh.z, 0.0)));
}

// Schlick Fresnel approximation.
vec3 schlickFresnel(vec3 f0, float cosTheta) {
    float m = clamp(1.0 - cosTheta, 0.0, 1.0);
    float m2 = m * m;
    return f0 + (vec3(1.0) - f0) * (m2 * m2 * m);
}

// Decode an 8-bit F0 code: 230..237 are named metals, 238+ uses the base color, below is grey F0.
vec3 decodeMetalF0(uint code, vec3 baseColor) {
    if (code >= 238u) return baseColor;
    if (code >= 230u) {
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
    return vec3(float(code) / 255.0);
}

// Wetness breakup: tiled hash and smooth value noise, two octaves, biased by height; coverage smoothsteps against the noise.
float wetHash(ivec2 cell) {
    uvec2 u = uvec2(cell & 255);
    return float(pcgHash(u.x ^ pcgHash(u.y + 0x9E3779B9u)) & 0xFFFFFFu) / 16777216.0;
}

float wetValueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    ivec2 c = ivec2(i);
    return mix(
        mix(wetHash(c), wetHash(c + ivec2(1, 0)), u.x),
        mix(wetHash(c + ivec2(0, 1)), wetHash(c + ivec2(1, 1)), u.x),
        u.y
    );
}

float wetBreakup(vec3 worldPos, float height, float coverage) {
    if (coverage <= 0.0) return 0.0;
    if (coverage >= 1.0) return 1.0;
    vec2 p = worldPos.xz + vec2(worldPos.y, -worldPos.y);
    float n = 0.65 * wetValueNoise(p * 0.25) + 0.35 * wetValueNoise(p);
    float bias = clamp(n * 0.65 + clamp(height, 0.0, 1.0) * 0.35, 0.0, 1.0);
    return smoothstep(bias * 0.55, bias * 0.55 + 0.45, coverage);
}

// Wet surfaces darken: light is trapped by internal reflection at the water boundary (Lekner-Dorf style).
vec3 underWaterAlbedo(vec3 albedo) {
    float trapped = 1.0 - (1.0 - WATER_DIFFUSE_REFLECTANCE) / (WATER_IOR * WATER_IOR);
    return albedo * (1.0 - trapped) / (1.0 - trapped * albedo);
}

// Apply rain/submersion: absorbed water darkens porous albedo, standing water forms a smooth film raising F0, lowering roughness and flattening the normal.
void applyWetness(
    inout Material mat,
    inout vec3 shadingNormal,
    vec3 geomNormal,
    Wetness wet,
    float porosity,
    bool metal,
    vec3 worldPos,
    float height,
    bool applyBreakup
) {
    if (wet.amount <= 0.0 || wet.coverage <= 0.0) return;
    float cov = applyBreakup && !wet.submerged ? wetBreakup(worldPos, height, wet.coverage) : wet.coverage;
    if (cov <= 0.0) return;
    float absorbed = min(wet.amount, porosity);
    float saturation = porosity > 0.0 ? absorbed / porosity : 0.0;
    float standing = wet.submerged ? 0.0 : wet.amount - absorbed;
    float film = cov * clamp(standing / max(mat.roughness, FILM_ROUGHNESS), 0.0, 1.0);
    if (!metal) {
        vec3 albedo = max(mat.diffuseAlbedo, vec3(0.0));
        mat.diffuseAlbedo = mix(albedo, underWaterAlbedo(albedo), max(cov * saturation, film));
        mat.specularF0 = mix(mat.specularF0, max(mat.specularF0, vec3(FILM_F0)), film);
    }
    if (mat.roughness > FILM_ROUGHNESS) {
        float perceptual = mix(sqrt(mat.roughness), sqrt(FILM_ROUGHNESS), film);
        mat.roughness = perceptual * perceptual;
    }
    shadingNormal = normalize(mix(shadingNormal, geomNormal, film));
}

// GGX normal distribution; sin^2 computed from the vector difference for precision near the normal.
float ggxDistribution(vec3 normal, vec3 h, float alpha) {
    float a2 = alpha * alpha;
    vec3 diff = normal - h;
    float oneMinusCos = min(0.5 * dot(diff, diff), 1.0);
    float sin2 = oneMinusCos * (2.0 - oneMinusCos);
    float d = sin2 + a2 * (1.0 - sin2);
    return a2 / (BSDF_PI * d * d);
}

// Smith G1 term denominator used for the height-correlated visibility.
float smithDenominator(float nDotX, float alpha) {
    float a2 = alpha * alpha;
    return nDotX + sqrt(a2 + (1.0 - a2) * nDotX * nDotX);
}

// Perfect mirror: zero roughness and no diffuse. Such materials are sampled deterministically.
bool isExactDelta(Material mat) {
    return mat.roughness <= 0.0 && luminance(mat.diffuseAlbedo) * mat.diffuseWeight <= 1.0e-8;
}

// Probability of choosing the diffuse lobe, proportional to diffuse vs Fresnel-weighted specular energy; primary smooth surfaces favour specular.
float diffuseSpecularMix(Material mat, float nDotV, bool primarySurface) {
    float diffStr = luminance(mat.diffuseAlbedo) * clamp(mat.diffuseWeight, 0.0, 1.0);
    if (nDotV <= 0.0) return diffStr > 1.0e-8 ? 1.0 : 0.0;
    if (luminance(mat.specularF0) <= 1.0e-8) return 1.0;
    if (diffStr <= 1.0e-8) return 0.0;
    float specW = luminance(schlickFresnel(mat.specularF0, nDotV));
    float diffW = diffStr * (1.0 - specW);
    float pDiff = clamp(diffW / (diffW + specW), 0.001, 0.999);
    if (!primarySurface) return pDiff;
    float smoothFactor = clamp(1.0 - clampRoughness(mat.roughness) / GLOSSY_ROUGHNESS, 0.0, 1.0);
    return min(pDiff, 1.0 - 0.5 * smoothFactor);
}

// Reject directions on the wrong side of the geometric surface; transmission is allowed only with a transmission weight.
bool bsdfDirectionValid(Material mat, vec3 normal, vec3 geomNormal, vec3 incoming) {
    float gCos = dot(geomNormal, incoming);
    float sCos = dot(normal, incoming);
    if (sCos > 0.0) return gCos > 0.0;
    return sCos < 0.0 && gCos < 0.0 && mat.transmissionWeight > 0.0;
}

// Evaluate diffuse (Lambert, split by transmission, attenuated by Fresnel) and GGX specular lobes plus their pdfs for a direction pair.
BsdfLobes evalBsdfLobes(Material mat, vec3 normal, vec3 outgoing, vec3 incoming) {
    BsdfLobes lobes = BsdfLobes(vec3(0.0), vec3(0.0), 0.0, 0.0);
    float nDotV = dot(normal, outgoing);
    float nDotL = dot(normal, incoming);
    if (abs(nDotL) <= 1.0e-8) return lobes;

    float tTrans = 0.5 * clamp(mat.transmissionWeight, 0.0, 1.0);
    float diffuseScale = (nDotL > 0.0 ? 1.0 - tTrans : tTrans) * BSDF_INV_PI;
    lobes.diffusePdf = diffuseScale * abs(nDotL);
    lobes.diffuse = mat.diffuseAlbedo * (clamp(mat.diffuseWeight, 0.0, 1.0) * diffuseScale);
    if (luminance(mat.specularF0) <= 1.0e-8) return lobes;

    if (tTrans > 0.0) {
        lobes.diffuse *= vec3(1.0) - schlickFresnel(mat.specularF0, min(abs(nDotV), abs(nDotL)));
    }
    if (nDotL < 0.0) return lobes;

    vec3 h = outgoing + incoming;
    float hLen2 = dot(h, h);
    if (hLen2 < 1.0e-12) return lobes;
    h *= inversesqrt(hLen2);
    float vDotH = dot(outgoing, h);
    if (tTrans == 0.0) {
        lobes.diffuse *= vec3(1.0) - schlickFresnel(mat.specularF0, vDotH);
    }
    if (nDotV <= 0.0) return lobes;

    float alpha = clampRoughness(mat.roughness);
    float fresnelCos = tTrans > 0.0 ? max(vDotH, max(nDotV, nDotL)) : vDotH;
    vec3 fresnel = schlickFresnel(mat.specularF0, fresnelCos);
    lobes.specularPdf = 0.5 * ggxDistribution(normal, h, alpha) / smithDenominator(nDotV, alpha);
    lobes.specular = fresnel * (2.0 * lobes.specularPdf / smithDenominator(nDotL, alpha));
    return lobes;
}

// Probabilities (diffuse, specular) of choosing each lobe; they sum to 1, or to 0 when neither lobe can be sampled.
vec2 lobeProbabilities(Material mat, float nDotV, int diffuseRemaining, bool primarySurface) {
    bool hasDiff = diffuseRemaining > 0 && luminance(mat.diffuseAlbedo) * mat.diffuseWeight > 1.0e-8;
    bool hasSpec = nDotV > 0.0 && luminance(mat.specularF0) > 1.0e-8
        && (diffuseRemaining > 0 || mat.roughness < GLOSSY_ROUGHNESS);
    float pDiff = hasDiff ? (hasSpec ? diffuseSpecularMix(mat, nDotV, primarySurface) : 1.0) : 0.0;
    return vec2(pDiff, hasSpec ? 1.0 - pDiff : 0.0);
}

// Density with which sampleBsdf would have produced this direction, per technique: x covers both lobes (one
// combined technique) when diffuse bounces remain for the whole path, otherwise each lobe is its own technique.
struct BsdfDensity {
    vec2 lobe;
    bool combined;
};

BsdfDensity bsdfDensity(
    Material mat, vec3 normal, vec3 outgoing, vec3 incoming, int diffuseRemaining, int bouncesRemaining,
    bool primarySurface, out BsdfLobes lobes
) {
    lobes = evalBsdfLobes(mat, normal, outgoing, incoming);
    vec2 prob = lobeProbabilities(mat, dot(normal, outgoing), diffuseRemaining, primarySurface);
    return BsdfDensity(prob * vec2(lobes.diffusePdf, lobes.specularPdf), diffuseRemaining >= bouncesRemaining);
}

float bsdfDensityTotal(BsdfDensity density) {
    return density.lobe.x + density.lobe.y;
}

// BSDF value toward a sampled light, balance-weighted against sampleBsdf reaching the same light with density lightPdf.
vec3 lightScattering(BsdfLobes lobes, BsdfDensity density, float lightPdf) {
    if (density.combined) {
        return (lobes.diffuse + lobes.specular) * (lightPdf / max(lightPdf + bsdfDensityTotal(density), 1.0e-30));
    }
    return lobes.diffuse * (lightPdf / max(lightPdf + density.lobe.x, 1.0e-30))
        + lobes.specular * (lightPdf / max(lightPdf + density.lobe.y, 1.0e-30));
}

// Choose a lobe by probability, sample a direction from it, and return the value and pdf (one-lobe or combined depending on remaining diffuse bounces).
BsdfSample sampleBsdf(
    Material mat,
    vec3 normal,
    vec3 geomNormal,
    vec3 outgoing,
    int diffuseRemaining,
    int bouncesRemaining,
    bool primarySurface,
    inout uint seed
) {
    BsdfSample res = BsdfSample(vec3(0.0), vec3(0.0), 0.0, false, false);
    float nDotV = dot(normal, outgoing);
    vec2 lobeProb = lobeProbabilities(mat, nDotV, diffuseRemaining, primarySurface);
    float pDiff = lobeProb.x;
    float pSpec = lobeProb.y;

    if (isExactDelta(mat)) {
        if (pSpec <= 0.0) return res;
        res.direction = reflect(-outgoing, normal);
        float nDotL = dot(normal, res.direction);
        if (nDotL <= 1.0e-8 || dot(geomNormal, res.direction) <= 0.0) return res;
        res.specular = true;
        res.exactDelta = true;
        res.pdf = 1.0;
        res.f = schlickFresnel(mat.specularF0, nDotV) / nDotL;
        return res;
    }

    float probSum = pDiff + pSpec;
    if (probSum <= 0.0) return res;

    vec3 t, b;
    orthonormalBasis(normal, t, b);

    bool pickDiff = pDiff > 0.0 && (pSpec == 0.0 || nextFloat(seed) * probSum < pDiff);
    if (pickDiff) {
        vec3 local = sampleCosineHemisphere(seed);
        res.direction = normalize(t * local.x + b * local.y + normal * local.z);
        float tTrans = 0.5 * clamp(mat.transmissionWeight, 0.0, 1.0);
        if (tTrans > 0.0 && nextFloat(seed) < tTrans) {
            res.direction -= 2.0 * dot(normal, res.direction) * normal;
        }
    } else {
        float alpha = clampRoughness(mat.roughness);
        vec3 woLocal = vec3(dot(outgoing, t), dot(outgoing, b), nDotV);
        vec3 hLocal = sampleGgxVndf(woLocal, alpha, seed);
        vec3 h = normalize(t * hLocal.x + b * hLocal.y + normal * hLocal.z);
        res.direction = reflect(-outgoing, h);
        if (dot(normal, res.direction) <= 1.0e-8) return res;
        res.specular = true;
    }
    if (!bsdfDirectionValid(mat, normal, geomNormal, res.direction)) return res;

    BsdfLobes lobes = evalBsdfLobes(mat, normal, outgoing, res.direction);
    vec2 lobePdf = vec2(pDiff, pSpec) * vec2(lobes.diffusePdf, lobes.specularPdf);
    if (diffuseRemaining < bouncesRemaining) {
        res.pdf = pickDiff ? lobePdf.x : lobePdf.y;
        res.f = pickDiff ? lobes.diffuse : lobes.specular;
    } else {
        res.pdf = lobePdf.x + lobePdf.y;
        res.f = lobes.diffuse + lobes.specular;
    }
    if (!(res.pdf > 0.0) || any(isnan(res.f)) || any(isinf(res.f))) {
        res.pdf = 0.0;
    }
    return res;
}

// Russian roulette on the brightest throughput channel; survivors are reweighted by 1/survival.
bool survivesRussianRoulette(bool enabled, inout vec3 throughput, inout uint seed) {
    float strength = max(max(throughput.r, throughput.g), throughput.b);
    if (!enabled || strength >= 1.0) return true;
    float survival = max(strength, 0.05);
    if (nextFloat(seed) >= survival) return false;
    throughput *= 1.0 / survival;
    return true;
}

#endif