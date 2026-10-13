#ifndef LUMINA_ATLAS_HIT_GLSL
#define LUMINA_ATLAS_HIT_GLSL

// Hit flags:
//   brightness (emissionLevel) — independent; direct radiance when > 0
//   opaque / transmits     — mutually exclusive opacity

bool luminaHasBrightness(float emissionLevel) {
    return emissionLevel > 0.001;
}

vec3 luminaAtlasSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}

vec3 luminaDirectBrightness(vec4 texel, float emissionLevel, float intensityScale) {
    if (!luminaHasBrightness(emissionLevel)) return vec3(0.0);
    return luminaAtlasSrgbToLinear(texel.rgb) * texel.a * emissionLevel * intensityScale;
}

void luminaHitOpacity(vec4 texel, float layerType, out bool opaque, out bool transmits) {
    if (layerType > 1.5) {
        // Cutout layer (doors, trapdoors, foliage, bars, ladders):
        // Binary alpha test: alpha >= 0.1 is solid/opaque surface; alpha < 0.1 is transparent cutout hole.
        opaque = texel.a >= 0.1;
        transmits = false;
    } else if (layerType > 0.5) {
        // Clear texels still have a dielectric interface. Alpha controls tint,
        // not coverage; skipping them loses glass entry/exit refraction.
        opaque = false;
        transmits = true;
    } else {
        // Solid layer
        opaque = texel.a > 0.99;
        transmits = !opaque && texel.a >= 0.01;
    }
}

void luminaHitOpacity(vec4 texel, bool translucentLayer, out bool opaque, out bool transmits) {
    luminaHitOpacity(texel, translucentLayer ? 1.0 : 0.0, opaque, transmits);
}

#endif
