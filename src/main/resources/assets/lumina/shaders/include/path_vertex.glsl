#ifndef LUMINA_PATH_VERTEX_GLSL
#define LUMINA_PATH_VERTEX_GLSL

struct PathVertex {
    vec3 position;
    vec3 shadingNormal;
    vec3 geometricNormal;
    vec3 outgoing;
    LuminaSurface material;
    float subsurface;
    vec3 emission;
    float distance;
    bool valid;
};

void evaluateSkyComponents(vec3 direction, out vec3 skyEnv, out vec3 sun) {
    vec3 sky = luminaCachedSkyRadiance(direction, sunDirection.xyz);
    vec3 moon = luminaAtmosphereDisks(direction, sunDirection.xyz, 0.0, -sunDirection.xyz,
        celestialParams.y, celestialParams.z);
    skyEnv = sky + moon;
    float sunElevation = asin(clamp(sunDirection.y, -1.0, 1.0));
    float sunOverlap = luminaSunHorizonOverlap(sunElevation, LUMINA_HORIZON_OFFSET, celestialParams.z);
    float sunTarget = sunOverlap > 0.0 ? max(celestialParams.x * sunOverlap, 1.0e-8) : 0.0;
    sun = sunTarget > 0.0
        ? luminaSunDiskRadiance(direction, sunDirection.xyz, sunTarget, celestialParams.z)
            * luminaCachedCelestialTransmittance(false)
        : vec3(0.0);
}

vec3 evaluateSky(vec3 direction) {
    vec3 skyEnv, sun;
    evaluateSkyComponents(direction, skyEnv, sun);
    return skyEnv + sun;
}

float primaryFeedbackDepth(PathVertex primary) {
    if (!primary.valid) return 0.0;
    vec3 viewPos = transpose(mat3(viewToWorld)) * (primary.position - cameraOffset.xyz);
    vec4 clip = projection * vec4(viewPos, 1.0);
    return clip.w > 0.0 ? clip.z / clip.w : 0.0;
}

bool subsurfaceEnabled() {
    return (samplingInfo.x & 2) != 0;
}

PathVertex vertexFromHit(LuminaBounceHit hit, vec3 direction, float blockLightIntensity) {
    PathVertex v;
    v.position = hit.position;
    v.outgoing = -direction;
    bool windingFrontFace = dot(hit.geometricNormal, v.outgoing) >= 0.0;
    v.geometricNormal = normalize(windingFrontFace ? hit.geometricNormal : -hit.geometricNormal);
    LuminaHitSurface hitSurface = luminaSurfaceFromRayHit(
        hit,
        v.geometricNormal,
        windingFrontFace ? hit.tangentHandedness : -hit.tangentHandedness,
        v.outgoing,
        float((uint(samplingInfo.x) >> 16u) & 255u) / 255.0,
        hit.position + vec3(sceneData.xyz & 63) * 16.0
    );
    v.shadingNormal = luminaOrientShadingNormalToView(hitSurface.shadingNormal, v.geometricNormal, v.outgoing);
    if (hit.particle) {
        v.geometricNormal = vec3(0.0, 1.0, 0.0);
        v.shadingNormal = vec3(0.0, 1.0, 0.0);
        v.outgoing.y = abs(v.outgoing.y);
    }
    v.material = hitSurface.material;
    v.subsurface = 0.0;
    if (hit.blockMaterial && (!hit.thin || !subsurfaceEnabled())) {
        if (!hit.thin && subsurfaceEnabled()) {
            v.subsurface = clamp(v.material.diffuseWeight, 0.0, 1.0) * clamp(v.material.transmissionWeight, 0.0, 1.0);
            v.material.diffuseWeight = clamp(v.material.diffuseWeight, 0.0, 1.0) - v.subsurface;
        }
        v.material.transmissionWeight = 0.0;
    }
    if (hit.blockMaterial && hit.emissionLevel < 0.0) hit.emissionLevel = -hit.emissionLevel * hitSurface.atlasEmission;
    v.emission = evaluateHitEmission(hit, direction, blockLightIntensity);
    v.distance = hit.distance;
    v.valid = luminaFinite(v.position) && luminaFinite(v.shadingNormal) && luminaFinite(v.geometricNormal);
    return v;
}

PathVertex subsurfaceExitVertex(vec3 exitPos, vec3 exitNormal) {
    PathVertex v;
    v.position = exitPos;
    v.geometricNormal = exitNormal;
    v.shadingNormal = exitNormal;
    v.outgoing = exitNormal;
    v.material = luminaSurfaceFromPrimary(vec3(1.0), vec3(0.0), 1.0, 1.0);
    v.subsurface = 0.0;
    v.emission = vec3(0.0);
    v.distance = 0.0;
    v.valid = true;
    return v;
}

PathVertex terminalVertexFromHit(LuminaBounceHit hit, vec3 direction, float blockLightIntensity) {
    PathVertex v;
    v.position = hit.position;
    if (hit.blockMaterial) hit.emissionLevel = luminaResolveEmissionLevel(hit.emissionLevel, hit.uv, hit.lod);
    v.emission = evaluateHitEmission(hit, direction, blockLightIntensity);
    v.distance = hit.distance;
    v.valid = luminaFinite(v.position) && luminaFinite(normalize(hit.geometricNormal));
    return v;
}

bool pathSurvivesRoulette(inout vec3 throughput, inout uint seed, out float rrScale) {
    rrScale = 1.0;
    float strength = max(max(throughput.r, throughput.g), throughput.b);
    if ((samplingInfo.z & 8) == 0 || strength >= 1.0) return true;
    float survival = max(strength, 0.05);
    if (luminaNextFloat(seed) >= survival) return false;
    rrScale = 1.0 / survival;
    throughput *= rrScale;
    return true;
}

bool pathSurvivesRoulette(inout vec3 throughput, inout uint seed) {
    float unusedScale;
    return pathSurvivesRoulette(throughput, seed, unusedScale);
}

bool sharcFootprintEligible(float cameraDistance, float footprint) {
    return footprint >= SHARC_QUERY_FOOTPRINT_SCALE * float(1u << sharcLevel(cameraDistance));
}

uint sharcVertexEntry(vec3 position, vec3 geometricNormal, float linearRoughness, float cameraDistance, bool insert) {
    if (linearRoughness < LUMINA_GLOSSY_ROUGHNESS) return SHARC_NONE;
    return sharcFind(sharcKey(position, geometricNormal, sceneData.xyz, cameraDistance), insert);
}

uint sharcVertexEntry(PathVertex vertex, float cameraDistance, bool insert) {
    return sharcVertexEntry(vertex.position, vertex.geometricNormal, vertex.material.linearRoughness, cameraDistance, insert);
}

void storeRrSurfaceGuides(ivec2 pixel, vec3 guideNormal, float guideRoughness,
    vec3 guideDiffuse, vec3 guideSpecular, float diffuseAlpha) {
    // DLSS-RR's roughness guide is perceptual roughness (GGX alpha = r^2), as RTXPT's u_RRNormalsAndRoughness writes it.
    imageStore(outputNormal, pixel, vec4(guideNormal, sqrt(clamp(guideRoughness, 0.0, 1.0))));
    imageStore(outputDiffuse, pixel, vec4(clamp(guideDiffuse, 0.0, 1.0), diffuseAlpha));
    imageStore(outputSpecular, pixel, vec4(clamp(guideSpecular, 0.0, 1.0), 0.0));
}

void storeRrGuides(ivec2 pixel, float depth, vec3 guideNormal, float guideRoughness,
    vec3 guideDiffuse, vec3 guideSpecular, float diffuseAlpha) {
    imageStore(outputDepth, pixel, vec4(depth));
    storeRrSurfaceGuides(pixel, guideNormal, guideRoughness, guideDiffuse, guideSpecular, diffuseAlpha);
}

bool specularGuideMirror(PathVertex vertex) {
    return vertex.subsurface <= 0.0 && luminaExactDelta(vertex.material);
}

float rrMaterialRoughness(PathVertex vertex) {
    return specularGuideMirror(vertex) ? 0.0 : luminaClampRoughness(vertex.material.linearRoughness);
}

void writePrimaryRrGuides(ivec2 pixel, PathVertex primary, float depth, bool writeDepth) {
    vec3 guideNormal = primary.valid ? primary.shadingNormal : normalize(mat3(viewToWorld) * vec3(0.0, 0.0, 1.0));
    float guideRoughness = primary.valid ? rrMaterialRoughness(primary) : 1.0;
    vec3 guideDiffuse = primary.valid ? primary.material.diffuseAlbedo * (primary.material.diffuseWeight + primary.subsurface) : vec3(1.0);
    vec3 guideSpecular = primary.valid && dot(primary.shadingNormal, primary.outgoing) > 0.0
        ? directionalSpecularGuide(primary.material, primary.shadingNormal, primary.outgoing)
        : vec3(0.0);
    float diffuseAlpha = primary.valid
        ? (dot(primary.emission, primary.emission) > 0.0 ? EMISSIVE_GUIDE_ALPHA : 1.0)
        : 0.0;
    if (writeDepth) {
        storeRrGuides(pixel, depth, guideNormal, guideRoughness, guideDiffuse, guideSpecular, diffuseAlpha);
    } else {
        storeRrSurfaceGuides(pixel, guideNormal, guideRoughness, guideDiffuse, guideSpecular, diffuseAlpha);
    }
}

void writePrimaryRrGuides(ivec2 pixel, PathVertex primary, float depth) {
    writePrimaryRrGuides(pixel, primary, depth, true);
}


bool specularGuideSurface(PathVertex vertex) {
    return vertex.valid && luminaGlossy(vertex.material);
}

vec3 specularGuideEye() { return cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz; }

void writeSpecularGuideStart(ivec2 pixel, bool glossy, float fillGateDepth) {
    imageStore(specularHitDistance, pixel,
        vec4(0.0, glossy ? SPECULAR_GUIDE_HOLE : SPECULAR_GUIDE_NONE, fillGateDepth, 0.0));
}

float writeSpecularHop(ivec2 pixel, vec3 viewDirection, float unfolded, bool mirrorGuides,
    float primaryDepth, float fillGateDepth) {
    unfolded = min(unfolded, LUMINA_SPECULAR_SKY);
    imageStore(specularHitDistance, pixel,
        vec4(unfolded, mirrorGuides ? SPECULAR_GUIDE_MIRROR : SPECULAR_GUIDE_SAMPLED, fillGateDepth, 0.0));
    if (!mirrorGuides) return primaryDepth;
    if (unfolded >= LUMINA_SPECULAR_SKY) return 0.0;
    vec4 clip = luminaSpecularClip(specularGuideEye(), viewDirection, unfolded, cameraOffset.xyz,
        mat3(viewToWorld), projection);
    return clip.w > 1.0e-6 && clip.z >= 0.0 && clip.z <= clip.w ? clip.z / clip.w : primaryDepth;
}

float writeSpecularHop(ivec2 pixel, vec3 viewDirection, float unfolded, bool mirrorGuides, float primaryDepth) {
    return writeSpecularHop(pixel, viewDirection, unfolded, mirrorGuides, primaryDepth,
        imageLoad(specularHitDistance, pixel).z);
}

void writeReflectedSkyGuide(ivec2 pixel, vec3 viewDirection, bool mirrorGuides, float primaryDepth) {
    float depth = writeSpecularHop(pixel, viewDirection, LUMINA_SPECULAR_SKY, mirrorGuides, primaryDepth);
    if (!mirrorGuides) return;
    storeRrGuides(pixel, depth, normalize(mat3(viewToWorld) * vec3(0.0, 0.0, 1.0)), 1.0, vec3(1.0), vec3(0.0), 0.0);
}

void writeReflectedRrGuides(ivec2 pixel, vec3 viewDirection, float unfolded, PathVertex reflected,
    bool mirrorGuides, float primaryDepth) {
    float depth = writeSpecularHop(pixel, viewDirection, unfolded, mirrorGuides, primaryDepth);
    if (!mirrorGuides) return;
    vec3 diffuse = reflected.material.diffuseAlbedo * (reflected.material.diffuseWeight + reflected.subsurface);
    vec3 specular = dot(reflected.shadingNormal, reflected.outgoing) > 0.0
        ? directionalSpecularGuide(reflected.material, reflected.shadingNormal, reflected.outgoing)
        : vec3(0.0);
    storeRrGuides(pixel, depth, reflected.shadingNormal, rrMaterialRoughness(reflected), diffuse, specular, 0.0);
}

float subsurfaceDiffuseProb(PathVertex vertex, float totalDiff, float nDotV) {
    float specProbWeight = (nDotV > 0.0 && luminaLuminance(vertex.material.specularF0) > 1.0e-8)
        ? luminaLuminance(luminaSchlickFresnel(vertex.material.specularF0, nDotV))
        : 0.0;
    float diffProbWeight = clamp(totalDiff, 0.0, 1.0)
        * luminaLuminance(vertex.material.diffuseAlbedo) * (1.0 - specProbWeight);
    float probSum = diffProbWeight + specProbWeight;
    return (probSum > 1.0e-8 && specProbWeight > 1.0e-8)
        ? min(clamp(diffProbWeight / probSum, 0.10, 0.90), luminaSmoothDiffuseCeiling(vertex.material))
        : 1.0;
}

LuminaBsdfSample pathSampleContinuation(PathVertex vertex, int diffuseRemaining, int bouncesRemaining, inout uint seed) {
    if (vertex.subsurface <= 0.0) {
        return luminaSampleBsdf(vertex.material, vertex.shadingNormal, vertex.geometricNormal, vertex.outgoing,
            diffuseRemaining, bouncesRemaining, seed);
    }
    float diffuseReflection = vertex.material.diffuseWeight;
    float totalDiffuse = diffuseReflection + vertex.subsurface;
    float pDiffuse = subsurfaceDiffuseProb(vertex, totalDiffuse, dot(vertex.shadingNormal, vertex.outgoing));
    vec2 probabilities = vec2(pDiffuse * diffuseReflection / totalDiffuse, 1.0 - pDiffuse);
    LuminaBsdfSample s = luminaSampleBsdf(vertex.material, vertex.shadingNormal, vertex.geometricNormal, vertex.outgoing,
        probabilities, diffuseRemaining < bouncesRemaining, false, seed);
    if (s.pdf > 0.0 && atEnabled()) {
        s.misPdf = luminaBsdfPdf(vertex.material, vertex.shadingNormal, vertex.outgoing, s.direction);
    }
    return s;
}

#endif
