#ifndef LUMINA_RUSSIAN_ROULETTE_GLSL
#define LUMINA_RUSSIAN_ROULETTE_GLSL

// ============================================================================
// Lumina Path Tracing: PBR-Aware Russian Roulette (Stochastic Path Termination)
// ============================================================================
// Russian Roulette terminates paths with low throughput stochastically with
// probability (1 - pSurvive). Surviving paths have their throughput scaled by
// (1 / pSurvive). This is mathematically unbiased in expectation:
//     E[T_new] = pSurvive * (T / pSurvive) + (1 - pSurvive) * 0 = T.
//
// PBR & Specular Rules:
// 1. Specular / Dielectric / Mirror reflections (Fresnel F0 ~ 0.04) naturally
//    have very low throughput on bounce 1. If RR runs on bounce 1-2, 95% of
//    reflections are killed, causing severe speckled noise and black spots.
//    Therefore, specular paths are protected for at least 3-4 bounces.
// 2. Diffuse paths evaluate RR starting at bounce 3+ (pathLength >= 3).
// 3. We use max(R, max(G, B)) instead of BT.709 perceived luminance so that
//    colored specular metals (e.g. copper, gold) are not falsely killed.
// 4. Survival probability is clamped to [0.10, 0.95] to ensure survivors are
//    boosted at most 10x, preventing fireflies.
// ============================================================================

// Returns the maximum color channel of throughput (preserves colored metals/dielectrics)
float luminaThroughputStrength(vec3 throughput) {
    return max(throughput.r, max(throughput.g, throughput.b));
}

// PBR-aware Russian Roulette for edge-based path tracing in Lumina.
bool luminaRussianRoulettePbr(
    inout vec3 currentEdgeThroughput,
    vec3 cumulativeThroughput,
    int pathLength,
    bool isSpecularOrLowRoughness,
    float rand01
) {
    // Specular paths (water, glass, smooth metal, polished blocks) get at least 3-4 free bounces
    int minBounces = isSpecularOrLowRoughness ? 4 : 3;
    if (pathLength < minBounces) {
        return true;
    }

    float strength = luminaThroughputStrength(cumulativeThroughput);
    if (!luminaFinite(strength) || strength <= 1.0e-8) {
        return false;
    }

    // Floor at 0.10 (10%) limits max energy boost to 10x, preventing fireflies
    float pSurvive = clamp(strength, 0.10, 0.95);
    if (rand01 > pSurvive) {
        return false;
    }

    currentEdgeThroughput /= pSurvive;
    return true;
}

#endif // LUMINA_RUSSIAN_ROULETTE_GLSL
