#ifndef LUMINA_MATERIAL_SURFACE_GLSL
#define LUMINA_MATERIAL_SURFACE_GLSL

#include "core/settings.glsl"
#include "material/bsdf.glsl"
#include "scene/material_atlas.glsl"
#include "scene/query.glsl"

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

// Cheap decode of just the emitted radiance at a hit (used on the last bounce, where no scattering is needed).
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
    if (emissionStrength <= EMISSION_MIN) return vec3(0.0);

    vec4 texel = matTex == 0u
        ? textureLod(sampler2D(textures[0], tracerTextureSampler), uv, lod)
        : featureTexel(flags, featureMaterialFlags(geom, flags), uv);
    return texelEmission(texel, unpackUnorm4x8(rec.frame.z).rgb, emissionStrength);
}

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
    vec3 emission = texelEmission(texel, tint, emissionStrength);

    if (isParticle) {
        geomNormal = vec3(0.0, 1.0, 0.0);
        shadingNormal = vec3(0.0, 1.0, 0.0);
        outgoing.y = abs(outgoing.y);
        if (emissionStrength <= EMISSION_MIN) mat.transmissionWeight = 1.0;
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

#endif
