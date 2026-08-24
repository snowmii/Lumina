#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D AlbedoTexture;
uniform sampler2D NormalTexture;
uniform sampler2D DepthTexture;
uniform usampler2D SceneVoxels;
uniform isampler2D SceneSections;
uniform sampler2D SceneTriangles;
uniform isampler2D SceneTriangleRanges;
uniform sampler2D EmissiveLights;
uniform isampler2D EmissiveRanges;
uniform sampler2D BlockAtlas;
uniform sampler2D EmissiveHistory;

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
// lightAttempts from CameraBlockPosition.w (1 or 8)
const float EMISSIVE_RADIANCE = PI;
const float ACCUM_BLEND = 0.22;
const float ACCUM_DECAY = 0.90;
const int MAX_EMISSIVE_TRIANGLES = 8192;
const int MAX_SECTION_TRIANGLES = 4096;
const int TRIANGLE_TEXELS = 6;
const int EMISSIVE_ATLAS_WIDTH = 1024;

uint wangHash(uint seed) {
    seed += seed << 10u;
    seed ^= seed >> 6u;
    seed += seed << 3u;
    seed ^= seed >> 11u;
    seed += seed << 15u;
    return seed;
}

float nextFloat(inout uint seed) {
    seed = wangHash(seed);
    return float(seed) * (1.0 / 4294967296.0);
}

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

ivec2 emissiveTexelPos(int triangle, int texel) {
    int linear = triangle * TRIANGLE_TEXELS + texel;
    return ivec2(linear % EMISSIVE_ATLAS_WIDTH, linear / EMISSIVE_ATLAS_WIDTH);
}

vec3 emissivePosition(int triangle, int vertex) {
    return texelFetch(EmissiveLights, emissiveTexelPos(triangle, vertex * 2), 0).xyz;
}

vec2 emissiveUv(int triangle, int vertex) {
    vec4 positionAndU = texelFetch(EmissiveLights, emissiveTexelPos(triangle, vertex * 2), 0);
    vec4 vAndColor = texelFetch(EmissiveLights, emissiveTexelPos(triangle, vertex * 2 + 1), 0);
    return vec2(positionAndU.w, vAndColor.x);
}

vec4 emissiveTint(int triangle, int vertex) {
    vec4 data = texelFetch(EmissiveLights, emissiveTexelPos(triangle, vertex * 2 + 1), 0);
    return unpackStoredRgba(data.y, data.z);
}

float emissiveLevel(int triangle) {
    return texelFetch(EmissiveLights, emissiveTexelPos(triangle, 1), 0).w;
}


ivec2 emissiveRangeAt(ivec3 section) {
    int page = sectionPage(section);
    return texelFetch(EmissiveRanges, ivec2(page % 32, page / 32), 0).xy;
}

// Sample only lights in the surface's ±1 section neighborhood (block light ≤15).
int pickLocalEmissive(vec3 absSurface, inout uint seed, out int poolCount) {
    ivec3 centerSection = sectionAt(ivec3(floor(absSurface)));
    int starts[27];
    int counts[27];
    int buckets = 0;
    poolCount = 0;
    for (int dz = -1; dz <= 1; ++dz) {
        for (int dy = -1; dy <= 1; ++dy) {
            for (int dx = -1; dx <= 1; ++dx) {
                ivec2 range = emissiveRangeAt(centerSection + ivec3(dx, dy, dz));
                if (range.y > 0) {
                    starts[buckets] = range.x;
                    counts[buckets] = range.y;
                    poolCount += range.y;
                    buckets++;
                }
            }
        }
    }
    if (poolCount <= 0) return -1;
    int pick = min(int(nextFloat(seed) * float(poolCount)), poolCount - 1);
    for (int i = 0; i < 27; ++i) {
        if (i >= buckets) break;
        if (pick < counts[i]) return starts[i] + pick;
        pick -= counts[i];
    }
    return starts[0];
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

bool luminaHitEmissive(vec4 texel, float lightLevel) {
    return lightLevel > 0.001 && texel.a > 0.001;
}

bool luminaHitBlocks(vec4 texel, float lightLevel) {
    return lightLevel <= 0.001 && texel.a >= 0.95;
}

bool luminaHitTransmits(vec4 texel, float lightLevel) {
    return lightLevel <= 0.001 && texel.a >= 0.02 && texel.a < 0.95;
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
            if (luminaHitBlocks(texel, lightLevel)) return vec3(0.0);
            if (luminaHitTransmits(texel, lightLevel) && distance > 0.02) {
                transmission *= translucentSurfaceTransmission(texel);
            }
        }
    }
    return transmission;
}

vec3 traceToLight(vec3 relativeOrigin, vec3 direction, float maxDistance, ivec3 lightCell) {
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
    for (int i = 0; i < 32; ++i) {
        if (all(equal(cell, lightCell))) return transmission;
        // Starting inside a solid (glass texel biased into a neighbor) must not black out.
        if (i > 0 && fullBlockAt(cell)) return vec3(0.0);
        float tExit = min(sideDistance.x, min(sideDistance.y, sideDistance.z));
        float segmentStart = max(tEnter - 0.001, 0.001);
        float segmentEnd = min(tExit + 0.001, maxDistance);
        if (segmentEnd >= segmentStart) {
            transmission *= triangleTransmissionAt(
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
    return vec3(0.0);
}

// Screen texel sitting on an emissive face — sample its block-atlas texel directly.
bool surfaceEmissiveRadiance(vec3 relativeOrigin, vec3 worldNormal, out vec3 radiance) {
    radiance = vec3(0.0);
    vec3 direction = -normalize(worldNormal);
    vec3 origin = relativeOrigin + worldNormal * 0.002;
    vec3 absOrigin = origin + vec3(CameraBlockPosition.xyz);
    ivec3 centerSection = sectionAt(ivec3(floor(absOrigin)));
    vec3 cameraBlock = vec3(CameraBlockPosition.xyz);
    float bestT = 0.05;
    for (int dz = -1; dz <= 1; ++dz) {
        for (int dy = -1; dy <= 1; ++dy) {
            for (int dx = -1; dx <= 1; ++dx) {
                ivec2 range = emissiveRangeAt(centerSection + ivec3(dx, dy, dz));
                for (int i = 0; i < MAX_EMISSIVE_TRIANGLES; ++i) {
                    if (i >= range.y) break;
                    int triangle = range.x + i;
                    vec3 a = emissivePosition(triangle, 0) - cameraBlock;
                    vec3 b = emissivePosition(triangle, 1) - cameraBlock;
                    vec3 c = emissivePosition(triangle, 2) - cameraBlock;
                    float distance;
                    vec2 barycentric;
                    if (!intersectsTriangle(origin, direction, a, b, c, 0.001, bestT, distance, barycentric)) {
                        continue;
                    }
                    float weightA = 1.0 - barycentric.x - barycentric.y;
                    vec2 sampleUv = emissiveUv(triangle, 0) * weightA
                        + emissiveUv(triangle, 1) * barycentric.x
                        + emissiveUv(triangle, 2) * barycentric.y;
                    vec4 emitter = textureLod(BlockAtlas, sampleUv, 0.0);
                    if (emitter.a <= 0.001) continue;
                    float level = emissiveLevel(triangle);
                    bestT = distance;
                    radiance = emitter.rgb * emitter.a * (level / 15.0) * EMISSIVE_RADIANCE * CameraOffset.w;
                }
            }
        }
    }
    return dot(radiance, radiance) > 1.0e-8;
}

void main() {
    float depth = texture(DepthTexture, texCoord).r;
    if (depth <= 0.0) {
        fragColor = vec4(0.0);
        return;
    }

    vec3 albedo = texture(AlbedoTexture, texCoord).rgb;
    mat4 inverseProjection = inverse(ProjMat);

    vec3 normal = texture(NormalTexture, texCoord).xyz;
    if (dot(normal, normal) < 0.01) {
        normal = viewNormalFromDepth(texCoord, inverseProjection);
    }

    normal = normalize(normal);
    vec3 worldNormal = normalize(mat3(ViewToWorld) * normal);
    vec3 viewPosition = positionAt(texCoord, inverseProjection);
    vec3 surfacePos = CameraOffset.xyz + mat3(ViewToWorld) * viewPosition;
    vec3 absSurface = surfacePos + vec3(CameraBlockPosition.xyz);

    vec3 selfRadiance;
    if (surfaceEmissiveRadiance(surfacePos, worldNormal, selfRadiance)) {
        fragColor = vec4(albedo * selfRadiance / PI, 1.0);
        return;
    }

    int count = EmissiveInfo.x;
    int rays = clamp(EmissiveInfo.w, 1, 16);
    vec3 emissiveLight = vec3(0.0);

    uint seed = wangHash(
        uint(gl_FragCoord.x) * 1973u
        ^ uint(gl_FragCoord.y) * 9277u
        ^ uint(EmissiveInfo.y) * 26699u
    );
    for (int ray = 0; ray < 16; ++ray) {
        if (ray >= rays || count <= 0) break;
        // Next-room lights share the ±1 section pool and steal uniform picks.
        // Retry until a candidate survives visibility (or attempts run out).
        int lightAttempts = clamp(CameraBlockPosition.w, 1, 8);
        for (int attempt = 0; attempt < lightAttempts; ++attempt) {
            int poolCount;
            int chosenTriangle = pickLocalEmissive(absSurface, seed, poolCount);
            if (chosenTriangle < 0 || poolCount <= 0) break;
            vec3 a = emissivePosition(chosenTriangle, 0);
            vec3 b = emissivePosition(chosenTriangle, 1);
            vec3 c = emissivePosition(chosenTriangle, 2);
            vec3 normalVector = cross(b - a, c - a);
            float area = 0.5 * length(normalVector);
            vec3 faceNormal = normalize(normalVector);
            vec3 center = (a + b + c) / 3.0;
            float radius = max(length(a - center), max(length(b - center), length(c - center)));
            float root = sqrt(nextFloat(seed));
            vec3 barycentric = vec3(1.0 - root, root * (1.0 - nextFloat(seed)), 0.0);
            barycentric.z = 1.0 - barycentric.x - barycentric.y;
            vec3 sampleWorld = a * barycentric.x + b * barycentric.y + c * barycentric.z;
            vec2 sampleUv = emissiveUv(chosenTriangle, 0) * barycentric.x
                + emissiveUv(chosenTriangle, 1) * barycentric.y
                + emissiveUv(chosenTriangle, 2) * barycentric.z;
            vec4 emitter = textureLod(BlockAtlas, sampleUv, 0.0);
            vec3 sampleRelative = sampleWorld - vec3(CameraBlockPosition.xyz);
            vec3 toLight = sampleRelative - surfacePos;
            float dist = length(toLight);
            float level = emissiveLevel(chosenTriangle);
            bool frontFacing = area > 0.000001 && dot(normalVector, absSurface - center) > 0.0;
            bool inRange = length(center - absSurface) <= level + radius && dist <= level;
            if (!(frontFacing && inRange && emitter.a > 0.001 && dist > 0.001)) continue;

            vec3 direction = toLight / dist;
            float nDotLSigned = dot(worldNormal, direction);
            float nDotL = abs(nDotLSigned);
            float nDotEmit = max(dot(faceNormal, -direction), 0.0);
            if (nDotL <= 0.0 || nDotEmit <= 0.0) continue;

            // Bias along the shadow direction — normal bias from glass walks into
            // the solid neighbor and the first DDA cell is an instant miss.
            vec3 origin = surfacePos + direction * 0.002;
            toLight = sampleRelative - origin;
            dist = length(toLight);
            direction = toLight / max(dist, 1e-8);
            ivec3 chosenCell = ivec3(floor(sampleWorld - faceNormal * 0.002));
            vec3 visibility = traceToLight(origin, direction, dist, chosenCell);
            if (dot(visibility, visibility) <= 1.0e-8) continue;

            vec3 radiance = emitter.rgb * emitter.a * (level / 15.0) * EMISSIVE_RADIANCE * CameraOffset.w;
            emissiveLight += visibility * radiance * nDotL * nDotEmit * (float(poolCount) * area / max(dist * dist, 0.0001));
            break;
        }
    }

    emissiveLight /= float(rays);
    fragColor = vec4(albedo * emissiveLight / PI, 1.0);
    vec3 sampleColor = fragColor.rgb;
    vec3 prev = texture(EmissiveHistory, texCoord).rgb;
    bool hit = dot(sampleColor, sampleColor) > 1.0e-8;
    fragColor = vec4(hit ? mix(prev, sampleColor, ACCUM_BLEND) : prev * ACCUM_DECAY, 1.0);
}
