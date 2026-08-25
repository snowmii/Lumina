#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D AlbedoTexture;
uniform sampler2D NormalTexture;
uniform sampler2D DepthTexture;
uniform usampler2D SceneVoxels;
uniform isampler2D SceneSections;
uniform sampler2D SceneTriangles;
uniform isampler2D SceneTriangleRanges;
uniform sampler2D BlockAtlas;

layout(std140) uniform Projection {
    mat4 ProjMat;
};

layout(std140) uniform PtSettings {
    vec4 SunDirection;
    mat4 ViewToWorld;
    ivec4 CameraBlockPosition;
    vec4 CameraOffset;
    ivec4 EmissiveInfo;
};

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

const float PI = 3.14159265359;
const float SUN_IRRADIANCE = PI;
const int MAX_SECTION_TRIANGLES = 4096;
const int TRIANGLE_TEXELS = 6;

vec3 positionAt(vec2 uv, mat4 inverseProjection) {
    float depth = texture(DepthTexture, uv).r;
    vec4 view = inverseProjection * vec4(uv * 2.0 - 1.0, depth, 1.0);
    return view.xyz / view.w;
}

vec3 viewNormalFromDepth(vec2 uv, mat4 inverseProjection) {
    vec2 texel = 1.0 / vec2(textureSize(DepthTexture, 0));
    vec3 right = positionAt(uv + vec2(texel.x, 0.0), inverseProjection);
    vec3 left = positionAt(uv - vec2(texel.x, 0.0), inverseProjection);
    vec3 up = positionAt(uv + vec2(0.0, texel.y), inverseProjection);
    vec3 down = positionAt(uv - vec2(0.0, texel.y), inverseProjection);
    return normalize(cross(right - left, up - down));
}

ivec3 positiveMod(ivec3 value, int divisor) {
    return ivec3((value.x % divisor + divisor) % divisor,
                 (value.y % divisor + divisor) % divisor,
                 (value.z % divisor + divisor) % divisor);
}

ivec3 sectionAt(ivec3 cell) {
    return ivec3(
        cell.x >= 0 ? cell.x / 16 : (cell.x - 15) / 16,
        cell.y >= 0 ? cell.y / 16 : (cell.y - 15) / 16,
        cell.z >= 0 ? cell.z / 16 : (cell.z - 15) / 16
    );
}

int sectionPage(ivec3 section) {
    ivec3 sectionSlot = positiveMod(section, 8);
    return sectionSlot.x + sectionSlot.y * 8 + sectionSlot.z * 64;
}

ivec4 sectionTag(ivec3 section) {
    int page = sectionPage(section);
    return texelFetch(SceneSections, ivec2(page % 32, page / 32), 0);
}

ivec2 cellAtlasPosition(ivec3 cell) {
    int page = sectionPage(sectionAt(cell));
    ivec3 local = positiveMod(cell, 16);
    int cellIndex = local.x + local.y * 16 + local.z * 256;
    return ivec2(
        (page % 32) * 64 + cellIndex % 64,
        (page / 32) * 64 + cellIndex / 64
    );
}

bool fullBlockAt(ivec3 cell) {
    ivec3 section = sectionAt(cell);
    ivec4 tag = sectionTag(section);
    if (tag.w == 0 || any(notEqual(tag.xyz, section))) return false;
    return texelFetch(SceneVoxels, cellAtlasPosition(cell), 0).r != 0u;
}

ivec2 triangleTexelPos(int page, int texel) {
    int pageHeight = max(EmissiveInfo.z, 1);
    return ivec2(
        (page % 4) * 256 + texel % 256,
        (page / 4) * pageHeight + texel / 256
    );
}

vec4 unpackStoredRgba(float packed, float alpha) {
    uint bits = uint(packed);
    return vec4(float(bits & 255u), float((bits >> 8) & 255u),
                float((bits >> 16) & 255u), alpha * 255.0) / 255.0;
}

vec3 trianglePosition(int page, int tri, int vert) {
    int texel = tri * TRIANGLE_TEXELS + vert * 2;
    return texelFetch(SceneTriangles, triangleTexelPos(page, texel), 0).xyz;
}

vec2 triangleUv(int page, int tri, int vert) {
    int texel = tri * TRIANGLE_TEXELS + vert * 2;
    vec4 positionAndU = texelFetch(SceneTriangles, triangleTexelPos(page, texel), 0);
    vec4 vAndColor = texelFetch(SceneTriangles, triangleTexelPos(page, texel + 1), 0);
    return vec2(positionAndU.w, vAndColor.x);
}

vec4 triangleColor(int page, int tri, int vert) {
    int texel = tri * TRIANGLE_TEXELS + vert * 2 + 1;
    vec4 data = texelFetch(SceneTriangles, triangleTexelPos(page, texel), 0);
    return unpackStoredRgba(data.y, data.z);
}

float triangleLightLevel(int page, int tri) {
    int texel = tri * TRIANGLE_TEXELS + 1;
    return texelFetch(SceneTriangles, triangleTexelPos(page, texel), 0).w;
}

bool luminaHasBrightness(float lightLevel) {
    return lightLevel > 0.001;
}

vec3 luminaDirectBrightness(vec4 texel, float lightLevel, float intensityScale) {
    if (!luminaHasBrightness(lightLevel)) return vec3(0.0);
    return texel.rgb * texel.a * (lightLevel / 15.0) * intensityScale;
}

void luminaHitOpacity(vec4 texel, out bool opaque, out bool transmits) {
    opaque = texel.a > 0.99;
    transmits = !opaque && texel.a >= 0.01;
}

bool intersectsTriangle(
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

vec3 translucentSurfaceTransmission(vec4 surface) {
    float weight = clamp(surface.a, 0.0, 1.0) * 0.5;
    return mix(vec3(1.0), clamp(surface.rgb, vec3(1.0 / 255.0), vec3(1.0)), weight) * 0.98;
}

vec3 triangleTransmissionAt(
    ivec3 cell, vec3 relativeOrigin, vec3 direction, float minDistance, float maxDistance
) {
    ivec3 section = sectionAt(cell);
    ivec4 tag = sectionTag(section);
    if (tag.w <= 1 || any(notEqual(tag.xyz, section))) return vec3(1.0);
    ivec2 range = texelFetch(SceneTriangleRanges, cellAtlasPosition(cell), 0).xy;
    if (range.y == 0) return vec3(1.0);
    int page = sectionPage(section);
    vec3 sectionOrigin = vec3(section * 16 - CameraBlockPosition.xyz);
    vec3 localOrigin = relativeOrigin - sectionOrigin;
    vec3 transmission = vec3(1.0);
    for (int triangle = 0; triangle < MAX_SECTION_TRIANGLES; ++triangle) {
        if (triangle >= range.y) break;
        int tri = range.x + triangle;
        vec3 a = trianglePosition(page, tri, 0);
        vec3 b = trianglePosition(page, tri, 1);
        vec3 c = trianglePosition(page, tri, 2);
        float distance;
        vec2 barycentric;
        if (intersectsTriangle(
            localOrigin, direction,
            a, b, c, minDistance, maxDistance, distance, barycentric
        )) {
            float weightA = 1.0 - barycentric.x - barycentric.y;
            vec2 uv = triangleUv(page, tri, 0) * weightA
                + triangleUv(page, tri, 1) * barycentric.x
                + triangleUv(page, tri, 2) * barycentric.y;
            // Atlas texel only — vertex Color is smooth lighting and washes glass transmission.
            vec4 texel = textureLod(BlockAtlas, uv, 0.0);
            float lightLevel = triangleLightLevel(page, tri);
            bool opaque;
            bool transmits;
            luminaHitOpacity(texel, opaque, transmits);
            if (opaque) return vec3(0.0);
            if (transmits && distance > 0.02) {
                transmission *= translucentSurfaceTransmission(texel);
            }
        }
    }
    return transmission;
}

vec3 traceSun(vec3 relativeOrigin, vec3 direction) {
    ivec3 relativeCell = ivec3(floor(relativeOrigin));
    ivec3 cell = CameraBlockPosition.xyz + relativeCell;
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
        // Starting inside a solid (glass texel biased into a neighbor) must not black out.
        if (i > 0 && fullBlockAt(cell)) return vec3(0.0);
        float tExit = min(sideDistance.x, min(sideDistance.y, sideDistance.z));
        float segmentStart = max(tEnter - 0.001, 0.001);
        float segmentEnd = min(tExit + 0.001, 48.0);
        if (segmentEnd >= segmentStart) {
            transmission *= triangleTransmissionAt(
                cell, relativeOrigin, direction, segmentStart, segmentEnd
            );
        }
        if (dot(transmission, transmission) <= 0.000001) return vec3(0.0);
        if (tExit > 48.0) break;
        bvec3 closest = lessThanEqual(sideDistance, vec3(tExit));
        ivec3 axis = ivec3(closest.x ? 1 : 0, closest.y ? 1 : 0, closest.z ? 1 : 0);
        cell += axis * stepDirection;
        sideDistance += vec3(axis) * inverseDirection;
        tEnter = tExit;
    }
    return transmission;
}

void main() {
    vec3 albedo = texture(AlbedoTexture, texCoord).rgb;
    mat4 inverseProjection = inverse(ProjMat);
    float depth = texture(DepthTexture, texCoord).r;

    if (depth <= 0.0) {
        fragColor = vec4(albedo, 1.0);
        return;
    }

    vec3 normal = texture(NormalTexture, texCoord).xyz;
    if (dot(normal, normal) < 0.01) {
        normal = viewNormalFromDepth(texCoord, inverseProjection);
    }

    normal = normalize(normal);
    vec3 worldNormal = normalize(mat3(ViewToWorld) * normal);
    vec3 sunDirection = normalize(SunDirection.xyz);
    vec3 viewPosition = positionAt(texCoord, inverseProjection);
    vec3 relativeWorldPosition = CameraOffset.xyz + mat3(ViewToWorld) * viewPosition;
    float nDotL = max(dot(worldNormal, sunDirection), 0.0);
    vec3 visibility = vec3(0.0);
    vec3 sunLight = vec3(0.0);
    if (nDotL > 0.0 && SunDirection.w > 0.0) {
        visibility = traceSun(relativeWorldPosition + sunDirection * 0.002, sunDirection);
        sunLight = visibility * SUN_IRRADIANCE * SunDirection.w * nDotL / PI;
    }

    fragColor = vec4(albedo + albedo * sunLight, 1.0);
}
