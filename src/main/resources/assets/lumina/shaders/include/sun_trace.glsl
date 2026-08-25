// Shared sun visibility DDA (camera-block-relative space). Included by sun_ray_hw.comp.
#ifndef LUMINA_SUN_TRACE_GLSL
#define LUMINA_SUN_TRACE_GLSL

const float LUMINA_SUN_IRRADIANCE = 3.14159265359;
const float LUMINA_SUN_MAX_DISTANCE = 48.0;
const int LUMINA_MAX_SECTION_TRIANGLES = 4096;
const int LUMINA_TRIANGLE_TEXELS = 6;

ivec3 luminaPositiveMod(ivec3 value, int divisor) {
    return ivec3((value.x % divisor + divisor) % divisor,
                 (value.y % divisor + divisor) % divisor,
                 (value.z % divisor + divisor) % divisor);
}

ivec3 luminaSectionAt(ivec3 cell) {
    return ivec3(
        cell.x >= 0 ? cell.x / 16 : (cell.x - 15) / 16,
        cell.y >= 0 ? cell.y / 16 : (cell.y - 15) / 16,
        cell.z >= 0 ? cell.z / 16 : (cell.z - 15) / 16
    );
}

int luminaSectionPage(ivec3 section) {
    ivec3 sectionSlot = luminaPositiveMod(section, 8);
    return sectionSlot.x + sectionSlot.y * 8 + sectionSlot.z * 64;
}

ivec4 luminaSectionTag(ivec3 section) {
    int page = luminaSectionPage(section);
    return texelFetch(sceneSections, ivec2(page % 32, page / 32), 0);
}

ivec2 luminaCellAtlasPosition(ivec3 cell) {
    int page = luminaSectionPage(luminaSectionAt(cell));
    ivec3 local = luminaPositiveMod(cell, 16);
    int cellIndex = local.x + local.y * 16 + local.z * 256;
    return ivec2(
        (page % 32) * 64 + cellIndex % 64,
        (page / 32) * 64 + cellIndex / 64
    );
}

bool luminaFullBlockAt(ivec3 cell) {
    ivec3 section = luminaSectionAt(cell);
    ivec4 tag = luminaSectionTag(section);
    if (tag.w == 0 || any(notEqual(tag.xyz, section))) return false;
    return texelFetch(sceneVoxels, luminaCellAtlasPosition(cell), 0).r != 0u;
}

ivec2 luminaTriangleTexelPos(int page, int texel) {
    int pageHeight = max(cameraBlockPosition.w, 1);
    return ivec2(
        (page % 4) * 256 + texel % 256,
        (page / 4) * pageHeight + texel / 256
    );
}

vec4 luminaUnpackStoredRgba(float packed, float alpha) {
    uint bits = uint(packed);
    return vec4(float(bits & 255u), float((bits >> 8) & 255u),
                float((bits >> 16) & 255u), alpha * 255.0) / 255.0;
}

vec3 luminaTrianglePosition(int page, int tri, int vert) {
    int texel = tri * LUMINA_TRIANGLE_TEXELS + vert * 2;
    return texelFetch(sceneTriangles, luminaTriangleTexelPos(page, texel), 0).xyz;
}

vec2 luminaTriangleUv(int page, int tri, int vert) {
    int texel = tri * LUMINA_TRIANGLE_TEXELS + vert * 2;
    vec4 positionAndU = texelFetch(sceneTriangles, luminaTriangleTexelPos(page, texel), 0);
    vec4 vAndColor = texelFetch(sceneTriangles, luminaTriangleTexelPos(page, texel + 1), 0);
    return vec2(positionAndU.w, vAndColor.x);
}

vec4 luminaTriangleColor(int page, int tri, int vert) {
    int texel = tri * LUMINA_TRIANGLE_TEXELS + vert * 2 + 1;
    vec4 data = texelFetch(sceneTriangles, luminaTriangleTexelPos(page, texel), 0);
    return luminaUnpackStoredRgba(data.y, data.z);
}

float luminaTriangleLightLevel(int page, int tri) {
    int texel = tri * LUMINA_TRIANGLE_TEXELS + 1;
    return texelFetch(sceneTriangles, luminaTriangleTexelPos(page, texel), 0).w;
}

bool luminaIntersectsTriangle(
    vec3 origin, vec3 direction, vec3 a, vec3 b, vec3 c,
    float minDistance, float maxDistance, out float distance, out vec2 barycentric
) {
    vec3 edge1 = b - a;
    vec3 edge2 = c - a;
    vec3 p = cross(direction, edge2);
    float determinant = dot(edge1, p);
    if (abs(determinant) < 0.000001) return false;
    float inverseDeterminant = 1.0 / determinant;
    vec3 t = origin - a;
    float u = dot(t, p) * inverseDeterminant;
    if (u < 0.0 || u > 1.0) return false;
    vec3 q = cross(t, edge1);
    float v = dot(direction, q) * inverseDeterminant;
    if (v < 0.0 || u + v > 1.0) return false;
    distance = dot(edge2, q) * inverseDeterminant;
    barycentric = vec2(u, v);
    return distance >= minDistance && distance <= maxDistance;
}

#include "lumina_atlas_hit.glsl"

vec3 luminaTranslucentSurfaceTransmission(vec4 surface) {
    float weight = clamp(surface.a, 0.0, 1.0) * 0.5;
    return mix(vec3(1.0), clamp(surface.rgb, vec3(1.0 / 255.0), vec3(1.0)), weight) * 0.98;
}

vec3 luminaTriangleTransmissionAt(
    ivec3 cell, vec3 relativeOrigin, vec3 direction, float minDistance, float maxDistance
) {
    ivec3 section = luminaSectionAt(cell);
    ivec4 tag = luminaSectionTag(section);
    if (tag.w <= 1 || any(notEqual(tag.xyz, section))) return vec3(1.0);
    ivec2 range = texelFetch(sceneTriangleRanges, luminaCellAtlasPosition(cell), 0).xy;
    if (range.y == 0) return vec3(1.0);
    int page = luminaSectionPage(section);
    vec3 sectionOrigin = vec3(section * 16 - cameraBlockPosition.xyz);
    vec3 localOrigin = relativeOrigin - sectionOrigin;
    vec3 transmission = vec3(1.0);
    for (int triangle = 0; triangle < LUMINA_MAX_SECTION_TRIANGLES; ++triangle) {
        if (triangle >= range.y) break;
        int tri = range.x + triangle;
        vec3 a = luminaTrianglePosition(page, tri, 0);
        vec3 b = luminaTrianglePosition(page, tri, 1);
        vec3 c = luminaTrianglePosition(page, tri, 2);
        float distance;
        vec2 barycentric;
        if (luminaIntersectsTriangle(
            localOrigin, direction,
            a, b, c, minDistance, maxDistance, distance, barycentric
        )) {
            float weightA = 1.0 - barycentric.x - barycentric.y;
            vec2 uv = luminaTriangleUv(page, tri, 0) * weightA
                + luminaTriangleUv(page, tri, 1) * barycentric.x
                + luminaTriangleUv(page, tri, 2) * barycentric.y;
            // Atlas texel only — vertex Color is smooth lighting and washes glass transmission.
            vec4 texel = textureLod(blockAtlas, uv, 0.0);
            float lightLevel = luminaTriangleLightLevel(page, tri);
            bool opaque;
            bool transmits;
            luminaHitOpacity(texel, false, opaque, transmits);
            if (opaque) return vec3(0.0);
            if (transmits && distance > 0.02) {
                transmission *= luminaTranslucentSurfaceTransmission(texel);
            }
        }
    }
    return transmission;
}

vec3 luminaTrace(vec3 relativeOrigin, vec3 direction, float maxDistance, ivec3 targetCell, bool stopAtTarget) {
    ivec3 relativeCell = ivec3(floor(relativeOrigin));
    ivec3 cell = cameraBlockPosition.xyz + relativeCell;
    ivec3 stepDirection = ivec3(sign(direction));
    vec3 inverseDirection = 1.0 / max(abs(direction), vec3(0.000001));
    vec3 sideDistance = (mix(vec3(relativeCell), vec3(relativeCell + 1), greaterThan(direction, vec3(0.0))) - relativeOrigin)
        * sign(direction) * inverseDirection;
    if (stepDirection.x == 0) sideDistance.x = 1e30;
    if (stepDirection.y == 0) sideDistance.y = 1e30;
    if (stepDirection.z == 0) sideDistance.z = 1e30;

    vec3 transmission = vec3(1.0);
    float tEnter = 0.0;
    for (int i = 0; i < 96; ++i) {
        if (stopAtTarget && all(equal(cell, targetCell))) return transmission;
        // Starting inside a solid (glass texel biased into a neighbor) must not black out.
        if (i > 0 && luminaFullBlockAt(cell)) return vec3(0.0);
        float tExit = min(sideDistance.x, min(sideDistance.y, sideDistance.z));
        // Faces lie on voxel planes (0.01 inward is cell ownership only). Hit t can sit
        // slightly before tEnter / after tExit — pad both ends so near+far faces stay stable.
        float segmentStart = max(tEnter - 0.001, 0.001);
        float segmentEnd = min(tExit + 0.001, maxDistance);
        if (segmentEnd >= segmentStart) {
            transmission *= luminaTriangleTransmissionAt(
                cell, relativeOrigin, direction, segmentStart, segmentEnd
            );
        }
        if (dot(transmission, transmission) <= 0.000001) return vec3(0.0);
        if (tExit >= maxDistance) return transmission;
        bvec3 closest = lessThanEqual(sideDistance, vec3(tExit));
        ivec3 axis = ivec3(closest.x ? 1 : 0, closest.y ? 1 : 0, closest.z ? 1 : 0);
        cell += axis * stepDirection;
        sideDistance += vec3(axis) * inverseDirection;
        tEnter = tExit;
    }
    return transmission;
}

vec3 luminaTraceSun(vec3 relativeOrigin, vec3 direction) {
    return luminaTrace(relativeOrigin, direction, LUMINA_SUN_MAX_DISTANCE, ivec3(0), false);
}

vec3 luminaTraceToLight(vec3 relativeOrigin, vec3 direction, float maxDistance, ivec3 lightCell) {
    return luminaTrace(relativeOrigin, direction, maxDistance, lightCell, true);
}

vec3 luminaSunLight(vec3 visibility, float nDotL, float sunIntensity) {
    if (nDotL <= 0.0 || sunIntensity <= 0.0) return vec3(0.0);
    return visibility * LUMINA_SUN_IRRADIANCE * sunIntensity * nDotL / LUMINA_SUN_IRRADIANCE;
}

vec3 luminaShadeSun(vec3 albedo, vec3 visibility, float nDotL, float sunIntensity) {
    vec3 sunLight = luminaSunLight(visibility, nDotL, sunIntensity);
    return albedo + albedo * sunLight;
}

#endif
