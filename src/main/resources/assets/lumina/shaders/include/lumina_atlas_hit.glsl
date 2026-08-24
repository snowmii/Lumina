#ifndef LUMINA_ATLAS_HIT_GLSL
#define LUMINA_ATLAS_HIT_GLSL

// Only nearly-opaque cutout texels block (leaves, fences). Stained glass at 0.7–0.9 transmits.
#ifndef LUMINA_BLOCK_ALPHA
#define LUMINA_BLOCK_ALPHA 0.95
#endif
#ifndef LUMINA_TRANSMIT_ALPHA_MIN
#define LUMINA_TRANSMIT_ALPHA_MIN 0.02
#endif

// Opaque BLAS faces block outright — never call these on them.
// Non-opaque faces: sample blockAtlas at hit UV, then interpret the texel.
// lightLevel > 0 marks emissive blocks (radiance scale); appearance still comes from the atlas.

bool luminaHitEmissive(vec4 texel, float lightLevel) {
    return lightLevel > 0.001 && texel.a > 0.001;
}

bool luminaHitBlocks(vec4 texel, float lightLevel) {
    return lightLevel <= 0.001 && texel.a >= LUMINA_BLOCK_ALPHA;
}

bool luminaHitTransmits(vec4 texel, float lightLevel) {
    return lightLevel <= 0.001
        && texel.a >= LUMINA_TRANSMIT_ALPHA_MIN
        && texel.a < LUMINA_BLOCK_ALPHA;
}

#endif
