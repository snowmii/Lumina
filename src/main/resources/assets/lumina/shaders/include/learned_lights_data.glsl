#ifndef LUMINA_LEARNED_LIGHTS_DATA_GLSL
#define LUMINA_LEARNED_LIGHTS_DATA_GLSL

// lightParams.x. The taker gets it as a specialization constant (one pipeline per setting) so the driver drops
// every learned-light path that is off: the unused code otherwise forces max registers and spills on all modes.
#ifdef LUMINA_LIGHT_FLAGS_SPECIALIZED
layout(constant_id = 0) const uint luminaLightFlagsSpec = 0u;
#define LL_FLAGS luminaLightFlagsSpec
#else
#define LL_FLAGS uint(lightParams.x)
#endif

// Learned light lists shared by the taker (sampling, training) and light_learn_hw.comp (resolve).
// One storage buffer; layout must match LearnedLights.kt:
//   header[16] | screen tiles (8x8 px) x 2 | world cells (block, face) hash table | emitter catalog (lights, alias, hash)
// Screen tiles are double-buffered by frame parity: a frame samples last frame's lists (read set) at the tile
// where each surface was then, and trains / resolves the other set (write set) at the tile where it is now.
// Every list entry is LL_ENTRY_STRIDE words: K = 8 learned lights with a u16 CDF, plus the training
// accumulators the next resolve folds in. A list only changes sampling probabilities, never what is estimated.
// Everything sampling reads (CDF, lights, count, cell key) shares the entry's first 64-byte line: one miss per
// lookup instead of three dependent ones; entries are 64-byte aligned (header 16 words, stride 48).
layout(std430, set = 0, binding = 25) buffer LuminaLearnedLights {
    uint lightWords[];
};

const uint LL_HDR_TILES = 0u;        // word offset of tile set 0; set 1 follows it
const uint LL_HDR_TILE_COUNT = 1u;   // tiles per set
const uint LL_HDR_CELLS = 2u;        // word offset of cell entries
const uint LL_HDR_CELL_MASK = 3u;    // cell capacity - 1 (power of two)
const uint LL_HDR_LIGHTS = 4u;       // 4 words per light: x, y & 0xFFFF | level << 16, z, emissive bounds
const uint LL_HDR_LIGHT_COUNT = 5u;
const uint LL_HDR_ALIAS = 6u;        // alias table over light levels (global power pick): f32 threshold, alias index
const uint LL_HDR_HASH = 7u;         // block -> light index + 1, open addressing
const uint LL_HDR_HASH_MASK = 8u;
const uint LL_HDR_TOTAL_POWER = 9u;
const uint LL_HDR_PROXIES = 10u;     // 6 words/light: f32 UV centre/extent, encoded emission, unorm8 tint
const uint LL_HDR_SURFACES = 11u;    // relative offsets: 2 words/light (face offset/count), 11 words/face,
                                  // shared 12-word UV/grid descriptors followed by texel CDF (including 0/1).

const uint LL_SLOTS = 8u;
const uint LL_E_CDF = 0u;            // [4] u16 CDF pairs
const uint LL_E_LIGHT = 4u;          // [8] light index + 1, 0 = empty
const uint LL_E_COUNT = 12u;         // resolves so far (0 = not usable yet; > 0 implies a complete CDF)
const uint LL_E_KEY = 13u;           // cells: key fingerprint (0 = free)
const uint LL_E_STAMP = 14u;         // cells: frame of the last training write
const uint LL_E_HISTORY = 15u;       // tiles: read-set tile index + 1 this tile's surfaces came from (0: itself)
const uint LL_E_SCORE = 16u;         // [8] f32 EMA score
const uint LL_E_ACC = 24u;           // [8] fixed-point score sums since the last resolve, per LL_E_TRAIN slot
const uint LL_E_TOTAL = 32u;         // NEE samples since the last resolve
const uint LL_E_TRAIN = 33u;         // [8] light + 1 each LL_E_ACC slot trains (claimed by CAS; 0 = free)
const uint LL_ENTRY_STRIDE = 48u;

const float LL_FIXED = 1024.0;
const float LL_SCORE_CAP = 16.0;
const uint LL_NO_LIGHT = 0xFFFFFFFFu;
const uint LL_SUN_LIGHT = 0xFFFFFFFEu; // the sun as a list member (stored as LL_SUN_LIGHT + 1)

uint luminaLightHash(uint x) {
    x ^= x >> 16u; x *= 0x7FEB352Du;
    x ^= x >> 15u; x *= 0x846CA68Bu;
    return x ^ (x >> 16u);
}

// Same function as LightCatalog.blockHash.
uint luminaBlockHash(ivec3 block) {
    return uint(block.x) * 73856093u ^ uint(block.y) * 19349663u ^ uint(block.z) * 83492791u;
}

uint luminaListCdf(int entry, int slot) {
    if (slot < 0) return 0u;
    uint packed = lightWords[uint(entry) + LL_E_CDF + uint(slot >> 1)];
    return (slot & 1) != 0 ? (packed >> 16u) : (packed & 0xFFFFu);
}

bool luminaListUsable(int entry) {
    return entry >= 0 && lightWords[uint(entry) + LL_E_COUNT] > 0u;
}

float luminaListPdf(int entry, uint light) {
    float p = 0.0;
    for (int s = 0; s < int(LL_SLOTS); ++s) {
        if (lightWords[uint(entry) + LL_E_LIGHT + uint(s)] == light + 1u) {
            p += float(luminaListCdf(entry, s) - luminaListCdf(entry, s - 1)) / 65535.0;
        }
    }
    return p;
}

// Slot s is chosen for targets in [cdf[s - 1], cdf[s]): probability (cdf[s] - cdf[s - 1]) / 65535, matching luminaListPdf.
uint luminaListSample(int entry, float u) {
    uint target = min(uint(clamp(u, 0.0, 1.0) * 65535.0), 65534u);
    for (int s = 0; s < int(LL_SLOTS); ++s) {
        if (target < luminaListCdf(entry, s)) return lightWords[uint(entry) + LL_E_LIGHT + uint(s)] - 1u;
    }
    return LL_NO_LIGHT;
}

// Cost experiments (ReferenceScenario configs only): lightParams.x bits above the mode flags.
const uint LL_DEBUG_NO_TRAIN = 4u;
const uint LL_DEBUG_NO_NEE_TRACE = 8u;
const uint LL_DEBUG_NO_HIT_WEIGHT = 32u;
const uint LL_DEBUG_FIXED_TILES = 4096u;   // old fixed 8x8 tile lookup (A/B)
const uint LL_DEBUG_NO_CELL_JITTER = 16384u; // world lists: look up the exact block face (A/B)
const uint LL_DEBUG_NO_REPROJECTION = 8192u; // sample the tile at the current pixel, not where the surface was (A/B)
const uint LL_DEBUG_MARK_INVALID = 2048u; // store NaN where a sample was dropped as non-finite (reference tool counts it)

void luminaTrainLight(int entry, uint light, float score, bool neeSample) {
    if (entry < 0 || (LL_FLAGS & LL_DEBUG_NO_TRAIN) != 0u) return;
    uint e = uint(entry);
    if (neeSample) atomicAdd(lightWords[e + LL_E_TOTAL], 1u);
    if (light == LL_NO_LIGHT || !(score > 0.0)) return;
    uint q = uint(min(score, LL_SCORE_CAP) * LL_FIXED + 0.5);
    if (q == 0u) return;
    // Training slots are keyed by light, independent of the sampled list's layout (tiles sample last frame's
    // list of another tile). A full table drops the sample: training only shapes the pdf, never the estimate.
    uint start = luminaLightHash(light) & (LL_SLOTS - 1u);
    for (uint probe = 0u; probe < LL_SLOTS; ++probe) {
        uint s = (start + probe) & (LL_SLOTS - 1u);
        uint current = lightWords[e + LL_E_TRAIN + s];
        if (current == 0u) current = atomicCompSwap(lightWords[e + LL_E_TRAIN + s], 0u, light + 1u);
        if (current == 0u || current == light + 1u) {
            atomicAdd(lightWords[e + LL_E_ACC + s], q);
            return;
        }
    }
}

#endif
