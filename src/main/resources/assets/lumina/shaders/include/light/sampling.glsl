#ifndef LUMINA_LIGHT_SAMPLING_GLSL
#define LUMINA_LIGHT_SAMPLING_GLSL

#include "light/catalog.glsl"
#include "light/sky.glsl"
#include "light/world_grid.glsl"
#include "material/surface.glsl"
#include "path/step_timing.glsl"

layout(std430, set = 0, binding = 25) readonly buffer NeeAtRecords { uvec4 at4[]; };

struct LightSample {
    uint light;
    vec3 direction;
    /** Leads from the shaded point to just above the glowing face, so whatever covers that face is in the way. */
    vec3 reach;
    vec3 emitted;
    float pickPdf;
    float solidAnglePdf;
    float listShare;
    uint listSlot;
    bool fromCell;
};

float atPatchDirectionPdf(uint light, uint patchIdx) {
    float p = atCelestialPower(light);
    return p > 0.0 ? atF(atSkyPatchBase(light) + patchIdx * AT_PATCH_WORDS + 1u) / p : 0.0;
}

float atSkyDirectionPdf(vec3 d) {
    float az = (d.x == 0.0 && d.z == 0.0) ? 0.0 : atan(abs(d.z), abs(d.x));
    uvec2 idx = min(uvec2(vec2(clamp(1.0 - abs(d.y), 0.0, 1.0), az * (2.0 / PI)) * vec2(AT_SKY_GRID)), AT_SKY_GRID - 1u);
    return atPatchDirectionPdf(atSkyOctant(d), idx.x + idx.y * AT_SKY_GRID.x);
}

float atDiscPdf() {
    return 1.0 / sunDiskSolidAngle();
}

float atTotalCelestialPower() {
    return atF(at[AT_SKY] + AT_SKY_TOTAL);
}

ivec3 atHitSection(vec3 pos) {
    return sceneData.xyz + (ivec3(floor(pos)) >> 4);
}

uvec2 atLookupSectionHash(ivec3 s) {
    uint mask = at[AT_SECTION_HASH_MASK];
    if (mask == 0u) return uvec2(0u);
    uvec2 key = atPackSectionKey(s);
    uint slot = pcgHash(key.x ^ pcgHash(key.y)) & mask;
    uint base = at[AT_SECTION_HASH] >> 2u;
    for (;;) {
        uvec4 e = at4[base + slot];
        if (e.x == 0u) return uvec2(0u);
        if (e.x == key.x && e.y == key.y) return e.zw;
        slot = (slot + 1u) & mask;
    }
}

uvec2 atLookupSectionHashCoalesced(ivec3 s) {
#ifdef LUMINA_SUBGROUP_COALESCE
    if (subgroupAllEqual(s)) {
        uvec2 res = subgroupElect() ? atLookupSectionHash(s) : uvec2(0u);
        return subgroupBroadcastFirst(res);
    }
#endif
    return atLookupSectionHash(s);
}

uint atNthSetBit(uint mask, uint n) {
    for (uint i = 0u; i < n; ++i) mask &= mask - 1u;
    return uint(findLSB(mask));
}

const uint DEFAULT_LIGHT_LEVEL = 0xFFu;

/** Vanilla light loses one level per block, so a level tells how far away its source is at least. */
float inverseSquareAtLevel(uint level) {
    float blocks = float(16u - level);
    return 1.0 / (blocks * blocks);
}

void atExploreShares(
    float cPower, uint localCount, float exposure, uint lightLevel,
    out float celestialProb, out float localProb, out float globalProb
) {
    bool hasCelestial = cPower > 0.0;
    bool hasLocal = localCount > 0u && exposure > 0.0;
    bool hasGlobal = at[AT_COUNT] > 0u && atF(AT_WEIGHT_TOTAL) > 0.0 && exposure > 0.0;
    uint blockLevel = (lightLevel >> 4u) & 0xFu;
    float skyIrradiance = hasCelestial ? cPower * inverseSquareAtLevel(lightLevel & 0xFu) : 0.0;
    float blockIrradiance = (hasLocal || hasGlobal) ? exposure * atTypicalFlux() * inverseSquareAtLevel(blockLevel) : 0.0;
    float total = skyIrradiance + blockIrradiance;
    if (!(total > 0.0)) {
        celestialProb = 0.0;
        localProb = 0.0;
        globalProb = 0.0;
        return;
    }
    celestialProb = skyIrradiance / total;
    if (skyIrradiance > 0.0 && blockIrradiance > 0.0) {
        celestialProb = clamp(celestialProb, globalDiscoveryFloor(), 1.0 - globalDiscoveryFloor());
    }
    float blockProb = 1.0 - celestialProb;
    if (hasLocal && hasGlobal) {
        float localShare = float(blockLevel + 1u) / float(blockLevel + 2u);
        localProb = blockProb * localShare;
        globalProb = blockProb - localProb;
    } else {
        localProb = hasLocal ? blockProb : 0.0;
        globalProb = hasGlobal ? blockProb : 0.0;
    }
}

uint atCdfSearch(uint base, uint stride, uint count, float target) {
    uint lo = 0u;
    uint hi = count - 1u;
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        if (atF(base + mid * stride) <= target) lo = mid + 1u;
        else hi = mid;
    }
    return lo;
}

float atExploreLightPdf(
    uint light, ivec3 hitSection, uvec2 hitSecHash, ivec3 cachedSec, uvec2 cachedSecHash,
    uint localCount, float cPower, float exposure, uint lightLevel
) {
    if (light == AT_NONE) return 0.0;
    float cProb, lProb, gProb;
    atExploreShares(cPower, localCount, exposure, lightLevel, cProb, lProb, gProb);
    if (light < AT_FIRST_SURFACE) {
        return cProb > 0.0 ? cProb * atCelestialPower(light) / cPower : 0.0;
    }
    if (!atLightInRange(light)) return 0.0;
    uint base = atLightBase(light);
    float pdf = 0.0;
    if (gProb > 0.0) {
        float wTotal = atF(AT_WEIGHT_TOTAL);
        if (wTotal > 0.0) pdf += gProb * atF(base + 6u) / wTotal;
    }
    if (lProb > 0.0) {
        ivec3 lightSection = ivec3(at4[base >> 2u].xyz) >> 4;
        ivec3 d = lightSection - hitSection;
        if (all(lessThanEqual(abs(d), ivec3(1)))) {
            uint secIdx;
            if (d == ivec3(0)) {
                secIdx = hitSecHash.y;
            } else if (cachedSecHash.y > 0u && lightSection == cachedSec) {
                secIdx = cachedSecHash.y;
            } else {
                secIdx = atLookupSectionHash(lightSection).y;
            }
            if (secIdx > 0u) {
                float secFlux = uintBitsToFloat(at4[(at[AT_SECTIONS] >> 2u) + (secIdx - 1u)].z);
                if (secFlux > 0.0) {
                    pdf += lProb * (atLightFlux(base) / (float(localCount) * secFlux));
                }
            }
        }
    }
    return pdf;
}

float atExploreLightPdf(uint light, ivec3 hitSection, uint localCount, float cPower, float exposure, uint lightLevel) {
    uvec2 hitSecHash = light >= AT_FIRST_SURFACE ? atLookupSectionHash(hitSection) : uvec2(0u);
    return atExploreLightPdf(light, hitSection, hitSecHash, ivec3(0), uvec2(0u), localCount, cPower, exposure, lightLevel);
}

float pickLightPdf(uint cell, float listShare, uint light, float explorePdf) {
    return listShare * (listShare > 0.0 ? cellListPdf(cell, light) : 0.0) + (1.0 - listShare) * explorePdf;
}

vec3 sampleDiskDirection(vec3 axis, inout uint seed) {
    vec3 u = normalize(axis);
    float sh = sin(0.5 * celestialParams.z);
    float delta = 2.0 * nextFloat(seed) * sh * sh;
    float sinT = sqrt(max(0.0, delta * (2.0 - delta)));
    float phi = 2.0 * PI * nextFloat(seed);
    vec3 t, b;
    orthonormalBasis(u, t, b);
    return normalize(t * (cos(phi) * sinT) + b * (sin(phi) * sinT) + u * (1.0 - delta));
}

vec3 atLightOrigin(uint lightBase) {
    return vec3(ivec3(at4[lightBase >> 2u].xyz) - sceneData.xyz * 16);
}

float atHeightAbove(uvec4 side, vec3 local) {
    return max(dot(decodeOctDirection(side.x), local) - uintBitsToFloat(side.y), 0.0);
}

float atFaceDirectionPdf(uint light, vec3 pos, vec3 facePoint, vec3 faceNormal, float glow) {
    uint lb = atLightBase(light);
    vec3 local = pos - atLightOrigin(lb);
    uint count = at[lb + 4u] >> 16u;
    uint sides = atSideBase(at[lb + 7u]) >> 2u;
    float total = 0.0, height = 0.0, closest = -1.0;
    for (uint i = 0u; i < count; ++i) {
        uvec4 side = at4[sides + i];
        float h = atHeightAbove(side, local);
        total += uintBitsToFloat(side.z) * h;
        float likeness = dot(decodeOctDirection(side.x), faceNormal);
        if (likeness > closest) {
            closest = likeness;
            height = h;
        }
    }
    vec3 d = pos - facePoint;
    float dist2 = dot(d, d);
    float cosL = dot(faceNormal, d) * inversesqrt(dist2);
    return total > 0.0 && cosL > 0.0 ? glow * height / total * dist2 / cosL : 0.0;
}

bool atSampleBlockPoint(
    uint light, vec3 pos, vec3 geomN, bool backSide, float maxDist2, float exposure,
    inout LightSample s, inout uint seed
) {
    uint lb = atLightBase(light);
    uvec4 tail = at4[(lb >> 2u) + 1u];
    vec3 local = pos - atLightOrigin(lb);
    uint sideCount = tail.x >> 16u;
    uint sides = atSideBase(tail.w) >> 2u;
    float total = 0.0, height = 0.0, flux = 0.0;
    uint quads = 0u;
    for (uint i = 0u; i < sideCount; ++i) {
        uvec4 side = at4[sides + i];
        float h = atHeightAbove(side, local);
        float weight = uintBitsToFloat(side.z) * h;
        total += weight;
        if (nextFloat(seed) * total < weight) {
            height = h;
            flux = uintBitsToFloat(side.z);
            quads = side.w;
        }
    }
    if (!(total > 0.0)) return false;

    uint first = at[lb + 3u] + (quads & 0xffffu);
    uint count = quads >> 16u;
    uint qIdx = count <= AT_ALIAS_CAPACITY
        ? atAliasPick(atQuadBase(first) + 9u, AT_QUAD_WORDS, count, nextFloat(seed))
        : atCdfSearch(atQuadBase(first) + 9u, AT_QUAD_WORDS, count, nextFloat(seed) * flux);

    uint qb = atQuadBase(first + qIdx) >> 2u;
    uvec4 q0 = at4[qb];
    uvec4 q1 = at4[qb + 1u];
    uvec4 q2 = at4[qb + 2u];
    uvec4 q3 = at4[qb + 3u];
    vec3 e1 = uintBitsToFloat(uvec3(q0.w, q1.xy));
    vec3 e2 = uintBitsToFloat(uvec3(q1.zw, q2.x));

    uint pool = at[AT_PIXELS] + q2.z * AT_PIXEL_WORDS;
    uint entries = pool + AT_PIXEL_HEADER_WORDS;
    uint pixels = at[pool];
    float pick = nextFloat(seed);
    uint entry;
    if (pixels <= AT_ALIAS_CAPACITY) {
        entry = atAliasPick(entries + 1u, AT_PIXEL_WORDS, pixels, pick);
    } else {
        float pt = atF(pool + 1u);
        if (!(pt > 0.0)) return false;
        entry = atCdfSearch(entries + 1u, AT_PIXEL_WORDS, pixels, pick * pt);
    }

    uint pxBits = at[entries + entry * AT_PIXEL_WORDS];
    vec2 corner = vec2(pxBits & 0xffffu, pxBits >> 16u);
    vec4 shown = vec4(atF(pool + 2u), atF(pool + 3u), atF(pool + 4u), atF(pool + 5u));
    vec2 px = mix(max(corner, shown.xy), min(corner + 1.0, shown.zw), vec2(nextFloat(seed), nextFloat(seed)));
    uint tiles = atQuadTiles(q2.w);
    if (tiles > 1u) px.y += float(min(uint(nextFloat(seed) * float(tiles)), tiles - 1u)) * shown.w;
    vec2 ds = unpackHalf2x16(q3.z);
    vec2 dt = unpackHalf2x16(q3.w);
    vec2 st = fma(vec2(px.x), vec2(ds.x, dt.x), fma(vec2(px.y), vec2(ds.y, dt.y), uintBitsToFloat(q3.xy)));
    if (any(lessThan(st, vec2(0.0))) || any(greaterThan(st, vec2(1.0))) || ((q2.w & AT_LONE) != 0u && st.x + st.y > 1.0)) {
        return false;
    }

    vec3 d = uintBitsToFloat(q0.xyz) + e1 * st.x + e2 * st.y - local;
    float dist2 = dot(d, d);
    if (dist2 <= RAY_ORIGIN_EPSILON * RAY_ORIGIN_EPSILON || dist2 > maxDist2 || (!backSide && dot(geomN, d) <= 0.0)) return false;

    float invD = inversesqrt(dist2);
    s.direction = d * invD;
    vec3 facing = normalize(cross(e1, e2));
    s.reach = d + facing * RAY_ORIGIN_EPSILON;
    float cosL = -dot(facing, s.direction);
    vec3 rawEm = atUnpackRgb9e5(at[entries + entry * AT_PIXEL_WORDS + 2u]) * atQuadLevel(q2.w);
    float emLum = luminance(rawEm);
    if (!(cosL > 0.0) || !(emLum > 0.0) || !(exposure > 0.0)) return false;

    s.emitted = rawEm * exposure;
    s.solidAnglePdf = emLum * height / total * dist2 / cosL;
    return s.solidAnglePdf > 0.0 && !isinf(s.solidAnglePdf);
}

bool chooseLight(
    uint cell, uint lightLevel, vec3 pos, vec3 normal, vec3 geomN, Material mat, float remaining,
    out LightSample chosen, inout uint seed
) {
    chosen.light = AT_NONE;
    chosen.listSlot = CELL_LIST_SLOT_NONE;
    chosen.fromCell = false;
    float exposure = max(cameraOffset.w, 0.0);
    float maxDist = remaining + 2.0 * RAY_ORIGIN_EPSILON;
    bool backSide = mat.transmissionWeight > 0.0;
    float cPower = atTotalCelestialPower();
    ivec3 hitSection = atHitSection(pos);
    uvec2 hitSecHash = atLookupSectionHashCoalesced(hitSection);
    uint localMask = hitSecHash.x;
    uint localCount = uint(bitCount(localMask));
    float lShare = cellListShare(cell);
    chosen.listShare = lShare;
    STEP_LAP(STEP_CHOOSE_SETUP);

    float u = nextFloat(seed);
    float listPdf = 0.0;
    ivec3 pickedSec = hitSection;
    uvec2 pickedSecHash = uvec2(0u);
    bool fromCell = u < lShare;
    if (fromCell) {
        cellListPick(cell, u / lShare, chosen.light, listPdf, chosen.listSlot);
        chosen.fromCell = true;
    } else {
        float cProb, lProb, gProb;
        atExploreShares(cPower, localCount, exposure, lightLevel, cProb, lProb, gProb);
        float ug = (u - lShare) / (1.0 - lShare);
        if (ug < cProb) {
            float target = (ug / cProb) * cPower;
            float sum = 0.0;
            for (uint l = AT_SUN; l < AT_FIRST_SURFACE; ++l) {
                float p = atCelestialPower(l);
                if (p > 0.0) {
                    chosen.light = l;
                    sum += p;
                    if (target < sum) break;
                }
            }
        } else if (ug < cProb + lProb) {
            float uLocal = clamp((ug - cProb) / lProb, 0.0, 0.9999999);
            uint rank = min(uint(uLocal * float(localCount)), localCount - 1u);
            uint bit = atNthSetBit(localMask, rank);
            ivec3 delta = ivec3(int(bit % 3u) - 1, int(bit / 9u) - 1, int((bit / 3u) % 3u) - 1);
            pickedSec = hitSection + delta;
            pickedSecHash = delta == ivec3(0) ? hitSecHash : atLookupSectionHash(pickedSec);
            if (pickedSecHash.y > 0u) {
                uvec4 sec = at4[(at[AT_SECTIONS] >> 2u) + (pickedSecHash.y - 1u)];
                uint secFirst = sec.x;
                uint secCount = sec.y;
                float secFlux = uintBitsToFloat(sec.z);
                if (secCount > 0u && secFlux > 0.0) {
                    uint idx = secCount <= AT_ALIAS_CAPACITY
                        ? atAliasPick(at[AT_SECTION_PREFIX] + secFirst, 1u, secCount, nextFloat(seed))
                        : atCdfSearch(at[AT_SECTION_PREFIX] + secFirst, 1u, secCount, nextFloat(seed) * secFlux);
                    chosen.light = at[at[AT_SECTION_LIGHTS] + secFirst + idx];
                }
            }
        } else if (gProb > 0.0) {
            uint count = at[AT_COUNT];
            float wTotal = atF(AT_WEIGHT_TOTAL);
            if (count > 0u && wTotal > 0.0 && exposure > 0.0) {
                float target = clamp((ug - cProb - lProb) / gProb, 0.0, 0.9999999) * wTotal;
                chosen.light = at[at[AT_ACTIVE] + atCdfSearch(at[AT_PREFIX], 1u, count, target)];
            }
        }
    }
    STEP_LAP(STEP_CHOOSE_PICK);
    if (chosen.light == AT_NONE) return false;

    if (!fromCell) listPdf = cellListPdf(cell, chosen.light, chosen.listSlot);
    chosen.pickPdf = lShare * listPdf + (1.0 - lShare) * atExploreLightPdf(
        chosen.light, hitSection, hitSecHash, pickedSec, pickedSecHash, localCount, cPower, exposure, lightLevel
    );
    STEP_LAP(STEP_CHOOSE_PDF);
    if (!(chosen.pickPdf > 0.0)) return false;

    bool ok;
    if (chosen.light >= AT_FIRST_SURFACE) {
        ok = atSampleBlockPoint(chosen.light, pos, geomN, backSide, maxDist * maxDist, exposure, chosen, seed);
    } else {
        if (chosen.light <= AT_MOON) {
            chosen.direction = sampleDiskDirection(chosen.light == AT_SUN ? sunDirection.xyz : -sunDirection.xyz, seed);
            chosen.solidAnglePdf = atDiscPdf();
            chosen.emitted = chosen.light == AT_SUN ? sunRadiance(chosen.direction) : moonRadiance(chosen.direction);
            ok = chosen.solidAnglePdf > 0.0 && any(greaterThan(chosen.emitted, vec3(0.0)));
        } else {
            uint pi = atAliasPick(atSkyPatchBase(chosen.light), AT_PATCH_WORDS, AT_PATCHES_PER_OCTANT, nextFloat(seed));
            chosen.direction = atSkyPatchDirection(chosen.light, pi, vec2(nextFloat(seed), nextFloat(seed)));
            chosen.solidAnglePdf = atPatchDirectionPdf(chosen.light, pi);
            chosen.emitted = skyEnvironment(chosen.direction);
            ok = chosen.solidAnglePdf > 0.0 && atCelestialPower(chosen.light) > 0.0;
        }
        chosen.reach = chosen.direction * remaining;
        ok = ok && (backSide || dot(geomN, chosen.direction) > 0.0);
    }
    if (!ok) return false;
    STEP_LAP(STEP_CHOOSE_POINT);
    if (!bsdfDirectionValid(mat, normal, geomN, chosen.direction)) return false;
    STEP_LAP(STEP_CHOOSE_POINT_CHECK);
    return true;
}

uint packCellLightId(uint light) {
    if (light < AT_FIRST_SURFACE) return light + 1u;
    if (!atLightInRange(light)) return 0u;
    return (light + 1u) | (atLightGeneration(atLightBase(light)) << CELL_GEN_SHIFT);
}

float hitLightPdf(
    uint cell, uint lightLevel, GeometryInfo geom, uint prim, vec2 bary, vec3 emission, vec3 hitPos, vec3 prev,
    out uint hitLight, out float dirPdf
) {
    hitLight = AT_NONE;
    dirPdf = 0.0;
    TriangleRecord rec = loadTriangleRecord(geom, prim);
    uint ordinal = rec.frame.w >> 16u;
    if (ordinal == 0u) return 0.0;

    uint light = at[at[AT_SECTION_MAP] + geom.lightBase + ordinal - 2u];
    hitLight = light;
    float cPower = atTotalCelestialPower();
    ivec3 hitSection = atHitSection(prev);
    uvec2 hitSecHash = atLookupSectionHash(hitSection);
    uint localCount = uint(bitCount(hitSecHash.x));
    float pickPdf = pickLightPdf(
        cell, cellListShare(cell), light,
        atExploreLightPdf(light, hitSection, hitSecHash, ivec3(0), uvec2(0u), localCount, cPower, max(cameraOffset.w, 0.0), lightLevel)
    );
    if (!(pickPdf > 0.0)) return 0.0;

    float shown = luminance(emission) / cameraOffset.w;
    if (blends(rec.uvFlags.w)) shown *= surfaceAlpha(rec, geometryIsIndexed(geom), bary);
    dirPdf = atFaceDirectionPdf(light, prev, hitPos, decodeOctDirection(rec.frame.x), shown);
    return pickPdf * dirPdf;
}

#endif
