#ifndef LUMINA_PARALLAX_GLSL
#define LUMINA_PARALLAX_GLSL

// World units (one block). Zero disables relief in both raster and ray-hit shading.
#ifndef LUMINA_RELIEF_DEPTH
#define LUMINA_RELIEF_DEPTH 0.05
#endif

vec3 luminaDecodeNormalXY(vec2 encoded) {
    vec2 xy = encoded * 2.0 - 1.0;
    return normalize(vec3(xy, sqrt(max(1.0 - dot(xy, xy), 0.0))));
}

// The same surface-to-UV differential works for raster derivatives and triangle edges,
// including mirrored, rotated, stretched and non-axis-aligned UVs.
vec2 luminaReliefOffset(vec3 e1, vec3 e2, vec2 uv1, vec2 uv2, vec3 outgoing, float depthMultiplier) {
    vec3 area = cross(e1, e2);
    float area2 = dot(area, area);
    if (area2 <= 1.0e-30) return vec2(0.0);
    vec3 n = area * inversesqrt(area2);
    float facing = abs(dot(n, outgoing));
    vec2 projected = uv1 * dot(outgoing, cross(e2, area)) / area2
        + uv2 * dot(outgoing, cross(area, e1)) / area2;
    return -projected * LUMINA_RELIEF_DEPTH * depthMultiplier * smoothstep(0.03, 0.15, facing) / max(facing, 0.03);
}

float luminaReliefDepthAt(sampler2DArray atlas, vec2 uv) {
    ivec2 size = textureSize(atlas, 0).xy;
    ivec2 pixel = clamp(ivec2(floor(uv * vec2(size))), ivec2(0), size - 1);
    return 1.0 - texelFetch(atlas, ivec3(pixel, 0), 0).b;
}

vec2 luminaParallaxUv(sampler2DArray atlas, vec2 uv, vec2 fullOffset) {
    if (luminaReliefDepthAt(atlas, uv) <= 0.0) return uv;
    vec2 pixels = abs(fullOffset * vec2(textureSize(atlas, 0).xy));
    float travel = max(pixels.x, pixels.y);
    if (travel <= 1.0e-5) return uv;
    // Never step over the importer's one-texel sprite rim. Fade depth when the
    // fixed budget would be exceeded rather than skipping features at grazing angles.
    fullOffset *= min(1.0, 32.0 / travel);
    int steps = int(clamp(ceil(travel * 2.0), 16.0, 64.0));
    float lo = 0.0;
    float hi = 1.0;
    for (int i = 1; i <= steps; ++i) {
        hi = float(i) / float(steps);
        if (hi >= luminaReliefDepthAt(atlas, uv + fullOffset * hi)) break;
        lo = hi;
    }
    for (int i = 0; i < 5; ++i) {
        float mid = (lo + hi) * 0.5;
        if (mid >= luminaReliefDepthAt(atlas, uv + fullOffset * mid)) hi = mid;
        else lo = mid;
    }
    // Sample the intersection side. Returning lo leaves mortar visible underneath
    // a raised texel instead of letting that texel occlude it.
    return uv + fullOffset * hi;
}

#endif
