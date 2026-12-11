#ifndef LUMINA_REWRITE_PATH_SHADING_GLSL
#define LUMINA_REWRITE_PATH_SHADING_GLSL

#include "step_timing.glsl"
#include "common.glsl"
#include "material.glsl"
#include "scene_query.glsl"
#include "dielectric.glsl"
#include "world_grid.glsl"

// Running mean of final radiance per pixel, used for reference (accumulated) rendering.
layout(std430, set = 0, binding = 13) buffer ReferenceStorage {
    vec4 referenceMean[];
};

// Precomputed sky radiance table (size header, then texels, then sun/moon transmittance).
layout(std430, set = 0, binding = 22) readonly buffer SkyCache {
    ivec4 skyCacheSize;
    vec4 skyCacheRadiance[];
};

// Sky/ground parameters: horizon sits slightly below y=0; moon disk radiance is a fixed bluish tint.
const float HORIZON_OFFSET = -0.07;
const vec3 GROUND_ALBEDO = vec3(0.25, 0.28, 0.22);
const vec3 MOON_DISK_RADIANCE = 20.0 * vec3(0.85, 0.92, 1.1);

const uint NO_MATERIAL_TEXTURE = 0xFFFFFFFFu;

// Fully decoded hit surface used for shading and guide output.
struct Surface {
    vec3 position;
    vec3 geometricNormal;
    vec3 shadingNormal;
    vec3 outgoing;
    Material material;
    vec3 emission;
    bool submerged;
};

// Snaps a carved relief position back onto the block face plane and offsets it so the ray leaves the relief volume.
vec3 reliefExitOrigin(vec3 carvedPosition, vec3 faceNormal) {
    float height = dot(carvedPosition, faceNormal);
    float faceHeight = round(height + 0.5 * MAX_RELIEF_DEPTH);
    return offsetRayOrigin(carvedPosition + faceNormal * (faceHeight - height), faceNormal, faceNormal);
}

// Keeps a perturbed normal facing the viewer: falls back or blends toward the geometric normal when the normal map points away from the eye.
vec3 orientNormalToView(vec3 normal, vec3 geomNormal, vec3 outgoing) {
    if (dot(normal, geomNormal) < -1.0e-5) return geomNormal;
    float nDotVg = dot(geomNormal, outgoing);
    if (nDotVg <= 1.0e-4) return normal;
    float minCos = min(0.02, 0.5 * nDotVg);
    float nDotV = dot(normal, outgoing);
    if (nDotV >= minCos) return normal;
    float blend = clamp((minCos - nDotV) / max(nDotVg - nDotV, 1.0e-5), 0.0, 1.0);
    return normalize(mix(normal, geomNormal, blend));
}

// Sky dome radiance for a direction: bilinear lookup in the sky cache parameterised by azimuth relative to the sun (u) and sqrt-warped elevation (v), darkened below the horizon.
vec3 skyEnvironment(vec3 dir) {
    vec3 rd = normalize(dir);
    vec3 sunDir = sunDirection.xyz;
    float horizontal = length(rd.xz);
    float sunHorizontal = length(sunDir.xz);
    float relativeCos = (horizontal > 1.0e-5 && sunHorizontal > 1.0e-5)
        ? dot(rd.xz, sunDir.xz) / (horizontal * sunHorizontal) : 1.0;
    float halfPi = 0.5 * BSDF_PI;
    float u = acos(clamp(relativeCos, -1.0, 1.0)) * BSDF_INV_PI;
    float elevation = horizontal < 1.0e-5 ? halfPi : asin(clamp(rd.y, -1.0, 1.0));
    float effElevation = clamp(elevation - HORIZON_OFFSET, 0.0, halfPi - HORIZON_OFFSET);
    float v = sqrt(effElevation / (halfPi - HORIZON_OFFSET));
    vec2 coord = vec2(u, v) * vec2(skyCacheSize.xy - 1);
    ivec2 lo = ivec2(floor(coord));
    ivec2 hi = min(lo + 1, skyCacheSize.xy - 1);
    vec2 w = fract(coord);
    vec3 low = mix(skyCacheRadiance[lo.y * skyCacheSize.x + lo.x].rgb,
        skyCacheRadiance[lo.y * skyCacheSize.x + hi.x].rgb, w.x);
    vec3 high = mix(skyCacheRadiance[hi.y * skyCacheSize.x + lo.x].rgb,
        skyCacheRadiance[hi.y * skyCacheSize.x + hi.x].rgb, w.x);
    vec3 sky = mix(low, high, w.y);

    float groundEff = rd.y - HORIZON_OFFSET;
    if (groundEff < 0.0) {
        float t = clamp(-groundEff / 0.6, 0.0, 1.0);
        sky = mix(sky, sky * mix(vec3(1.0), GROUND_ALBEDO * 1.5, 0.5) * 0.25, t * t * (3.0 - 2.0 * t));
    }
    return sky;
}

float horizonFadeOf(vec3 dir) {
    return smoothstep(HORIZON_OFFSET - 0.002, HORIZON_OFFSET + 0.002, normalize(dir).y);
}

float sunDiskSolidAngle() {
    float sinHalf = sin(0.5 * celestialParams.z);
    return max(4.0 * BSDF_PI * sinHalf * sinHalf, 1.0e-7);
}

// Analytic sun disk with limb darkening; zero outside the disk.
vec3 sunRadiance(vec3 dir) {
    float diskRadius = celestialParams.z;
    float sunIntensity = celestialParams.x;
    float cosDisk = cos(diskRadius);
    float cosSun = dot(normalize(dir), normalize(sunDirection.xyz));
    float fade = horizonFadeOf(dir);
    if (diskRadius <= 1.0e-5 || sunIntensity <= 1.0e-5 || fade <= 0.0 || cosSun < cosDisk) return vec3(0.0);
    float sin2Max = max(1.0 - cosDisk * cosDisk, 1.0e-8);
    float sin2 = max(0.0, 1.0 - cosSun * cosSun);
    float limb = 0.4 + 0.6 * sqrt(max(0.0, 1.0 - sin2 / sin2Max));
    vec3 sunTrans = skyCacheRadiance[skyCacheSize.x * skyCacheSize.y].rgb;
    return sunTrans * (sunIntensity * fade * limb) / (sunDiskSolidAngle() * 0.8);
}

vec3 moonRadiance(vec3 dir) {
    float diskRadius = celestialParams.z;
    float moonIntensity = celestialParams.y;
    float fade = horizonFadeOf(dir);
    float cosMoon = -dot(normalize(dir), normalize(sunDirection.xyz));
    if (diskRadius <= 1.0e-5 || moonIntensity <= 1.0e-5 || fade <= 0.0 || cosMoon < cos(diskRadius)) return vec3(0.0);
    vec3 moonTrans = skyCacheRadiance[skyCacheSize.x * skyCacheSize.y + 1].rgb;
    return moonTrans * (moonIntensity * fade) * MOON_DISK_RADIANCE;
}

vec3 sampleSky(vec3 dir) {
    return skyEnvironment(dir) + sunRadiance(dir) + moonRadiance(dir);
}

// Picks which material texture pair applies: 0 = block atlas, NO_MATERIAL_TEXTURE = none, otherwise index of the per-feature material texture.
uint resolveMaterialTexture(GeometryInfo geom, uint recordFlags) {
    if ((geom.flags & GEOM_INDEXED_TEXTURE) == 0u) return 0u;
    uint texIndex = recordFlags >> TRI_FEATURE_TEXTURE_SHIFT;
    uint matFlags = featureMaterialFlags(geom, recordFlags);
    if ((matFlags & GEOM_MATERIAL_TEXTURES) != 0u) return texIndex + 1u;
    if (texIndex == 0u && (matFlags & (GEOM_PARTICLE | GEOM_GRAYSCALE)) == 0u) return 0u;
    return NO_MATERIAL_TEXTURE;
}

float blockMipLod(
    vec2 uvMin, vec2 uvMax, vec2 blockAtlasSize, float maxBlockLod, vec3 normal, vec3 dir, float footprint, float bias
) {
    vec2 regionTexels = (uvMax - uvMin) * blockAtlasSize;
    float density = max(max(regionTexels.x, regionTexels.y), 16.0);
    float texels = footprint * density / sqrt(max(abs(dot(normal, dir)), 0.05));
    return clamp(log2(max(texels, 1.0)) + bias, 0.0, maxBlockLod);
}

// Clamps UV inwards by half a texel of the chosen mip so filtering does not bleed from neighbouring atlas tiles.
vec2 insetToMip(vec2 uv, vec2 uvMin, vec2 uvMax, float lod, vec2 invBlockAtlasSize) {
    vec2 inset = min(vec2(0.5 * exp2(floor(lod))) * invBlockAtlasSize, (uvMax - uvMin) * 0.5);
    return clamp(uv, uvMin + inset, uvMax - inset);
}

// Combines atlas emission and emitter light level; atlas value ~1 means "use emitter level" directly.
float emissionStrengthOf(float atlasEmission, float emitterLevel, float blockLightScale) {
    float combined = atlasEmission > (254.5 / 255.0)
        ? max(emitterLevel, 0.0)
        : (emitterLevel > 0.0 ? emitterLevel : 1.0) * atlasEmission * (255.0 / 254.0);
    return combined * blockLightScale;
}

// Cheap decode of just the emitted radiance at a hit (used on the last bounce, where no scattering is needed).
#ifdef LUMINA_BOUNCE_SHADING
vec3 decodeEmissionOnly(
    GeometryInfo geom,
    uint prim,
    vec2 bary,
    vec3 dir,
    float footprint,
    vec2 blockAtlasSize,
    float maxBlockLod,
    MaterialAtlasInfo matAtlas,
    bool texelCentre,
    out bool submerged
) {
    TriangleRecord rec = loadTriangleRecord(geom, prim);
    uint flags = rec.uvFlags.w;
    bool isFeature = (geom.flags & GEOM_INDEXED_TEXTURE) != 0u;
    submerged = !isFeature && (flags & TRI_FLAG_SUBMERGED) != 0u;
    float blockLightScale = max(cameraOffset.w, 0.0);
    if (blockLightScale <= 0.0) return vec3(0.0);

    uint matTex = resolveMaterialTexture(geom, flags);
    float emitterLevel = unpackHalf2x16(rec.frame.w).x;
    if (matTex == NO_MATERIAL_TEXTURE && emitterLevel <= 0.0) return vec3(0.0);

    vec2 uv0 = decodeRecordUv(rec.uvFlags.x);
    vec2 uv1 = decodeRecordUv(rec.uvFlags.y);
    vec2 uv2 = decodeRecordUv(rec.uvFlags.z);
    vec2 uv = uv0 * (1.0 - bary.x - bary.y) + uv1 * bary.x + uv2 * bary.y;
    if (texelCentre) {
        vec2 size = isFeature
            ? vec2(textureSize(sampler2D(textures[nonuniformEXT(flags >> TRI_FEATURE_TEXTURE_SHIFT)], tracerTextureSampler), 0))
            : blockAtlasSize;
        uv = (floor(uv * size) + 0.5) / size;
    }

    float atlasEmission = 1.0;
    float lod = 0.0;
    if (matTex == 0u) {
        vec2 uvMin = min(uv0, min(uv1, uv2));
        vec2 uvMax = max(uv0, max(uv1, uv2));
        ivec2 delta;
        bool mapped = lookupMaterialDelta(matAtlas, (uvMin + uvMax) * 0.5, delta);
        if (!mapped && emitterLevel <= 0.0) return vec3(0.0);
        if (!texelCentre) {
            lod = blockMipLod(uvMin, uvMax, blockAtlasSize, maxBlockLod, decodeOctDirection(rec.frame.x), dir, footprint, 0.0);
            uv = insetToMip(uv, uvMin, uvMax, lod, 1.0 / blockAtlasSize);
        }
        if (mapped) atlasEmission = sampleBlockEmission(matAtlas, uv, lod, delta);
    } else if (matTex != NO_MATERIAL_TEXTURE) {
        atlasEmission = textureLod(
            nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex + 1u)], tracerTextureSampler)), uv, 0.0
        ).g;
    }

    float emissionStrength = emissionStrengthOf(atlasEmission, emitterLevel, blockLightScale);
    if (emissionStrength <= 0.001) return vec3(0.0);

    vec4 texel = matTex == 0u
        ? textureLod(sampler2D(textures[0], tracerTextureSampler), uv, lod)
        : featureTexel(flags, featureMaterialFlags(geom, flags), uv);
    vec3 tint = unpackUnorm4x8(rec.frame.z).rgb;
    vec3 baseColor = srgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0)));
    return baseColor * texel.a * emissionStrength;
}
#endif

#include "lights.glsl"

Surface decodeSurface(
    GeometryInfo geom,
    uint prim,
    vec2 bary,
    uint reliefNormal,
    vec3 position,
    vec3 dir,
    float footprint,
    vec2 blockAtlasSize,
    float maxBlockLod,
    MaterialAtlasInfo matAtlas,
    bool detailedSurface
) {
    bool sharedSecond;
    TriangleRecord rec = loadTriangleRecord(geom, prim, sharedSecond);
    vec2 uv0 = decodeRecordUv(rec.uvFlags.x);
    vec2 uv1 = decodeRecordUv(rec.uvFlags.y);
    vec2 uv2 = decodeRecordUv(rec.uvFlags.z);
    vec2 uvMin = min(uv0, min(uv1, uv2));
    vec2 uvMax = max(uv0, max(uv1, uv2));
    vec2 uv = uv0 * (1.0 - bary.x - bary.y) + uv1 * bary.x + uv2 * bary.y;

    vec3 outgoing = -dir;
    uint flags = rec.uvFlags.w;
    bool isFeature = (geom.flags & GEOM_INDEXED_TEXTURE) != 0u;
    uint matFlags = isFeature ? featureMaterialFlags(geom, flags) : geom.flags;
    bool isParticle = isFeature && (matFlags & GEOM_PARTICLE) != 0u;
    bool isThin = !isFeature && (flags & TRI_FLAG_THIN) != 0u;
    bool submerged = !isFeature && (flags & TRI_FLAG_SUBMERGED) != 0u;

    vec3 rawNormal = decodeOctDirection(rec.frame.x);
    bool frontFace = dot(rawNormal, outgoing) >= 0.0;
    vec3 lidNormal = frontFace ? rawNormal : -rawNormal;

    uint matTex = resolveMaterialTexture(geom, flags);
    float lod = 0.0;
    vec4 texel;
    if (matTex == 0u) {
        float mipBias = detailedSurface ? viewEyeOffset.w : 1.0;
        lod = blockMipLod(uvMin, uvMax, blockAtlasSize, maxBlockLod, lidNormal, dir, footprint, mipBias);
        uv = insetToMip(uv, uvMin, uvMax, lod, 1.0 / blockAtlasSize);
        texel = textureLod(sampler2D(textures[0], tracerTextureSampler), uv, lod);
    } else {
        texel = featureTexel(flags, matFlags, uv);
    }

    vec4 normalAo = vec4(FLAT_NORMAL_BYTE, FLAT_NORMAL_BYTE, 1.0, 1.0);
    vec4 props = vec4(1.0, 1.0, DEFAULT_DIELECTRIC, DEFAULT_POROSITY);
    if (matTex == 0u) {
        if (detailedSurface) sampleBlockMaterial(matAtlas, uv, lod, normalAo, props);
        else sampleBlockProps(matAtlas, uv, lod, props);
    } else if (matTex != NO_MATERIAL_TEXTURE) {
        if (detailedSurface) {
            normalAo = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex)], tracerTextureSampler)), uv, 0.0);
        }
        props = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex + 1u)], tracerTextureSampler)), uv, 0.0);
        props.r *= props.r;
    }

    vec2 normalXy = detailedSurface ? (normalAo.rg * 2.0 - 1.0) : vec2(0.0);
    float normalXy2 = dot(normalXy, normalXy);
    bool hasDetail = detailedSurface && normalXy2 > 1.0e-4;
    vec3 authoredNormal = lidNormal;
    if (hasDetail) {
        vec3 tangent, bitangent;
        buildTangentBasis(rec.frame.y, flags, lidNormal, frontFace, tangent, bitangent);
        vec3 tangentNormal = normalize(vec3(normalXy, sqrt(max(1.0 - normalXy2, 0.0))));
        authoredNormal = normalize(tangent * tangentNormal.x + bitangent * tangentNormal.y + lidNormal * tangentNormal.z);
    }

    vec3 geomNormal = lidNormal;
    vec3 shadingNormal;
    if (reliefNormal != NO_RELIEF_NORMAL) {
        geomNormal = decodeOctDirection(reliefNormal);
        shadingNormal = hasDetail && dot(authoredNormal, geomNormal) > 1.0e-4 ? authoredNormal : geomNormal;
        position = reliefExitOrigin(position, lidNormal);
    } else {
        shadingNormal = hasDetail ? orientNormalToView(authoredNormal, geomNormal, outgoing) : lidNormal;
    }

    vec3 tint = unpackUnorm4x8(rec.frame.z).rgb;
    vec3 baseColor = srgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0)));

    uint packedProps = uint(round(props.a * 255.0));
    bool porosityKind = (packedProps & 128u) != 0u;
    uint metalCode = uint(round(props.b * 255.0));
    bool isMetal = metalCode >= 230u;

    Material mat;
    mat.diffuseAlbedo = normalAo.a < 0.999 ? baseColor * clamp(normalAo.a, 0.15, 1.0) : baseColor;
    mat.specularF0 = matTex == NO_MATERIAL_TEXTURE ? vec3(0.04) : clamp(decodeMetalF0(metalCode, baseColor), vec3(0.0), vec3(1.0));
    mat.roughness = props.r;
    mat.diffuseWeight = isMetal ? 0.0 : 1.0;
    float propsAmount = float(packedProps & 63u) / 63.0;
    float porosity = porosityKind ? propsAmount : 0.0;
    float authoredTransmission = porosityKind ? 0.0 : propsAmount;
    bool thinSheet = isThin && (samplingInfo.x & 4) != 0;
    mat.transmissionWeight = !thinSheet ? 0.0
        : (authoredTransmission > 0.0 ? authoredTransmission : THIN_SHEET_TRANSMISSION);

    float rainWetness = float((uint(samplingInfo.x) >> 16u) & 255u) * (1.0 / 255.0);
    if (matTex == 0u && (submerged || rainWetness > 0.0)) {
        Wetness wet;
        if (submerged) {
            wet = Wetness(1.0, 1.0, true);
        } else {
            float facing = geomNormal.y >= 0.0 ? mix(0.3, 1.0, geomNormal.y) : 0.3 * (1.0 + geomNormal.y);
            bool secondTri = sharedSecond || (flags & TRI_FLAG_QUAD_SECOND_TRI) != 0u;
            float rainReach = isFeature ? 0.0 : quadRainReach(flags, secondTri, bary);
            wet = Wetness(rainWetness * facing, rainReach, false);
        }
        vec3 worldPos = position + vec3(sceneData.xyz & 63) * 16.0;
        applyWetness(mat, shadingNormal, geomNormal, wet, porosity, isMetal, worldPos, normalAo.b, detailedSurface && !isFeature);
        if (hasDetail) shadingNormal = orientNormalToView(shadingNormal, geomNormal, outgoing);
    }

    float emitterLevel = unpackHalf2x16(rec.frame.w).x;
    float emissionStrength = emissionStrengthOf(props.g, emitterLevel, max(cameraOffset.w, 0.0));
    vec3 emission = emissionStrength > 0.001 ? baseColor * texel.a * emissionStrength : vec3(0.0);

    if (isParticle) {
        geomNormal = vec3(0.0, 1.0, 0.0);
        shadingNormal = vec3(0.0, 1.0, 0.0);
        outgoing.y = abs(outgoing.y);
        if (emissionStrength <= 0.001) mat.transmissionWeight = 1.0;
    }

    Surface s;
    s.position = position;
    s.geometricNormal = geomNormal;
    s.shadingNormal = shadingNormal;
    s.outgoing = outgoing;
    s.material = mat;
    s.emission = emission;
    s.submerged = submerged;
    return s;
}

// Stores the virtual specular hit distance and glass depth used by the denoiser for reflection motion.
void storeSpecularDistance(ivec2 pixel, float hitDistance, float glassDepth) {
    imageStore(specularHitDistance, pixel, vec4(hitDistance, 0.0, glassDepth, 0.0));
}

uint linearPixelIndex(ivec2 pixel, ivec2 size) {
    return uint(pixel.y) * uint(size.x) + uint(pixel.x);
}

// Writes clamped colour to the output image (limited to half-float range).
void storeOutputColor(ivec2 pixel, vec3 color) {
    imageStore(outputColor, pixel, vec4(clamp(color, vec3(0.0), vec3(65504.0)), 1.0));
}

// Per-dispatch constants: atlas size, mip limit, camera cone spread and material atlas info.
struct ShadingContext {
    vec2 blockAtlasSize;
    float maxBlockLod;
    float baseConeSpread;
    MaterialAtlasInfo matAtlas;
};

ShadingContext loadShadingContext(ivec2 size) {
    ShadingContext ctx;
    ctx.blockAtlasSize = vec2(textureSize(sampler2D(textures[0], tracerTextureSampler), 0));
    ctx.matAtlas = loadMaterialAtlasInfo();
    ctx.maxBlockLod = max(
        min(float(textureQueryLevels(sampler2D(textures[0], tracerTextureSampler)) - 1), ctx.matAtlas.maxLod),
        0.0
    );
    ctx.baseConeSpread = cameraConeSpread(size);
    return ctx;
}

struct PathRay {
    vec3 origin;
    vec3 dir;
    vec3 throughput;
    float coneWidth;
    float remaining;
    bool inMedium;
    uint seed;
    int hop;
    int diffuseEvents;
    float bsdfPdf;
    uint lightCell;
};

float maxTraceDistance() {
    return max(traceParams.x, 0.001);
}

CellLookup recordWorldGridVisit(float baseConeSpread, Surface s, inout PathRay r) {
    return lookupCell(
        sceneData.xyz, s.position, s.geometricNormal, cameraEye(), baseConeSpread,
        r.diffuseEvents == 0, r.seed
    );
}

bool scatter(Surface s, uint cell, bool exitsRelief, bool sampledLights, float footprint, int bounceLimit,
             bool primarySurface, inout PathRay r, out bool specular) {
    BsdfSample bs = sampleBsdf(
        s.material, s.shadingNormal, s.geometricNormal, s.outgoing,
        diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents, bounceLimit - r.hop, primarySurface, r.seed
    );
    specular = bs.specular;
    if (!(bs.pdf > 0.0)) {
        PATH_NOTE(pathScatterEnd = PATH_END_NO_DIRECTION);
        return false;
    }
    r.throughput *= bs.f * abs(dot(s.shadingNormal, bs.direction)) / bs.pdf;
    if (!finiteVec3(r.throughput) || max(max(r.throughput.r, r.throughput.g), r.throughput.b) <= 0.0) {
        PATH_NOTE(pathScatterEnd = PATH_END_DARK);
        return false;
    }
    if (r.hop > 0 && !bs.exactDelta && !survivesRussianRoulette(russianRouletteEnabled(), r.throughput, r.seed)) {
        PATH_NOTE(pathScatterEnd = PATH_END_ROULETTE);
        return false;
    }
    PATH_NOTE(pathScatterKind = bs.exactDelta ? PATH_EVENT_MIRROR
        : (bs.specular ? PATH_EVENT_ROUGH_SPECULAR : PATH_EVENT_DIFFUSE));
    if (!bs.specular) {
        r.diffuseEvents++;
    }
    r.origin = exitsRelief ? s.position : offsetRayOrigin(s.position, s.geometricNormal, bs.direction);
    r.dir = bs.direction;
    r.coneWidth = footprint;
    r.hop++;
    r.bsdfPdf = sampledLights ? bs.pdf : 0.0;
    r.lightCell = cell;
    return true;
}

// A light sample at a vertex whose shadow ray is traced after the vertex scatters, so the surface is no longer live
// across the shadow query.
struct ShadowRay {
    vec3 origin;
    vec3 dir;
    float dist;
    bool inMedium;
    vec3 unshadowed;
    vec3 trainingEmission;
    uint cell;
    uint packedLight;
    bool trainSlot;
};

bool prepareShadowRay(
    Surface s, CellLookup cells, int bounceLimit, bool primarySurface, inout PathRay r, out ShadowRay shadow
) {
    shadow.trainSlot = cellTrainSlot(r.seed);
    recordCellVisit(cells.writeCell, shadow.trainSlot);
    STEP_LAP(STEP_VISIT);
    LightSample chosen;
    bool hasLight = chooseLight(
        cells.readCell, s.position, s.shadingNormal, s.geometricNormal, s.material, r.remaining, chosen, r.seed
    );
    if (!hasLight) return false;
    int diffuseRemaining = diffuseBounceLimit(totalBounceLimit()) - r.diffuseEvents;
    float bsdfPdf;
    vec3 contribution = lightContribution(
        chosen, s.material, s.shadingNormal, s.outgoing, diffuseRemaining, bounceLimit - r.hop, primarySurface, bsdfPdf
    );
    STEP_LAP(STEP_CONTRIBUTION);
    float lightPdf = chosen.pickPdf * chosen.solidAnglePdf;
    shadow.origin = offsetRayOrigin(s.position, s.geometricNormal, chosen.direction);
    shadow.dir = chosen.direction;
    shadow.dist = shadowDistance(chosen.distance, r.remaining);
    shadow.inMedium = r.inMedium;
    shadow.unshadowed = r.throughput * contribution;
    shadow.trainingEmission = chosen.emitted
        * (abs(dot(s.geometricNormal, chosen.direction)) / max(lightPdf + bsdfPdf, 1.0e-30));
    shadow.cell = cells.writeCell;
    shadow.packedLight = packCellLightId(chosen.light);
    STEP_LAP(STEP_PREPARE_TAIL);
    return true;
}

vec3 traceShadowRay(ShadowRay shadow) {
    vec3 transmittance = shadowTransmittance(
        shadow.origin, shadow.dir, shadow.dist, shadow.inMedium, INSTANCE_MASK_BOUNCE
    );
    STEP_LAP(STEP_SHADOW_TRACE);
    if (all(equal(transmittance, vec3(0.0)))) return vec3(0.0);
    stageCellSample(
        shadow.cell, shadow.packedLight, luminance(shadow.trainingEmission * transmittance), shadow.trainSlot
    );
    STEP_LAP(STEP_SHADOW_TRAIN);
    return shadow.unshadowed * transmittance;
}

bool isGlossy(Material mat) {
    return mat.roughness < GLOSSY_ROUGHNESS;
}

bool vertexSamplesLights(Surface s, int hop, bool primarySurface) {
    return neeEnabled && (lightParams.x & 1) != 0 && !isExactDelta(s.material)
        && (primarySurface || (bounceNee && hop <= lightParams.z));
}

#ifdef LUMINA_BOUNCE_SHADING
float emissionMisWeight(PathRay r, ShadingContext ctx, GeometryInfo geom, SceneHit hit, vec3 emission, vec3 attenuation) {
    if (!neeEnabled || !(r.bsdfPdf > 0.0)) return 1.0;
    uint light;
    float lightPdf = hitLightPdf(
        r.lightCell, geom, hit.primIndex, hit.bary, r.origin + r.dir * hit.t, r.origin,
        ctx.blockAtlasSize, ctx.maxBlockLod, ctx.matAtlas, light
    );
    if (r.lightCell != WORLD_GRID_NONE && light != AT_NONE) {
        float deltaE = luminance(emission * attenuation) * cellFaceCos(r.lightCell, r.dir)
            / max(lightPdf + r.bsdfPdf, 1.0e-30);
        stageCellSample(r.lightCell, packCellLightId(light), deltaE, cellTrainSlot(r.seed));
    }
    return r.bsdfPdf / (r.bsdfPdf + lightPdf);
}
#endif

#endif