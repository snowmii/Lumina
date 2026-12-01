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
    emissionLevel = luminaCombineEmission(luminaShadingValue(attr, 0u), textureLod(luminaPropertiesAtlas, uv, 0.0).g);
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

void luminaFilterHit(rayQueryEXT query, uvec2 attr, vec3 direction, float footprint, inout LuminaBounceHit hit) {
    if (footprint <= 0.0) return;
    vec2 atlasSize = vec2(textureSize(blockAtlas, 0));
    vec2 uv0 = vec2(luminaAttrValue(attr, 2u), luminaAttrValue(attr, 3u));
    vec2 uv1 = vec2(luminaAttrValue(attr, 4u), luminaAttrValue(attr, 5u));
    vec2 uv2 = vec2(luminaAttrValue(attr, 6u), luminaAttrValue(attr, 7u));
    vec2 uvMin = min(uv0, min(uv1, uv2));
    vec2 uvMax = max(uv0, max(uv1, uv2));
    vec2 regionTexels = (uvMax - uvMin) * atlasSize;

    float density = max(max(regionTexels.x, regionTexels.y), 16.0);
    float facing = max(abs(dot(hit.geometricNormal, direction)), 0.05);
    float texels = footprint * density * inversesqrt(facing);
    float maxLod = float(min(textureQueryLevels(blockAtlas), textureQueryLevels(luminaNormalAoAtlas)) - 1);
    hit.lod = clamp(log2(max(texels, 1.0)) + viewEyeOffset.w, 0.0, maxLod);
    float lower = floor(hit.lod);
    float upper = ceil(hit.lod);
    float blend = fract(hit.lod) > 0.001 ? fract(hit.lod) : 0.0;
    vec2 halfSpan = (uvMax - uvMin) * 0.5;
    vec2 lowInset = min(halfSpan, exp2(lower - 1.0) / atlasSize);
    vec2 highInset = min(halfSpan, exp2(upper - 1.0) / atlasSize);
    vec2 highUv = clamp(hit.uv, uvMin + highInset, uvMax - highInset);
    hit.uv = clamp(hit.uv, uvMin + lowInset, uvMax - lowInset);
    hit.texel = mix(textureLod(blockAtlas, hit.uv, lower), textureLod(blockAtlas, highUv, upper), blend);
    float encodedEmission = luminaShadingValue(attr, 0u);
    float loG = textureLod(luminaPropertiesAtlas, hit.uv, lower).g;
    float hiG = textureLod(luminaPropertiesAtlas, hit.uv, upper).g;
    float atlasEmission = (loG > 254.5 / 255.0 || hiG > 254.5 / 255.0) ? 1.0 : mix(loG, hiG, blend);
    hit.emissionLevel = luminaCombineEmission(encodedEmission, atlasEmission);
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
                vec3 leafColor = luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0)));
                accumulatedTransmission *= clamp(leafColor * 0.25, 0.0, 1.0);
                if (dot(accumulatedTransmission, accumulatedTransmission) <= 1.0e-4) {
                    rayQueryConfirmIntersectionEXT(query);
                    blockerT = hitT;
                }
            } else {
                vec4 props = textureLod(luminaPropertiesAtlas, uv, 0.0);
                uint packedProps = uint(round(props.a * 255.0));
                float ior = mix(1.0, 3.0, float(packedProps & 127u) / 127.0);
                bool isWater = ior < 1.38;
                vec3 linearTint = luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0)));
                vec3 boundaryColor = isWater ? vec3(1.0)
                    : mix(vec3(1.0), clamp(linearTint, vec3(0.0), vec3(1.0)), sqrt(clamp(texel.a, 0.0, 1.0)));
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
