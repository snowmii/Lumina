// Frozen pre-optimization hit filtering and visibility for GPU equivalence tests.
void luminaFetchTriangleShading(
    uvec2 attr, vec2 barycentric, vec3 worldPosition,
    out float emissionLevel,
    out vec4 texel, out vec2 uv,
    out vec3 geometricNormal, out vec3 tangent, out float handedness, out vec3 tint
) {
    vec3 w = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
    uv = vec2(
        dot(w, vec3(luminaAttrValue(attr, 2u), luminaAttrValue(attr, 4u), luminaAttrValue(attr, 6u))),
        dot(w, vec3(luminaAttrValue(attr, 3u), luminaAttrValue(attr, 5u), luminaAttrValue(attr, 7u)))
    );
    emissionLevel = luminaResolveEmissionLevel(luminaShadingValue(attr, 0u), uv);
    texel = textureLod(blockAtlas, uv, 0.0);
    geometricNormal = vec3(
        luminaAttrValue(attr, 8u),
        luminaAttrValue(attr, 9u),
        luminaAttrValue(attr, 10u)
    );
    tangent = vec3(
        luminaAttrValue(attr, 11u),
        luminaAttrValue(attr, 12u),
        luminaAttrValue(attr, 13u)
    );
    handedness = luminaAttrValue(attr, 14u);
    tint = vec3(
        luminaShadingValue(attr, 1u),
        luminaShadingValue(attr, 2u),
        luminaShadingValue(attr, 3u)
    );
}

bool luminaAttrTranslucentLayer(uvec2 attr) {
    float layer = luminaAttrValue(attr, 0u);
    return layer > 0.5 && layer < 1.5;
}

bool luminaAttrCutoutLayer(uvec2 attr) {
    return luminaAttrValue(attr, 0u) > 1.5;
}

struct LuminaBounceHit {
    bool hit;
    float distance;
    vec3 position;
    vec3 geometricNormal;
    vec3 tangent;
    float tangentHandedness;
    vec2 uv;
    vec3 tint;
    vec4 texel;
    float emissionLevel;
    bool translucentLayer;
    float transmissionWeight;
    float ior;
    float lod;
};

LuminaBounceHit luminaEmptyBounceHit() {
    LuminaBounceHit hit;
    hit.hit = false;
    hit.distance = 0.0;
    hit.position = vec3(0.0);
    hit.geometricNormal = vec3(0.0);
    hit.tangent = vec3(0.0);
    hit.tangentHandedness = 1.0;
    hit.uv = vec2(0.0);
    hit.tint = vec3(1.0);
    hit.texel = vec4(0.0);
    hit.emissionLevel = 0.0;
    hit.translucentLayer = false;
    hit.transmissionWeight = 1.0;
    hit.ior = 1.5;
    hit.lod = 0.0;
    return hit;
}

LuminaBounceHit luminaMakeBounceHit(
    vec3 worldOrigin,
    vec3 direction,
    float hitT,
    uvec2 attr,
    vec2 barycentric
) {
    LuminaBounceHit hit = luminaEmptyBounceHit();
    hit.hit = true;
    hit.distance = hitT;
    hit.position = worldOrigin + direction * hitT;
    luminaFetchTriangleShading(
        attr, barycentric, hit.position,
        hit.emissionLevel, hit.texel, hit.uv,
        hit.geometricNormal, hit.tangent, hit.tangentHandedness, hit.tint
    );
    return hit;
}


uvec2 luminaTriangleAttrIndex(rayQueryEXT query, bool committed);

void luminaApplyHitRelief(uvec2 attr, vec3 e1, vec3 e2, vec2 duv1, vec2 duv2,
    vec3 direction, float fade, inout LuminaBounceHit hit) {
    if (fade <= 0.0 || hit.translucentLayer || viewEyeOffset.w <= 0.0
        || luminaReliefDepthAt(luminaNormalAoAtlas, hit.uv) <= 0.0) return;
    vec2 offset = luminaReliefOffset(e1, e2, duv1, duv2, normalize(-direction), viewEyeOffset.w * fade);
    vec2 uv = luminaParallaxUv(luminaNormalAoAtlas, hit.uv, offset);
    vec4 texel = textureLod(blockAtlas, uv, 0.0);
    // Alpha acceptance belongs to the real triangle query, including cutout holes.
    if (texel.a < 1.0) return;
    hit.uv = uv;
    hit.texel = texel;
    hit.emissionLevel = luminaResolveEmissionLevel(luminaShadingValue(attr, 0u), uv);
    // ponytail: shading relief only; preserve triangle hit positions/distances and ray
    // origins. Procedural displaced primitives are needed for silhouettes and relief shadows.
}
// Giver/taker boundary query. Unlike legacy visibility/path walkers, it confirms
// the nearest accepted translucent hit so transport can choose reflection/refraction.
void luminaFilterHit(rayQueryEXT query, uvec2 attr, vec3 direction, float footprint, inout LuminaBounceHit hit) {
    if (footprint <= 0.0 && (hit.translucentLayer || viewEyeOffset.w <= 0.0)) return;
    vec2 atlasSize = vec2(textureSize(blockAtlas, 0));
    vec2 uv0 = vec2(luminaAttrValue(attr, 2u), luminaAttrValue(attr, 3u));
    vec2 uv1 = vec2(luminaAttrValue(attr, 4u), luminaAttrValue(attr, 5u));
    vec2 uv2 = vec2(luminaAttrValue(attr, 6u), luminaAttrValue(attr, 7u));
    vec2 uvMin = min(uv0, min(uv1, uv2));
    vec2 uvMax = max(uv0, max(uv1, uv2));
    vec2 regionTexels = (uvMax - uvMin) * atlasSize;

    // Density: in Minecraft, standard block face textures have ~16 texels per block meter (or larger with HD packs).
    float density = max(max(regionTexels.x, regionTexels.y), 16.0);
    float facing = max(abs(dot(hit.geometricNormal, direction)), 0.05);
    float texels = footprint * density / facing;

    // Relief parallax: use orthogonal surface tangent frame from canonical mesh attributes.
    vec3 tangent = hit.tangent;
    vec3 bitangent = cross(hit.geometricNormal, tangent) * hit.tangentHandedness;
    vec2 duv1 = vec2(16.0 / max(atlasSize.x, 1.0), 0.0);
    vec2 duv2 = vec2(0.0, 16.0 / max(atlasSize.y, 1.0));
    luminaApplyHitRelief(attr, tangent, bitangent, duv1, duv2, direction,
        1.0 - smoothstep(1.0, 4.0, texels), hit);

    if (footprint <= 0.0) return;
    float maxLod = float(min(textureQueryLevels(blockAtlas), textureQueryLevels(luminaNormalAoAtlas)) - 1);
    hit.lod = clamp(floor(log2(max(texels, 1.0)) + 0.5), 0.0, max(maxLod, 0.0));

    // Keep the selected mip's texel centre inside the triangle's atlas region.
    vec2 inset = min(vec2(0.5) * exp2(hit.lod) / atlasSize, (uvMax - uvMin) * 0.5);
    hit.uv = clamp(hit.uv, uvMin + inset, uvMax - inset);
    hit.texel = textureLod(blockAtlas, hit.uv, hit.lod);
    float encodedEmission = luminaShadingValue(attr, 0u);
    hit.emissionLevel = encodedEmission >= 0.0 ? encodedEmission
        : textureLod(luminaPropertiesAtlas, hit.uv, hit.lod).g;
}

bool luminaTraceSunVisibility(
    vec3 origin,
    vec3 sunDir,
    float maxDistance,
    out vec3 accumulatedTransmission
) {
    accumulatedTransmission = vec3(1.0);
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query, sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu, origin, LUMINA_RAY_T_MIN, sunDir, maxDistance
    );
    float blockerT = maxDistance + 1.0;
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT >= blockerT) continue;

        uvec2 attr = luminaTriangleAttrIndex(query, false);
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        LuminaGeometryInfo info = geometry[attr.x];
        vec2 uv;
        float layerType;
        luminaFetchCandidateUv(info, attr.y, bary, uv, layerType);
        if (layerType > 1.5 && !luminaEvaluateAlphaTest(info, uv)) {
            continue;
        }

        vec4 texel = textureLod(blockAtlas, uv, 0.0);
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, layerType, opaque, transmits);
        if (!opaque && !transmits) continue;

        if (opaque) {
            rayQueryConfirmIntersectionEXT(query);
            blockerT = hitT;
        } else if (transmits) {
            vec3 tint = vec3(
                luminaShadingValue(attr, 1u),
                luminaShadingValue(attr, 2u),
                luminaShadingValue(attr, 3u)
            );
            if (layerType > 1.5) {
                // Cutout thin surface (foliage/grass/vines/crops)
                vec3 leafColor = luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0)));
                accumulatedTransmission *= clamp(leafColor * 0.25, 0.0, 1.0);
                if (dot(accumulatedTransmission, accumulatedTransmission) <= 1.0e-4) {
                    rayQueryConfirmIntersectionEXT(query);
                    blockerT = hitT;
                }
            } else {
                // Dielectric (glass/water)
                vec4 props = textureLod(luminaPropertiesAtlas, uv, 0.0);
                uint packedProps = uint(round(props.a * 255.0));
                float ior = mix(1.0, 3.0, float(packedProps & 127u) / 127.0);
                bool isWater = ior < 1.38;
                vec3 boundaryColor = isWater ? vec3(1.0) : luminaTranslucentTransmittance(
                    luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0))),
                    texel.a
                );
                accumulatedTransmission *= boundaryColor;
                if (dot(accumulatedTransmission, accumulatedTransmission) <= 1.0e-6) {
                    rayQueryConfirmIntersectionEXT(query);
                    blockerT = hitT;
                }
            }
        }
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        return false;
    }
    return dot(accumulatedTransmission, accumulatedTransmission) > 1.0e-6;
}
