#ifndef LUMINA_PATH_TRACE_GUIDE_GLSL
#define LUMINA_PATH_TRACE_GUIDE_GLSL

bool luminaTraceSegment(vec3 origin, vec3 direction, float reach, float coneWidth, float coneSpread, bool inMedium,
    out LuminaBounceHit hit) {
    bool hasHit = luminaRayQueryNearestMaterial(origin, direction, reach, coneWidth, coneSpread, hit);
    if (hasHit && hit.translucentLayer && (inMedium || !luminaWalkableGlass(hit, direction)))
        luminaResolveDielectricContact(direction, coneWidth, coneSpread, hit);
    return hasHit;
}

bool luminaTraceGuidePlane(PrimarySurface primary, float primaryDistance, float coneSpread,
    float primaryReflectance, inout vec3 guideNormal, inout vec3 guideDiffuse,
    inout vec3 guideSpecular, inout float guideRoughness, out float travelled) {
    float remaining = max(traceParams.x, 0.001);
    float coneWidth = primaryDistance * coneSpread;
    vec3 position = primary.surfacePos;
    vec3 normal = primary.shadingNormal;
    vec3 geometricNormal = primary.geometricNormal;
    vec3 outgoing = primary.outgoingDirection;
    bool dielectric = primary.isDielectric;
    bool frontFace = primary.frontFace;
    bool cameraInWater = (samplingInfo.z & 16) != 0;
    bool inMedium = cameraInWater || (dielectric && !frontFace);
    float ior = primary.material.ior;
    float mediumIor = cameraInWater ? LUMINA_WATER_IOR : (inMedium ? ior : 1.0);
    bool water = primary.opticalTexel.x > 1.5;
    uint table = 0xFFFFFFFFu;
    travelled = 0.0;
    for (int eventIndex = 0; eventIndex < 8; ++eventIndex) {
        vec3 direction = reflect(-outgoing, normal);
        if (dielectric) {
            float n1 = inMedium ? mediumIor : (frontFace ? 1.0 : ior);
            float n2 = frontFace ? ior : 1.0;
            vec3 transmitted = refract(-outgoing, normal, n1 / max(n2, 1.0e-4));
            if (dot(transmitted, transmitted) > 1.0e-8) {
                bool enteredFromAir = frontFace && !inMedium && !water;
                direction = normalize(transmitted);
                inMedium = frontFace;
                mediumIor = n2;
                LuminaGlassCrossing glass;
                glass.distance = 0.0;
                if (enteredFromAir) glass = luminaCrossGlass(position, geometricNormal, direction, ior, table);
                if (glass.distance > 0.0 && glass.distance < remaining) {
                    bool intoWater = glass.exitCell == LUMINA_CELL_WATER;
                    travelled += glass.distance;
                    remaining -= glass.distance;
                    position = glass.position;
                    direction = glass.direction;
                    geometricNormal = glass.exitNormal;
                    inMedium = intoWater;
                    mediumIor = intoWater ? LUMINA_WATER_IOR : 1.0;
                }
            }
        } else if (dot(geometricNormal, direction) <= 0.0) return false;
        vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, direction);
        LuminaBounceHit hit;
        LUMINA_PROFILE_SCOPE_BEGIN(guideRay, TAKER_SCOPE_QUERY);
        bool hasHit = luminaTraceSegment(origin, direction, remaining, coneWidth, coneSpread, inMedium, hit);
        LUMINA_PROFILE_SCOPE_END(1, guideRay, TAKER_SCOPE_QUERY);
        if (!hasHit) {
            travelled = 65504.0;
            guideDiffuse = vec3(0.0);
            guideSpecular = primary.isDielectric ? vec3(primaryReflectance) : vec3(0.0);
            guideRoughness = 1.0;
            guideNormal = -primary.outgoingDirection;
            return true;
        }
        travelled += hit.distance;
        outgoing = -direction;
        bool windingFrontFace = dot(hit.geometricNormal, outgoing) >= 0.0;
        geometricNormal = normalize(windingFrontFace ? hit.geometricNormal : -hit.geometricNormal);
        frontFace = hit.isWater ? !inMedium : windingFrontFace;
        if (!hit.translucentLayer) {
            LuminaHitSurface surface = luminaSurfaceFromRayHit(hit, geometricNormal,
                windingFrontFace ? hit.tangentHandedness : -hit.tangentHandedness, outgoing);
            guideNormal = surface.shadingNormal;
            guideRoughness = surface.material.linearRoughness;
            guideDiffuse = surface.material.diffuseAlbedo * surface.material.diffuseWeight;
            if (primary.isDielectric) guideDiffuse *= 1.0 - primaryReflectance;
            else guideSpecular = directionalSpecularGuide(surface.material, guideNormal, outgoing);
            return true;
        }
        remaining -= hit.distance;
        if (remaining <= 0.0001) break;
        coneWidth += hit.distance * coneSpread;
        position = hit.position;
        normal = luminaDielectricInterfaceNormal(hit, direction);
        dielectric = true;
        ior = hit.ior;
        water = hit.isWater;
        table = hit.triangleId.x;
    }
    return false;
}

const bool guidePass = (atMode & 16u) != 0u;

void luminaGuidePassMain() {
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
    ivec2 size = textureSize(positionTex, 0);
    if (any(greaterThanEqual(pixel, size))) return;
    if (referenceComplete()) return;
    vec2 uv = (vec2(pixel) + 0.5) / vec2(size);
    PrimarySurface primary;
    bool valid = reconstructPrimarySurface(pixel, primary);
    vec3 eye = cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz;
    float primaryDistance = valid ? distance(eye, primary.surfacePos) : 0.0;
    float pixelConeSpread = luminaPixelConeSpread(projection, vec2(size));
    bool primarySplit = valid && primary.isDielectric;
    float primaryN1 = primary.frontFace ? 1.0 : primary.material.ior;
    float primaryN2 = primary.frontFace ? primary.material.ior : 1.0;
    float primaryReflectance = primarySplit ? luminaDielectricFresnel(
        clamp(dot(primary.shadingNormal, primary.outgoingDirection), 0.0, 1.0), primaryN1, primaryN2) : 0.0;
    vec4 color = imageLoad(outputColor, pixel);
    if ((atMode & 2u) != 0u) {
        vec3 guideNormal = valid ? primary.shadingNormal : normalize(mat3(viewToWorld) * vec3(0, 0, 1));
        vec3 guideDiffuse = valid ? primary.albedo * primary.material.diffuseWeight : vec3(1.0);
        vec3 guideSpecular = valid && (primary.isDielectric || dot(primary.shadingNormal, primary.outgoingDirection) > 0.0)
            ? directionalSpecularGuide(primary.material, primary.shadingNormal, primary.outgoingDirection) : vec3(0.0);
        float guideRoughness = valid ? primary.material.linearRoughness : 1.0;
        if (primarySplit) {
            guideDiffuse = vec3(0.0);
            guideSpecular = vec3(primaryReflectance);
        }
        bool guidePending = valid && (primarySplit || luminaExactDelta(primary.material));
        bool virtualGuide = false;
        float virtualDistance = 0.0;
        if (guidePending) virtualGuide = luminaTraceGuidePlane(primary, primaryDistance, pixelConeSpread, primaryReflectance,
            guideNormal, guideDiffuse, guideSpecular, guideRoughness, virtualDistance);
        vec4 rasterPosition = texelFetch(positionTex, pixel, 0);
        float specularDistance = color.a;
        bool hasSpecularDistance = specularDistance >= 0.0;
        float depth = (primarySplit && !virtualGuide) ? rasterPosition.w : texelFetch(sceneDepthTex, pixel, 0).r;
        vec4 clip = vec4(uv * 2.0 - 1.0, depth, 1.0);
        if (valid) {
            vec4 virtualClip = luminaSpecularClip(primary.surfacePos, eye,
                virtualGuide ? virtualDistance : specularDistance, cameraOffset.xyz, mat3(viewToWorld), projection);
            if (virtualGuide && virtualClip.w > 1e-6 && virtualClip.z >= 0.0 && virtualClip.z <= virtualClip.w) depth = virtualClip.z / virtualClip.w;
            if (hasSpecularDistance || virtualGuide) clip = virtualClip;
            if (primarySplit) clip = hasSpecularDistance ? luminaSpecularClip(primary.surfacePos, eye, specularDistance, cameraOffset.xyz, mat3(viewToWorld), projection) : (virtualGuide ? virtualClip : vec4(uv * 2.0 - 1.0, rasterPosition.w, 1.0));
        }
        imageStore(outputDepth, pixel, vec4(depth));
        imageStore(outputNormal, pixel, vec4(guideNormal, clamp(guideRoughness, 0.0, 1.0)));
        imageStore(outputDiffuse, pixel, vec4(clamp(guideDiffuse, 0.0, 1.0), valid && !primarySplit && !virtualGuide ? (primary.primaryEmission > 0.001 ? EMISSIVE_GUIDE_ALPHA : 1.0) : 0.0));
        imageStore(outputSpecular, pixel, vec4(clamp(guideSpecular, 0.0, 1.0), 0.0));
        imageStore(outputSpecularMotion, pixel, vec4(luminaSpecularMotion(clip, specularReprojection), 0.0, 0.0));
    }
    imageStore(outputColor, pixel, vec4(color.rgb, 1.0));
}

#endif
