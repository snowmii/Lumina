#ifndef LUMINA_MATERIAL_SURFACE_GLSL
#define LUMINA_MATERIAL_SURFACE_GLSL

#include "core/settings.glsl"
#include "material/bsdf.glsl"
#include "scene/material_atlas.glsl"
#include "scene/query.glsl"

const uint NO_MATERIAL_TEXTURE = 0xFFFFFFFFu;

struct Surface {
    vec3 position, geometricNormal, shadingNormal, outgoing, emission;
    Material material;
    bool submerged;
    uint lightLevel;
};

vec3 orientNormalToView(vec3 n, vec3 gn, vec3 wo) {
    if (dot(n, gn) < -1.0e-5) return gn;
    float nDotVg = dot(gn, wo), nDotV = dot(n, wo), minCos = min(0.02, 0.5 * nDotVg);
    return (nDotVg <= 1.0e-4 || nDotV >= minCos) ? n : normalize(mix(n, gn, clamp((minCos - nDotV) / max(nDotVg - nDotV, 1.0e-5), 0.0, 1.0)));
}

uint resolveMaterialTexture(GeometryInfo geom, uint flags) {
    if ((geom.flags & GEOM_INDEXED_TEXTURE) == 0u) return 0u;
    uint texIdx = flags >> TRI_FEATURE_TEXTURE_SHIFT, matFlags = featureMaterialFlags(geom, flags);
    if ((matFlags & GEOM_MATERIAL_TEXTURES) != 0u) return texIdx + 1u;
    return (texIdx == 0u && (matFlags & (GEOM_PARTICLE | GEOM_GRAYSCALE)) == 0u) ? 0u : NO_MATERIAL_TEXTURE;
}

void computeBlockUvLod(
    vec2 uvMin, vec2 uvMax, vec2 atlasSz, float maxLod, vec3 n, vec3 dir, float footprint, float bias,
    inout vec2 uv, out float lod
) {
    vec2 rt = (uvMax - uvMin) * atlasSz;
    lod = clamp(log2(max(footprint * max(max(rt.x, rt.y), 16.0) / sqrt(max(abs(dot(n, dir)), 0.05)), 1.0)) + bias, 0.0, maxLod);
    vec2 inset = min(vec2(0.5 * exp2(floor(lod))) / atlasSz, (uvMax - uvMin) * 0.5);
    uv = clamp(uv, uvMin + inset, uvMax - inset);
}

vec2 clampBlockAtlasUv0(vec2 uv, vec2 uvMin, vec2 uvMax, vec2 atlasSz) {
    vec2 inset = min(vec2(0.5) / atlasSz, (uvMax - uvMin) * 0.5);
    return clamp(uv, uvMin + inset, uvMax - inset);
}

vec3 decodeEmissionOnly(
    GeometryInfo geom, uint prim, vec2 bary,
    vec2 blockAtlasSize, MaterialAtlasInfo matAtlas, out bool submerged
) {
    TriangleRecord rec = loadTriangleRecord(geom, prim);
    uint flags = rec.uvFlags.w, matTex = resolveMaterialTexture(geom, flags);
    bool isFeature = (geom.flags & GEOM_INDEXED_TEXTURE) != 0u;
    submerged = !isFeature && (flags & TRI_FLAG_SUBMERGED) != 0u;
    float lightScale = max(cameraOffset.w, 0.0), level = unpackHalf2x16(rec.frame.w).x;
    if (lightScale <= 0.0 || ((matTex == 0u || matTex == NO_MATERIAL_TEXTURE) && level <= 0.0)) return vec3(0.0);

    vec2 uv0 = decodeRecordUv(rec.uvFlags.x), uv1 = decodeRecordUv(rec.uvFlags.y), uv2 = decodeRecordUv(rec.uvFlags.z);
    vec2 uv = uv0 * (1.0 - bary.x - bary.y) + uv1 * bary.x + uv2 * bary.y;
    float atlasEm = 1.0;
    if (matTex == 0u) {
        vec2 uvMin = min(uv0, min(uv1, uv2)), uvMax = max(uv0, max(uv1, uv2));
        ivec2 delta;
        bool mapped = lookupMaterialDelta(matAtlas, (uvMin + uvMax) * 0.5, delta);
        if (!mapped && level <= 0.0) return vec3(0.0);
        uv = clampBlockAtlasUv0(uv, uvMin, uvMax, blockAtlasSize);
        uv = (floor(uv * blockAtlasSize) + 0.5) / blockAtlasSize;
        if (mapped) atlasEm = sampleBlockEmission(matAtlas, uv, 0.0, delta);
    } else if (matTex != NO_MATERIAL_TEXTURE) {
        vec2 sz = vec2(textureSize(sampler2D(textures[nonuniformEXT(flags >> TRI_FEATURE_TEXTURE_SHIFT)], tracerTextureSampler), 0));
        uv = (floor(uv * sz) + 0.5) / sz;
        atlasEm = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex + 1u)], tracerTextureSampler)), uv, 0.0).g;
    } else if (isFeature) {
        vec2 sz = vec2(textureSize(sampler2D(textures[nonuniformEXT(flags >> TRI_FEATURE_TEXTURE_SHIFT)], tracerTextureSampler), 0));
        uv = (floor(uv * sz) + 0.5) / sz;
    }
    float strength = emissionStrengthOf(atlasEm, level, lightScale);
    if (strength <= EMISSION_MIN) return vec3(0.0);
    vec4 texel = matTex == 0u ? textureLod(sampler2D(textures[0], tracerTextureSampler), uv, 0.0) : featureTexel(flags, featureMaterialFlags(geom, flags), uv);
    return texelEmission(texel, unpackUnorm4x8(rec.frame.z).rgb, strength);
}

Surface decodeSurface(
    GeometryInfo geom, uint prim, vec2 bary, uint reliefNormal, vec3 pos, vec3 dir, float footprint,
    vec2 blockAtlasSize, float maxBlockLod, MaterialAtlasInfo matAtlas, bool detailed
) {
    bool sharedSecond;
    TriangleRecord rec = loadTriangleRecord(geom, prim, sharedSecond);
    vec2 uv0 = decodeRecordUv(rec.uvFlags.x), uv1 = decodeRecordUv(rec.uvFlags.y), uv2 = decodeRecordUv(rec.uvFlags.z);
    vec2 rawUv = uv0 * (1.0 - bary.x - bary.y) + uv1 * bary.x + uv2 * bary.y;
    vec2 uvMin = min(uv0, min(uv1, uv2)), uvMax = max(uv0, max(uv1, uv2));
    vec2 uv = rawUv;
    vec3 outgoing = -dir, rawN = decodeOctDirection(rec.frame.x);
    bool frontFace = dot(rawN, outgoing) >= 0.0;
    vec3 lidN = frontFace ? rawN : -rawN;
    uint flags = rec.uvFlags.w, matTex = resolveMaterialTexture(geom, flags);
    bool isFeature = (geom.flags & GEOM_INDEXED_TEXTURE) != 0u, submerged = !isFeature && (flags & TRI_FLAG_SUBMERGED) != 0u;
    uint matFlags = isFeature ? featureMaterialFlags(geom, flags) : geom.flags;

    float lod = 0.0;
    vec4 texel;
    if (matTex == 0u) {
        computeBlockUvLod(uvMin, uvMax, blockAtlasSize, maxBlockLod, lidN, dir, footprint, detailed ? viewEyeOffset.w : 1.0, uv, lod);
        texel = textureLod(sampler2D(textures[0], tracerTextureSampler), uv, lod);
    } else texel = featureTexel(flags, matFlags, uv);

    vec4 normalAo = vec4(FLAT_NORMAL_BYTE, FLAT_NORMAL_BYTE, 1.0, 1.0), props = vec4(1.0, 1.0, DEFAULT_DIELECTRIC, DEFAULT_POROSITY);
    if (matTex == 0u) sampleBlockAtlas(matAtlas, uv, lod, detailed, normalAo, props);
    else if (matTex != NO_MATERIAL_TEXTURE) {
        if (detailed) normalAo = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex)], tracerTextureSampler)), uv, 0.0);
        props = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex + 1u)], tracerTextureSampler)), uv, 0.0);
        props.r *= props.r;
    }

    vec2 nXy = detailed ? normalAo.rg * 2.0 - 1.0 : vec2(0.0);
    bool hasDetail = detailed && dot(nXy, nXy) > 1.0e-4;
    vec3 authoredN = lidN;
    if (hasDetail) {
        vec3 tg, bt;
        buildTangentBasis(rec.frame.y, flags, lidN, frontFace, tg, bt);
        vec3 tn = normalize(vec3(nXy, sqrt(max(1.0 - dot(nXy, nXy), 0.0))));
        authoredN = normalize(tg * tn.x + bt * tn.y + lidN * tn.z);
    }

    vec3 geomN = lidN, shadingN;
    if (reliefNormal != NO_RELIEF_NORMAL) {
        geomN = decodeOctDirection(reliefNormal);
        shadingN = hasDetail && dot(authoredN, geomN) > 1.0e-4 ? authoredN : geomN;
        float h = dot(pos, lidN);
        pos = offsetRayOrigin(pos + lidN * (round(h + 0.5 * MAX_RELIEF_DEPTH) - h), lidN, lidN);
    } else shadingN = hasDetail ? orientNormalToView(authoredN, geomN, outgoing) : lidN;

    vec3 tint = unpackUnorm4x8(rec.frame.z).rgb, baseColor = srgbToLinear(clamp(texel.rgb * tint, 0.0, 1.0));
    uint pProps = uint(round(props.a * 255.0)), metalCode = uint(round(props.b * 255.0));
    bool porosityKind = (pProps & 128u) != 0u, isMetal = metalCode >= 230u;
    float pAmt = float(pProps & 63u) / 63.0;
    bool thin = !isFeature && (flags & TRI_FLAG_THIN) != 0u && (samplingInfo.x & 4) != 0;
    Material mat = Material(
        normalAo.a < 0.999 ? baseColor * clamp(normalAo.a, 0.15, 1.0) : baseColor,
        matTex == NO_MATERIAL_TEXTURE ? vec3(0.04) : clamp(decodeMetalF0(metalCode, baseColor), 0.0, 1.0),
        props.r, isMetal ? 0.0 : 1.0, thin ? (!porosityKind && pAmt > 0.0 ? pAmt : THIN_SHEET_TRANSMISSION) : 0.0
    );

    float rainW = float((uint(samplingInfo.x) >> 16u) & 255u) * (1.0 / 255.0);
    if (matTex == 0u && !submerged && rainW > 0.0) {
        float facing = geomN.y >= 0.0 ? mix(0.3, 1.0, geomN.y) : 0.3 * (1.0 + geomN.y);
        float reach = isFeature ? 0.0 : quadRainReach(flags, sharedSecond || (flags & TRI_FLAG_QUAD_SECOND_TRI) != 0u, bary);
        applyWetness(mat, shadingN, geomN, Wetness(rainW * facing, reach),
            porosityKind ? pAmt : 0.0, isMetal, pos + vec3(sceneData.xyz & 63) * 16.0, normalAo.b, detailed && !isFeature);
        if (hasDetail) shadingN = orientNormalToView(shadingN, geomN, outgoing);
    }

    float triLevel = unpackHalf2x16(rec.frame.w).x;
    float lightScale = max(cameraOffset.w, 0.0);
    float emAtlas = props.g;
    vec4 emTexel = texel;
    bool mayEmit = lightScale > 0.0 && (
        triLevel > 0.0 || (
            matTex != 0u && matTex != NO_MATERIAL_TEXTURE && emAtlas > 0.0 &&
            emAtlas * 255.0 <= 0.5 * (EMISSION_AUTHORED_MAX + EMISSION_UNMAPPED)
        )
    );
    if (mayEmit && matTex == 0u && lod > 0.0) {
        vec2 emUv = clampBlockAtlasUv0(rawUv, uvMin, uvMax, blockAtlasSize);
        emUv = (floor(emUv * blockAtlasSize) + 0.5) / blockAtlasSize;
        ivec2 emDelta;
        bool emMapped = lookupMaterialDelta(matAtlas, (uvMin + uvMax) * 0.5, emDelta);
        emAtlas = emMapped ? sampleBlockEmission(matAtlas, emUv, 0.0, emDelta) : 1.0;
        emTexel = textureLod(sampler2D(textures[0], tracerTextureSampler), emUv, 0.0);
    }
    float emStr = mayEmit ? emissionStrengthOf(emAtlas, triLevel, lightScale) : 0.0;
    if (isFeature && (matFlags & GEOM_PARTICLE) != 0u) {
        geomN = vec3(0.0, 1.0, 0.0); shadingN = vec3(0.0, 1.0, 0.0); outgoing.y = abs(outgoing.y);
        mat.specularF0 = vec3(0.0);
        if (emStr <= EMISSION_MIN) mat.transmissionWeight = 1.0;
    }
    uint lightLevel = isFeature ? 0xFFu : (rec.frame.z >> 24u);
    return Surface(pos, geomN, shadingN, outgoing, texelEmission(emTexel, tint, emStr), mat, submerged, lightLevel);
}

#endif
