"""Exact estimator checks; --gpu also executes the production NEE-AT preparation GLSL.

GPU execution must be wrapped in run/scripts/profiling/with-gpu-lock.ps1.
Python dependencies: pip install --target build/nee-at-test-python moderngl.
Use --pane-endpoint to run the pane emissive-hit GLSL regression on its own.
"""
from itertools import product
from math import isclose, pi, sin, cos, sqrt, ceil, asin, exp, tanh
from pathlib import Path
import os
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end + 1]


def nee_at_gl43_source():
    direct = (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8")
    direct = direct.replace('#include "nee_at_data.glsl"', '').replace('#include "nee_at_visibility.glsl"', '')
    assert "#include" not in direct, "Unresolved include in GL 4.3 NEE-AT harness"
    return direct


def read_path_trace_shader():
    return (SHADERS / "path_trace.comp").read_text(encoding="utf-8")


def preparation_scaling_checks():
    shader = (SHADERS / "nee_at_prepare.comp").read_text(encoding="utf-8")
    bake = shader[shader.index("void bakeTriangleRadiance"):shader.index("bool reproject")]
    assert "clamp(int(ceil(sqrt(uvArea * atlasSize.x * atlasSize.y))), 1, 8)" in bake
    assert "int sampleCount = side * side" in bake
    assert "atEmitterRadiance(light" in bake
    assert "i < sampleCount" in bake and "i < 64" not in bake
    assert "index < count && (at[25] != 0u || at[26] != 0u)" in shader
    assert "at[25] != 0u && all(equal(gl_WorkGroupID.xy, uvec2(0)))" in shader
    source = (ROOT / "src/main/kotlin/me/snowmii/lumina/engine/gi/NeeAtLights.kt").read_text(encoding="utf-8")
    assert "left.data !== right.data" in source
    assert source.index("val requestedRevision = scene.sceneRevision") < source.index("scene.forEachSectionNeeAtTriangles")
    assert "srcOffset(upload.offset + 9L * 4).dstOffset(9L * 4).size(15L * 4)" in source
    for footprint, expected in ((0.01, 1), (1.0, 1), (16.0, 16), (128.0, 64), (1e6, 64)):
        side = max(1, min(8, ceil(sqrt(footprint))))
        assert side * side == expected
        cells = [((i % side + .5) / side, (i // side + .5) / side) for i in range(side * side)]
        assert isclose(sum(x for x, y in cells) / len(cells), .5)
        assert isclose(sum(y for x, y in cells) / len(cells), .5)
    print("NEE-AT preparation sampling and CPU snapshot scaling checks passed")


def stability_checks():
    shader = (SHADERS / "nee_at_prepare.comp").read_text(encoding="utf-8")
    data = (SHADERS / "include/nee_at_data.glsl").read_text(encoding="utf-8")
    direct = (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8")
    taker = read_path_trace_shader()
    assert "smoothstep(0.0, 0.02, coverage)" in shader
    assert "float feedbackBlend = atGlobalFeedback() * confidence" in shader
    assert "floor(10.5 * float(count) * probability)) + 1u" in shader
    assert "* AT_PI * max(luminaLuminance(average), 0.0)" in shader
    assert "imageLoad(outputDepth, pixel).r" in shader and "sceneDepthTex" not in shader
    assert "poolLights[100]" in shader and "clamp(localCoord" not in shader
    assert "sortLights(64u, lane)" in shader and "sortLights(128u, lane)" in shader
    assert "oldPacked != at[atHdr(21) + (light - 1u) * 8u]" in data
    assert "max(r.weight * atDropoff(), 1e-12)" in data
    assert "feedback.weight *= atDropoff()" not in taker
    assert "if (primary.valid && atEnabled())" not in taker
    assert "max(chosenGlobalPdf, minimumGlobalPdf)" in direct
    assert "referenceComplete()" in taker
    assert "samplingInfo.w >= 0 || (spp > 1 && (!rrGuides || sampleIndex > 0))" in taker
    assert "sampleSum += evaluateSky(sampleDirection)" in taker
    kotlin = (ROOT / "src/main/kotlin/me/snowmii/lumina/engine/gi/NeeAtLights.kt").read_text(encoding="utf-8")
    assert "catalog.lightCount * 2, 16_384" in kotlin
    assert "frameIndex - lastRequest" not in kotlin
    assert "historyReady = preserveHistory" in kotlin
    assert "oldOffsets[4 + parity]" in kotlin and "oldOffsets[7]" in kotlin
    assert "VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT" in kotlin
    assert "context.retire(token, old::close)" in kotlin
    assert "changed && historyReady && it.size <= capacity" in kotlin
    assert "dx * dx + dy * dy + dz * dz" in kotlin
    gi = (ROOT / "src/main/kotlin/me/snowmii/lumina/engine/gi/HardwarePathTracer.kt").read_text(encoding="utf-8")
    assert gi.index('"g-primary-depth"') < gi.index('"g-nee-histogram"')
    visibility = (SHADERS / "include/nee_at_visibility.glsl").read_text(encoding="utf-8")
    shadow = function(visibility, "vec3 atTransmittance(")
    assert "0x5fu" in shadow and "AABB" not in shadow
    assert "luminaFlagProxySlot" not in shadow
    query = (SHADERS / "include/rt_query.glsl").read_text(encoding="utf-8")
    nearest = function(query, "uint luminaTraceNearest(")
    assert "luminaFlagProxySlot(uint(rayQueryGetIntersectionInstanceIdEXT(query, true)))" in nearest
    assert gi.index("clearProxyRequests(commandBuffer)") < gi.index('"g-primary-depth"')
    assert gi.index('"g-taker-path"') < gi.index("recordProxyReadback(commandBuffer)")
    assert "if (skyChanged) LuminaFrameProfiler" in gi
    assert "if (lights.environmentUpdateRequired)" in gi
    assert ".putMat4f(frame.specularReprojection ?: identityMatrix)" in gi
    assert "val feedbackReprojection = neeAtReprojection.matrix(frame)" in gi
    assert ".putMat4f(feedbackReprojection)" in gi
    assert ".putMat4f(inverseProjection.set(frame.projection).invert())" in gi
    assert "feedbackReprojection * vec4(ndc, depth, 1.0)" in data
    for count in (89, 91, 4096, 262144):
        for dominant in (0.0, .5, 1.0):
            probabilities = [dominant + (1 - dominant) / count] + [(1 - dominant) / count] * (count - 1)
            proxies = [min(int(10.5 * count * p) + 1, 262143) for p in probabilities]
            assert min(proxies) >= 1 and sum(proxies) <= 12 * count
    blend = lambda coverage: .75 * (lambda x: x * x * (3 - 2 * x))(max(0, min(1, coverage / .02)))
    assert blend(0) == 0 and blend(.02) == .75 and blend(1) == .75
    assert 0 < blend(.0001) < blend(.001) < blend(.01) < blend(.02)
    assert blend(1 / (960 * 540)) < .000001
    weight = 10.0
    for _ in range(1000):
        weight = max(weight * .005, 1e-12)
        assert weight > 0
    assert weight == 1e-12
    for size in (64, 128):
        for values in ([42] * size, list(range(size)), list(reversed(range(size))), [(i * 97) % 13 for i in range(size)]):
            actual = values[:]
            k = 2
            while k <= size:
                j = k // 2
                while j:
                    for lane in range(size // 2):
                        mask = j - 1
                        right = ((lane & ~mask) << 1) | (lane & mask) | j
                        left = right ^ (k - 1 if k == 2 * j else j)
                        actual[left], actual[right] = min(actual[left], actual[right]), max(actual[left], actual[right])
                    j //= 2
                k *= 2
            assert actual == sorted(values)
    for rr_guides, spp in product((False, True), (1, 2, 4)):
        jittered = [spp > 1 and (not rr_guides or i > 0) for i in range(spp)]
        assert sum(jittered) == (0 if spp == 1 else spp - int(rr_guides))
    print("NEE-AT sparse coverage, proxy support/budget, retention, bitonic sort, depth and primary-AA regressions passed")


def estimator_checks():
    global_pdf = (0.2, 0.3, 0.5)
    local_pdf = (0.0, 0.9, 0.1)
    bsdf_pdf = (0.1, 0.7, 0.2)
    contribution = (1.0, 3.0, 5.0)
    for total, local_count in ((1, 0), (2, 1), (4, 0), (4, 3), (8, 5), (8, 7)):
        sources = [global_pdf] * (total - local_count) + [local_pdf] * local_count
        expected = 0.0
        for candidates in product(range(3), repeat=total):
            probability = 1.0
            weights = []
            for light, source in zip(candidates, sources):
                probability *= source[light]
                weights.append((contribution[light] + 0.17) / max(source[light], 1e-30))
            if probability == 0:
                continue
            weight_sum = sum(weights)
            conditional = 0.0
            for i, (light, source, weight) in enumerate(zip(candidates, sources, weights)):
                q_sum = global_pdf[light] + (local_pdf[light] if local_count else 0)
                source_count = local_count if i >= total - local_count else total - local_count
                mis = q_sum / (q_sum + bsdf_pdf[light])
                selected = contribution[light] * weight_sum / (weight * source_count * q_sum) * mis
                conditional += weight / weight_sum * selected
            expected += probability * conditional
        bsdf = sum(f * bsdf_pdf[i] / (bsdf_pdf[i] + global_pdf[i] + (local_pdf[i] if local_count else 0))
                   for i, f in enumerate(contribution))
        assert isclose(expected + bsdf, sum(contribution), rel_tol=1e-12), (total, local_count, expected, bsdf)
    assert sum(contribution) == 9
    print("Exact NEE-AT multi-source RIS / complementary balance MIS expectations passed")


def pane_endpoint_source():
    dielectric = (SHADERS / "include/path_dielectric.glsl").read_text(encoding="utf-8")
    triangle_record = (SHADERS / "include/triangle_record.glsl").read_text(encoding="utf-8")
    normal_unpack = (SHADERS / "include/normal_unpack.glsl").read_text(encoding="utf-8")
    surface_guides = (SHADERS / "include/surface_guides.glsl").read_text(encoding="utf-8")
    bsdf = (SHADERS / "include/bsdf.glsl").read_text(encoding="utf-8")
    rt_query = (SHADERS / "include/rt_query.glsl").read_text(encoding="utf-8")
    data = (SHADERS / "include/nee_at_data.glsl").read_text(encoding="utf-8")
    dielectric_consts = dielectric[dielectric.index("const uint BRANCH_SEED"):dielectric.index("vec3 pathInterfaceNormal")]
    source = "\n".join((
        """#version 430
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Results { vec4 results[]; };
uint at[44];
ivec3 sceneData = ivec3(0);
struct LuminaBounceHit { bool blockMaterial; vec3 position; vec3 geometricNormal; };
const uint AT_DISTANT = 89u;
const uint AT_NONE = 0x7fffffffu;
uint atHdr(uint i) { return at[i]; }
bool luminaFinite(vec3 v) { return !any(isnan(v)) && !any(isinf(v)); }
float luminaGlassIor() { return 1.5; }
int luminaMaterialAtlas = 0;
vec4 luminaSampleMaterialLod(int atlas, vec2 uv, int layer, float lod) { return vec4(0.5); }
vec3 luminaGlassTransmittance(vec4 texel, vec3 tint, float dist) { return vec3(1.0); }
""",
        triangle_record,
        normal_unpack,
        surface_guides,
        """
struct LuminaTriangleRecordBuffer { LuminaTriangleRecord records[2]; };
struct LuminaGeometryInfo { LuminaTriangleRecordBuffer fallbackRecords; uint quadCount; uint flags; };
LuminaGeometryInfo geometry[1];
vec4 luminaTextureTexel(LuminaGeometryInfo info, vec2 uv, float lod) { return vec4(0.0); }
struct LuminaNearest {
    uint kind;
    uvec2 attr;
    vec2 bary;
    float t;
    bool dielectric;
    bool backFace;
};
const float LUMINA_WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0;
const vec3 LUMINA_WATER_ABSORPTION = vec3(0.035, 0.005, 0.001);
const float LUMINA_BSDF_PI = 3.14159265359;
const float LUMINA_RAY_ORIGIN_EPSILON = 0.0001;
const float LUMINA_RAY_ORIGIN_MAX = 0.001;
struct LuminaInterfaceEvent {
    vec3 refracted;
    float reflectance;
    bool totalInternal;
    vec2 ior;
    float radianceScale;
};
""",
        *(function(bsdf, name) for name in ("uint luminaPcg32(", "float luminaNextFloat(",
            "vec3 luminaWaterBeerLambert(", "float luminaSlabReflectance(",
            "LuminaInterfaceEvent luminaInterfaceEvent(", "void luminaOrthonormalBasis(")),
        *(function(rt_query, name) for name in ("vec2 luminaTriangleHitUv(", "vec3 luminaOffsetRayOrigin(", "float luminaGlassRunBlocks(")),
        function(rt_query, "LuminaTriangleRecord luminaLoadTriangleRecord("),
        dielectric_consts,
        *(function(dielectric, name) for name in ("vec3 pathInterfaceNormal(", "bool pathStepIndirectDielectric(")),
        *(function(data, name) for name in ("uint atHash(", "uint atTriangleBase(", "vec3 atVec(",
            "float atTrianglePdf(", "vec3 atTriangleOrigin(", "uint atHitLight(")),
        """
uint seedForReflect(bool wantReflect) {
    for (uint s = 1u; s < 1024u; ++s) {
        uint tmp = s;
        float u = luminaNextFloat(tmp);
        if (wantReflect ? (u < 0.05) : (u >= 0.15)) return s;
    }
    return 1u;
}

void main() {
    for (uint i = 0u; i < 44u; ++i) at[i] = 0u;
    at[1] = 16u;
    at[2] = 8u;
    at[8] = 1u;
    at[9] = 1u;
    at[20] = floatBitsToUint(-1.0);
    at[21] = floatBitsToUint(-1.0);
    at[22] = floatBitsToUint(8.0);
    at[25] = floatBitsToUint(4.0);
    at[28] = floatBitsToUint(4.0);
    at[31] = floatBitsToUint(8.0);

    LuminaTriangleRecord paneRec;
    paneRec.uvFlags = uvec4(0u, 0u, 0u, 1u | (LUMINA_TRI_THICKNESS_PANE << LUMINA_TRI_THICKNESS_SHIFT));
    paneRec.frame = uvec4(0u, 0u, 0xFFFFFFFFu, 0u);
    geometry[0].fallbackRecords.records[0] = paneRec;
    geometry[0].quadCount = 0u;
    geometry[0].flags = 0u;

    uint transmitSeed = seedForReflect(false);
    uint reflectSeed = seedForReflect(true);

    for (uint n = 0u; n <= 3u; ++n) {
        vec3 origin = vec3(0, 0, 2);
        vec3 previousPos = origin;
        vec3 dir = vec3(0, 0, 1);
        vec3 throughput = vec3(1.0);
        float coneWidth = 0.0;
        bool inMedium = false;
        bool lightListMis = true;
        bool keptDirection = true;
        for (uint i = 0u; i < n; ++i) {
            float z = 3.0 + float(i) * 2.0;
            LuminaNearest nearest = LuminaNearest(2u, uvec2(0u, 0u), vec2(0.25), z - origin.z,
                true, false);
            uint stepSeed = transmitSeed;
            vec3 stepAtten;
            pathStepIndirectDielectric(nearest, origin, dir, previousPos, throughput,
                coneWidth, 0.0, inMedium, lightListMis, stepSeed, stepAtten);
            keptDirection = keptDirection && length(dir - vec3(0, 0, 1)) < 1.0e-5 && lightListMis;
        }
        LuminaBounceHit hit = LuminaBounceHit(true, vec3(0, 0, 8), vec3(0, 0, -1));
        float solidAnglePdf;
        uint light = atHitLight(hit, previousPos, solidAnglePdf);
        results[n] = vec4(light == AT_DISTANT ? 1.0 : 0.0, solidAnglePdf, keptDirection ? 1.0 : 0.0, 0.0);
    }

    vec3 origin = vec3(0, 0, 2);
    vec3 previousPos = origin;
    vec3 dir = vec3(0, 0, 1);
    vec3 throughput = vec3(1.0);
    float coneWidth = 0.0;
    bool inMedium = false;
    bool lightListMis = true;
    LuminaNearest bentNearest = LuminaNearest(2u, uvec2(0u, 0u), vec2(0.25), 5.5,
        true, false);
    uint stepSeed = reflectSeed;
    vec3 stepAtten;
    pathStepIndirectDielectric(bentNearest, origin, dir, previousPos, throughput,
        coneWidth, 0.0, inMedium, lightListMis, stepSeed, stepAtten);
    results[4] = vec4(!lightListMis ? 1.0 : 0.0, length(dir - vec3(0, 0, 1)) > 1.0e-3 ? 1.0 : 0.0, 0.0, 0.0);

    geometry[0].fallbackRecords.records[0].uvFlags.w = 1u | LUMINA_TRI_FLAG_WATER;
    origin = vec3(0, 0, 2);
    previousPos = origin;
    dir = vec3(0.6, 0, 0.8);
    float straightX = origin.x + (8.0 - origin.z) * dir.x / dir.z;
    throughput = vec3(1.0);
    coneWidth = 0.0;
    inMedium = false;
    lightListMis = true;
    stepSeed = transmitSeed;
    LuminaNearest water = LuminaNearest(2u, uvec2(0u, 0u), vec2(0.25), 2.5, true, false);
    bool survives = pathStepIndirectDielectric(water, origin, dir, previousPos, throughput,
        coneWidth, 0.0, inMedium, lightListMis, stepSeed, stepAtten);
    float refractedX = origin.x + (8.0 - origin.z) * dir.x / dir.z;
    results[5] = vec4(straightX, refractedX, dir.x, survives && inMedium ? 1.0 : 0.0);
}
"""))
    return re.sub(r"\bpacked\b", "packedValue", source)


def pane_endpoint_checks(ctx):
    program = ctx.compute_shader(pane_endpoint_source())
    output = ctx.buffer(reserve=96)
    output.bind_to_storage_buffer(0)
    program.run()
    ctx.memory_barrier()
    results = tuple(struct.iter_unpack("4f", output.read()))
    output.release()
    program.release()
    for light, pdf, kept_direction, _ in results[:4]:
        assert light == kept_direction == 1.0 and isclose(pdf, 4.5, rel_tol=1e-6), results
    assert results[4] == (1.0, 1.0, 0.0, 0.0), results
    straight, refracted, direction_x, transmitted = results[5]
    assert transmitted == 1.0 and isclose(direction_x, .6 / (1.0 + 42.0 / 127.0), rel_tol=1e-6), results[5]
    assert isclose(straight, 4.5, rel_tol=1e-6) and 3.5 < refracted < 3.6, results[5]
    print("Production GLSL preserved the emissive-hit PDF across straight-through panes")
    print(f"Water probe reaches x={refracted:.3f} after refraction and x={straight:.3f} on the straight connection")


def camera_gpu_checks(ctx):
    primary_hits = (SHADERS / "include/primary_hits.glsl").read_text(encoding="utf-8")
    camera_ray = function(primary_hits, "vec3 luminaCameraRayDirection(")
    program = ctx.compute_shader('''#version 430
layout(local_size_x = 8, local_size_y = 8) in;
uniform mat4 projection, inverseProjection, viewToWorld;
uniform vec4 viewEyeOffset;
layout(std430, binding = 26) buffer CameraResults { vec4 cameraResults[]; };
''' + camera_ray + '''
void main() {
    uvec2 pixel = gl_GlobalInvocationID.xy;
    vec2 uv = (vec2(pixel) + .5) / 8.0;
    vec3 direction = luminaCameraRayDirection(uv);
    vec3 viewDirection = transpose(mat3(viewToWorld)) * direction;
    vec4 clip = projection * vec4(viewEyeOffset.xyz + viewDirection * 3.0, 1.0);
    cameraResults[pixel.y * 8u + pixel.x] = vec4(clip.xy / clip.w - (uv * 2.0 - 1.0), length(direction) - 1.0, 0.0);
}
''')
    def multiply(a, b):
        return [[sum(a[r][k] * b[k][c] for k in range(4)) for c in range(4)] for r in range(4)]
    def translation(x, y, z):
        return [[1, 0, 0, x], [0, 1, 0, y], [0, 0, 1, z], [0, 0, 0, 1]]
    def rotation_z(angle):
        c, s = cos(angle), sin(angle)
        return [[c, -s, 0, 0], [s, c, 0, 0], [0, 0, 1, 0], [0, 0, 0, 1]]
    def rotation_x(angle):
        c, s = cos(angle), sin(angle)
        return [[1, 0, 0, 0], [0, c, -s, 0], [0, s, c, 0], [0, 0, 0, 1]]
    def upload(name, matrix):
        program[name].write(struct.pack('16f', *(matrix[r][c] for c in range(4) for r in range(4))))
    projection = [[1.2, 0, 0, 0], [0, 1.8, 0, 0], [0, 0, 0, .05], [0, 0, -1, 0]]
    inverse = [[1 / 1.2, 0, 0, 0], [0, 1 / 1.8, 0, 0], [0, 0, 0, -1], [0, 0, 20, 0]]
    output = ctx.buffer(reserve=64 * 16)
    output.bind_to_storage_buffer(26)
    upload('viewToWorld', rotation_x(.4))
    for angle, offset, jitter in ((0, (0, 0, 0), (0, 0)), (.17, (.1, -.2, .03), (.01, -.02)),
                                  (-.3, (-.2, .1, -.01), (-.02, .01))):
        bob = multiply(translation(*offset), multiply(rotation_z(angle), rotation_x(angle * .5)))
        inverse_bob = multiply(rotation_x(-angle * .5), multiply(rotation_z(-angle), translation(*(-v for v in offset))))
        rendered = multiply(translation(*jitter, 0), multiply(projection, bob))
        inverse_rendered = multiply(inverse_bob, multiply(inverse, translation(*(-v for v in jitter), 0)))
        upload('projection', rendered)
        upload('inverseProjection', inverse_rendered)
        program['viewEyeOffset'].value = tuple(inverse_bob[r][3] for r in range(3)) + (0,)
        program.run(); ctx.memory_barrier()
        errors = struct.unpack('256f', output.read())
        assert all(abs(error) < 2e-5 for error in errors), (angle, max(abs(error) for error in errors))
    output.release()
    program.release()
    print('Production primary-ray GPU round trips passed: perspective, jitter, bob translation, roll/pitch and view rotation')


def mis_handoff_checks(ctx, prefix):
    direct = (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8")
    path = (SHADERS / "include/path_decode.glsl").read_text(encoding="utf-8")
    state = (SHADERS / "include/path_state.glsl").read_text(encoding="utf-8")
    flag = next(line for line in state.splitlines() if line.startswith("const uint PATH_NEE_LOCAL"))
    shader = ctx.compute_shader("\n".join((prefix, flag, function(direct, "float atEndpointWeight("), r'''
uniform bool writeContinuation;
layout(std430, binding = 26) buffer Results { uint flags; float weight; };
void evaluateSkyComponents(vec3 direction, out vec3 sky, out vec3 sun) {
    sky = vec3(1.0);
    sun = vec3(0.0);
}
''', function(path, "vec3 pathEvaluateSkyMis("), r'''
void main() {
    if (gl_LocalInvocationIndex != 0u) return;
    if (writeContinuation) {
        flags = atLocalCount(atCandidateCount()) > 0 ? PATH_NEE_LOCAL : 0u;
    } else {
        bool localAvailable = (flags & PATH_NEE_LOCAL) != 0u;
        weight = pathEvaluateSkyMis(vec3(0, 1, 0), ivec2(0), true, localAvailable, 0.2 / (4.0 * AT_PI)).x;
    }
}
''')))
    words = [0] * (176 + 4096)
    words[0], words[4], words[7], words[9] = 3, 32, 10, 1
    words[14], words[15], words[21], words[22] = 40, 1, 168, 176
    words[33] = 1
    words[40:168] = [1 | (64 << 23)] * 64 + [2 | (64 << 23)] * 64
    words[176:] = [1] * 4096
    storage = ctx.buffer(struct.pack(f"{len(words)}I", *words))
    storage.bind_to_storage_buffer(25)
    results = ctx.buffer(reserve=8)
    results.bind_to_storage_buffer(26)
    shader["samplingInfo"].value = (0, 0, 0, 0)
    for share in (20, 65):
        shader["writeContinuation"].value = True
        shader["lightParams"].value = (1, 5, share, 0)
        shader.run()
        ctx.memory_barrier()
        shader["writeContinuation"].value = False
        shader["lightParams"].value = (1, 2, share, 0)
        shader.run()
        ctx.memory_barrier()
        _, weight = struct.unpack("If", results.read())
        assert isclose(weight, .25, rel_tol=1e-6), (share, weight)
    results.release()
    storage.release()
    shader.release()
    print("Production sky MIS uses the queued local proposal at 20% and 65% shares")


def gpu_checks(pane_only=False):
    lock = Path(os.environ["USERPROFILE"]) / "gpu-bench.lock"
    owner = lock.read_text(encoding="utf-8").strip() if lock.exists() else ""
    assert owner.startswith("codex-lumina-nee-at "), "Run through with-gpu-lock.ps1"
    try:
        import moderngl
    except ImportError:
        sys.path[:0] = [str(ROOT / "build/nee-at-test-python"), str(ROOT / "build/sky-test-python")]
        import moderngl
    ctx = moderngl.create_standalone_context(require=430)
    pane_endpoint_checks(ctx)
    if pane_only:
        return
    camera_gpu_checks(ctx)
    data = (SHADERS / "include/nee_at_data.glsl").read_text(encoding="utf-8").replace("set = 0, ", "")
    shader = (SHADERS / "nee_at_prepare.comp").read_text(encoding="utf-8")
    shader = shader.replace("layout(constant_id = 0) const int atPhase = 0;\n#define phase atPhase", "")
    shader = shader.replace("#version 460", "#version 430").replace("#extension GL_EXT_ray_query : require", "")
    hit_policy = (SHADERS / "include/lumina_atlas_hit.glsl").read_text(encoding="utf-8")
    shader = shader.replace('#include "include/path_trace_interface.glsl"', function(hit_policy, "bool luminaCutoutCovered(") + r'''
uniform int phase;
uniform ivec4 samplingInfo;
uniform ivec4 lightParams;
uniform ivec4 sceneData;
uniform vec4 skyColor;
uniform vec4 sunDirection;
uniform vec4 celestialParams;
uniform vec4 cameraOffset;
uniform mat4 feedbackReprojection;
layout(r32f, binding = 0) uniform readonly image2D outputDepth;
uniform sampler2D blockAtlas;
struct LuminaGeometryInfo { uint flags; uint textureIndex; uint layerOffset; };
vec4 luminaTextureTexel(LuminaGeometryInfo info, vec2 uv, float lod) { return textureLod(blockAtlas, uv, lod); }
uniform sampler2DArray luminaMaterialAtlas;
struct LuminaBounceHit {
    bool blockMaterial; vec3 position; vec3 geometricNormal;
    bool translucentLayer; bool isWater; float ior; float distance; float transmissionWeight;
    uvec2 triangleId; vec2 barycentric; vec2 uv; float lod; vec3 tangent; float tangentHandedness;
};
uint luminaPcgHash(uint seed) {
    uint state = seed * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}
uint luminaPcg32(inout uint state) {
    state = state * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}
uint luminaPixelSeed(uvec2 p, uint width, uint frame, uint passIndex) {
    return luminaPcgHash(p.y * width + p.x ^ luminaPcgHash(frame ^ passIndex));
}
float luminaNextFloat(inout uint seed) { return float(luminaPcg32(seed) >> 8u) * (1.0 / 16777216.0); }
float luminaLuminance(vec3 c) { return dot(c, vec3(.2126, .7152, .0722)); }
vec3 luminaSrgbToLinear(vec3 c) { return mix(c / 12.92, pow((c + .055) / 1.055, vec3(2.4)), step(vec3(.04045), c)); }
float luminaResolveEmissionLevel(float level, vec2 uv) {
    return level >= 0.0 ? level : -level * textureLod(luminaMaterialAtlas, vec3(uv, 1.0), 0.0).g;
}
vec3 luminaBlockEmission(vec4 texel, vec3 tint, float level) {
    return luminaSrgbToLinear(clamp(texel.rgb * tint, 0.0, 1.0)) * texel.a * level;
}
vec3 luminaCachedSkyRadiance(vec3 d, vec3 sun) {
    return skyColor.rgb * (.1 + 3.0 * max(d.y, 0.0)) * (1.0 + 5.0 * pow(max(dot(d, sun), 0.0), 24.0));
}
vec3 luminaAtmosphereDisks(vec3 d, vec3 a, float b, vec3 c, float e, float f) { return vec3(0.0); }
const float LUMINA_HORIZON_OFFSET = -.07;
float luminaSunHorizonOverlap(float elevation, float horizon, float radius) { return elevation > horizon - radius ? 1.0 : 0.0; }
vec3 luminaCachedCelestialTransmittance(bool moon) { return vec3(1); }
''').replace('#include "include/nee_at_data.glsl"', data)
    program = ctx.compute_shader(shader)
    prefix = shader[:shader.index("shared uint scan[128];")]
    environment = (SHADERS / "nee_at_environment.comp").read_text(encoding="utf-8")
    environment = environment[environment.index("shared uvec3 nodes[AT_ENV_COUNT];"):]
    env_program = ctx.compute_shader(prefix.replace("local_size_x = 8, local_size_y = 8", "local_size_x = 64") + environment)
    floats = lambda x: struct.unpack("I", struct.pack("f", x))[0]
    identity = struct.pack("16f", 1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1)
    for width, height in ((17, 11), (32, 24), (129, 65)):
        count = 91
        pixels = width * height
        tiles_x, tiles_y = (width + 14) // 8, (height + 14) // 8
        low_pixels = ((width + 1) // 2) * ((height + 1) // 2)
        cursor = 32
        def take(n):
            nonlocal cursor
            old = cursor
            cursor += n
            return old
        offsets = [take(4096), take(count), take(count), take(24 * count),
                   take(3 * pixels), take(3 * pixels), take(2 * pixels), take(2 * low_pixels),
                   take(tiles_x * tiles_y * 128), take(count + 1), take(((count + 64) // 64) * 2), take(88 * 8), take(4096), take(88)]
        cursor = (cursor + 15) & ~15
        offsets.append(take(count * 16))
        words = [0] * (cursor + 16)
        h = [0] * 32
        h[0] = count
        h[1:4] = [offsets[0], offsets[0] + 56, 15]
        h[8] = floats(1)
        h[4:7] = offsets[1:4]
        h[10:15] = offsets[4:9]
        h[15:21] = [tiles_x, width, height, offsets[9], offsets[10], (width + 1) // 2]
        h[21:24] = offsets[11:14]
        h[27] = offsets[14]
        words[:32] = h
        for triangle in range(2):
            base = offsets[0] + triangle * 28
            words[base + 7] = floats(1)
            words[base + 11] = 0x00FFFFFF
            words[base + 15] = floats(.5)
            words[base + 8] = floats(1)
            words[base + 13] = floats(1)
            for j, value in enumerate((.25, .5, .75)): words[base + 4+j] = floats(value)
            words[base + 23] = floats(.5)
            for j in range(6): words[base + 16 + j] = floats(.5)
        words[cursor:] = [0xDEADBEEF] * 16
        storage = ctx.buffer(struct.pack(f"{len(words)}I", *words))
        storage.bind_to_storage_buffer(25)
        storage.bind_to_storage_buffer(23)
        depth = ctx.texture((width, height), 1, struct.pack(f"{pixels}f", *([.5] * pixels)), dtype="f4")
        depth.bind_to_image(0, read=True, write=False)
        atlas = ctx.texture((1, 1), 4, struct.pack("4f", .8, .4, .2, 1), dtype="f4")
        atlas.use(1)
        materials = ctx.texture_array((1, 1, 3), 4, struct.pack("12f", *([0.0] * 12)), dtype="f4")
        materials.use(2)
        program["blockAtlas"].value = 1
        program["luminaMaterialAtlas"].value = 2
        program["feedbackReprojection"].write(identity)
        program["cameraOffset"].value = (0, 0, 0, 1)
        env_program["skyColor"].value = (.3, .5, .8, 0)
        program["sunDirection"].value = (0, 1, 0, 1)
        program["celestialParams"].value = (3, 0, .02, 0)
        program["lightParams"].value = (1, 8, 65 | (75 << 8) | (3 << 16), floats(.005))
        for key in ("sunDirection", "celestialParams"):
            if key in env_program: env_program[key].value = program[key].value
        for frame in range(4):
            program["samplingInfo"].value = (0, frame, 8, 0)
            program["sceneData"].value = (frame, 0, 0, width)
            h[9] = int(frame > 0)
            h[25] = int(frame == 0)
            h[26] = 1
            h[12] = int(frame % 2 == 0)
            if frame:
                h[10], h[11] = h[11], h[10]
            storage.write(struct.pack("7I", *h[:7]), offset=0)
            storage.write(struct.pack("15I", *h[9:24]), offset=36)
            storage.write(struct.pack("2I", *h[25:27]), offset=100)
            storage.write(struct.pack("I", h[27]), offset=108)
            if h[12]:
                env_program.run()
                ctx.memory_barrier()
            for phase in (0, 1, 2, 3, 4, 5):
                program["phase"].value = phase
                if phase in (0, 2, 4): gx, gy = (count + 64) // 64, 1
                elif phase == 1: gx, gy = ((width + 1) // 2 + 7) // 8, ((height + 1) // 2 + 7) // 8
                elif phase == 3: gx, gy = 1, 1
                elif phase == 5: gx, gy = tiles_x, tiles_y
                program.run(group_x=gx, group_y=gy)
                ctx.memory_barrier()
            values = struct.unpack(f"{len(words)}I", storage.read())
            for triangle in range(2):
                packed = struct.unpack("16f", struct.pack("16I", *values[h[27]+triangle*16:h[27]+(triangle+1)*16]))
                assert packed[:3] == (.25 - frame*16, .5, .75), packed
                assert packed[4:6] == (0, 0) and packed[7:] == (0, 1, 0, 0, 0, 0, 1, 0, 0), packed
                for channel, srgb in enumerate((.8, .4, .2)):
                    baked = struct.unpack("f", struct.pack("I", values[offsets[0] + triangle*28 + 25 + channel]))[0]
                    assert isclose(baked, ((srgb+.055)/1.055)**2.4, rel_tol=1e-5)
                    if channel == 0: assert isclose(packed[3], baked, rel_tol=1e-6) and isclose(packed[6], baked*.5, rel_tol=1e-6)
            assert values[cursor:] == (0xDEADBEEF,) * 16
            proxy_count = values[7]
            counts = values[h[4]:h[4]+count]
            pairs = values[h[6]:h[6]+2*proxy_count]
            proxies, multiplicities = pairs[0::2], pairs[1::2]
            assert proxy_count == sum(counts) and 0 < proxy_count <= 12 * count
            assert all(proxies.count(i) == counts[i] for i in range(count))
            assert all(m == counts[light] for light, m in zip(proxies, multiplicities))
            assert set(values[h[22]:h[22]+4096]) == set(range(1, 89))
            for leaf in range(88):
                baked = struct.unpack("3f", struct.pack("3I", *values[h[21]+leaf*8+2:h[21]+leaf*8+5]))
                assert all(c > 0 and c < 100 for c in baked), baked
                assert isclose(baked[0] / baked[2], .3/.8, rel_tol=1e-5), baked
                maximum = struct.unpack("f", struct.pack("I", values[h[21]+leaf*8+5]))[0]
                assert maximum == max(baked)
            for tile in range(tiles_x * tiles_y):
                row = values[h[14]+128*tile:h[14]+128*(tile+1)]
                indices = [v & 0x7FFFFF for v in row]
                assert indices == sorted(indices)
                assert all(i < count for i in indices)
                assert all((v >> 23) == indices.count(i) for v, i in zip(row, indices))
            feedback = []
            for i in range(pixels): feedback.extend((0x80000000 | 42, floats(10), floats(.5)))
            storage.write(struct.pack(f"{len(feedback)}I", *feedback), offset=h[11] * 4)
            if frame > 0: assert counts[42] / proxy_count > .65
        h[25] = 0
        h[26] = 0
        h[12] = 0
        storage.write(struct.pack("I", 0), offset=48)
        storage.write(struct.pack("2I", 0, 0), offset=100)
        sparse = []
        for y in range(height):
            for x in range(width):
                sparse.extend((42 if x < 2 and y < 2 else 0x7fffffff, floats(10 if x < 2 and y < 2 else 0), floats(.5)))
        storage.write(struct.pack(f"{len(sparse)}I", *sparse), offset=h[10] * 4)
        for phase in (0, 1, 2, 3, 4, 5):
            program["phase"].value = phase
            if phase in (0, 2, 4): gx, gy = (count + 64) // 64, 1
            elif phase == 1: gx, gy = ((width + 1) // 2 + 7) // 8, ((height + 1) // 2 + 7) // 8
            elif phase == 3: gx, gy = 1, 1
            else: gx, gy = tiles_x, tiles_y
            program.run(group_x=gx, group_y=gy)
            ctx.memory_barrier()
        values = struct.unpack(f"{len(words)}I", storage.read())
        assert values[h[18] + count] == 1
        counts = values[h[4]:h[4] + count]
        assert min(counts) >= 1 and sum(counts) == values[7] <= 12 * count
        if width == 129:
            empty = [value for _ in range(pixels) for value in (0x7fffffff, 0, floats(.5))]
            storage.write(struct.pack(f"{len(empty)}I", *empty), offset=h[10] * 4)
            for phase in (0, 1, 2):
                program["phase"].value = phase
                gx, gy = ((width + 1) // 2 + 7) // 8, ((height + 1) // 2 + 7) // 8
                if phase != 1: gx, gy = (count + 64) // 64, 1
                program.run(group_x=gx, group_y=gy)
                ctx.memory_barrier()
            baseline = struct.unpack(f"{len(words)}I", storage.read())
            assert abs(counts[42] - baseline[h[4] + 42]) <= 2
        assert values[h[23]:h[23] + 88] == tuple(values[h[21] + i * 8] for i in range(88))
        assert values[cursor:] == (0xDEADBEEF,) * 16
        if width >= 32:
            boundary = [value for _ in range(pixels) for value in (0x7fffffff, 0, floats(.5))]
            for y in (6, 7):
                for x in (16, 17): boundary[(y * width + x) * 3:(y * width + x) * 3 + 3] = (42, floats(10), floats(.5))
            storage.write(struct.pack(f"{len(boundary)}I", *boundary), offset=h[10] * 4)
            for phase in (0, 1):
                program["phase"].value = phase
                gx, gy = (count + 64) // 64, 1
                if phase == 1: gx, gy = ((width + 1) // 2 + 7) // 8, ((height + 1) // 2 + 7) // 8
                program.run(group_x=gx, group_y=gy)
                ctx.memory_barrier()
            pool = struct.unpack("If", storage.read(size=8, offset=(h[13] + (3 * h[20] + 7) * 2) * 4))
            assert pool[0] == 42 and isclose(pool[1], .05, rel_tol=1e-6), pool
        feedback_check = ctx.compute_shader(prefix + r'''
uniform float checkedDepth;
layout(std430, binding = 26) buffer FeedbackResults { vec4 feedbackResults[]; };
void main() {
    if (gl_LocalInvocationIndex != 0u) return;
    uint seed = 123u;
    AtFeedback feedback = atReadReprojectedFeedback(ivec2(0), checkedDepth, seed);
    feedbackResults[0] = vec4(float(feedback.light), feedback.weight, float(atRemap(42u)), 0.0);
}
''')
        storage.write(struct.pack("2I", h[6], 1), offset=28 * 4)
        storage.write(struct.pack("I", 0x7fffffff), offset=h[6] * 4)
        storage.write(struct.pack("3I", 89, floats(1e12), floats(.5)), offset=h[10] * 4)
        storage.write(struct.pack("2I", 42, floats(10)), offset=h[13] * 4)
        result_buffer = ctx.buffer(reserve=16)
        result_buffer.bind_to_storage_buffer(26)
        feedback_check["feedbackReprojection"].write(identity)
        feedback_check["lightParams"].value = program["lightParams"].value
        feedback_check["checkedDepth"].value = .5
        feedback_check.run(); ctx.memory_barrier()
        result = struct.unpack("4f", result_buffer.read())
        assert result[0] == 42 and isclose(result[1], .05, rel_tol=1e-6) and result[2] == 42, result
        storage.write(struct.pack("I", values[h[21] + 42 * 8]), offset=(h[23] + 41) * 4)
        feedback_check.run(); ctx.memory_barrier()
        assert struct.unpack("4f", result_buffer.read())[2] == 43
        storage.write(struct.pack("I", values[h[21] + 41 * 8]), offset=(h[23] + 41) * 4)
        storage.write(struct.pack("2I", 0, 0), offset=28 * 4)
        storage.write(struct.pack("2I", 0x7fffffff, 0), offset=h[13] * 4)
        for weight, expected in ((10, .05), (1e-30, 1e-12)):
            storage.write(struct.pack("3I", 42, floats(weight), floats(.5)), offset=h[10] * 4)
            feedback_check.run(); ctx.memory_barrier()
            result = struct.unpack("4f", result_buffer.read())
            assert result[0] == 42 and isclose(result[1], expected, rel_tol=1e-6), result
        shifted = list(struct.unpack('16f', identity))
        shifted[12] = 2.0 / width
        feedback_check["feedbackReprojection"].write(struct.pack('16f', *shifted))
        feedback_check["checkedDepth"].value = .5
        storage.write(struct.pack('3I', 0, floats(20), floats(.5)), offset=(h[10] + 3) * 4)
        feedback_check.run(); ctx.memory_barrier()
        result = struct.unpack('4f', result_buffer.read())
        assert result[0] == 0 and isclose(result[1], .1, rel_tol=1e-6), result
        result_buffer.release()
        lookup = ctx.compute_shader(prefix + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    if (gl_LocalInvocationIndex != 0u) return;
    LuminaBounceHit hit;
    hit.blockMaterial = true; hit.position = vec3(7, .3, .5); hit.geometricNormal = vec3(0, 0, 1);
    float pdf;
    uint light = atHitLight(hit, vec3(7, .3, 2), pdf);
    results[0] = vec4(float(light), pdf, 0, 0);
    light = atHitLight(hit, vec3(7, .3, -1), pdf);
    results[1] = vec4(light == AT_NONE ? 1.0 : 0.0, pdf, 0, 0);
}
''')
        b = offsets[0]
        record = [0] * 28
        record[3] = 2 + 2 * 16
        for j, value in enumerate((.25, .25, .5)): record[4+j] = floats(value)
        record[8] = floats(8); record[13] = floats(8); record[15] = floats(32)
        storage.write(struct.pack("28I", *record), offset=b*4)
        cell_hash = [0] * (16 + 65 * 2)
        cell_hash[(7 * 73856093) & 15] = 65
        for i in range(65):
            cell_hash[16 + i * 2] = 1 if i == 0 else 2
            cell_hash[16 + i * 2 + 1] = i
        storage.write(struct.pack(f"{len(cell_hash)}I", *cell_hash), offset=h[2]*4)
        output = ctx.buffer(reserve=32)
        output.bind_to_storage_buffer(26)
        lookup["sceneData"].value = (0, 0, 0, width)
        lookup.run(); ctx.memory_barrier()
        result = struct.unpack("8f", output.read())
        light, pdf = result[:2]
        assert light == 89 and isclose(pdf, 2.25/32, rel_tol=1e-6), (light, pdf)
        assert result[4:] == (1.0, 0.0, 0.0, 0.0), result
        output.release()
        storage.write(struct.pack("28I", *words[b:b + 28]), offset=b * 4)
        storage.write(struct.pack("I", 1), offset=(b + 22) * 4)
        storage.write(struct.pack("I", 1), offset=25 * 4)
        program["phase"].value = 0
        for alpha in (.49, .5):
            atlas.write(struct.pack("4f", .8, .4, .2, alpha))
            program.run(group_x=(count + 64) // 64)
            ctx.memory_barrier()
            power, _, red = struct.unpack("3f", storage.read(size=12, offset=(b + 23) * 4))
            if alpha < .5:
                assert power == red == 0.0, (alpha, power, red)
            else:
                assert power > 0.0 and isclose(red, alpha * ((.8 + .055) / 1.055)**2.4, rel_tol=1e-5)
        storage.release(); depth.release(); atlas.release(); materials.release()
    mis_handoff_checks(ctx, prefix)
    maps = ctx.compute_shader(prefix + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uvec2 p = gl_GlobalInvocationID.xy;
    if (any(greaterThanEqual(p, uvec2(128)))) return;
    vec2 uv = (vec2(p) + .5) / 128.0;
    vec3 d = atSquareToSphere(uv);
    results[(p.y * 128u + p.x) * 2u] = vec4(d, length(atSphereToSquare(d) - uv));
    results[(p.y * 128u + p.x) * 2u + 1u] = vec4(d * d, 0.0);
}
''')
    output = ctx.buffer(reserve=128*128*32)
    output.bind_to_storage_buffer(26)
    maps.run(group_x=16, group_y=16)
    ctx.memory_barrier()
    result = struct.unpack(f"{128*128*8}f", output.read())
    assert max(result[3::8]) < 2e-5
    for axis in range(3):
        assert abs(sum(result[axis::8]) / (128*128)) < 1e-5
        assert abs(sum(result[axis+4::8]) / (128*128) - 1/3) < 2e-4
    output.release()
    def expand(file):
        text = file.read_text(encoding="utf-8")
        return re.sub(r'#include "([^"]+)"', lambda m: expand(file.parent / m[1]), text)
    bsdf = expand(SHADERS / "include/bsdf.glsl").replace("set = 0, ", "")
    bsdf_test = ctx.compute_shader("#version 430\n" + bsdf + r'''
layout(local_size_x = 64) in;
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uint i = gl_GlobalInvocationID.x;
    uint seed = luminaPcgHash(i + 1u);
    LuminaSurface m = luminaSurfaceFromPrimary(vec3(.5), vec3(0), 1.0, 1.0);
    vec3 n = vec3(0, 0, 1);
    LuminaBsdfSample s = luminaSampleBsdf(m, n, n, seed);
    results[i * 3u] = vec4(s.f * max(dot(n, s.direction), 0.0) / s.pdf, 0.0);
    m.diffuseWeight = 0.0;
    s = luminaSampleBsdf(m, n, n, seed);
    results[i * 3u + 1u] = vec4(s.pdf, luminaBsdfPdf(m, n, n, n), 0, 0);
    m.specularF0 = vec3(.9); m.linearRoughness = .25;
    s = luminaSampleBsdf(m, n, n, seed);
    vec3 thp = s.pdf > 0.0 ? s.f * max(dot(n, s.direction), 0.0) / s.pdf : vec3(0);
    results[i * 3u + 2u] = vec4(thp, s.pdf > 0.0 ? abs(s.pdf - luminaBsdfPdf(m, n, n, s.direction)) : 0.0);
}
''')
    output = ctx.buffer(reserve=4096*48)
    output.bind_to_storage_buffer(26)
    bsdf_test.run(group_x=64)
    ctx.memory_barrier()
    result = struct.unpack(f"{4096*12}f", output.read())
    for i in range(4096):
        assert all(abs(v - .5) < 1e-5 for v in result[i*12:i*12+3])
        assert result[i*12+4:i*12+6] == (0.0, 0.0)
        assert result[i*12+11] < 1e-5
    energy = sum(result[8::12]) / 4096
    assert .6 < energy <= 1.0
    output.release()
    print(f"Production NEE-AT GPU proxy/feedback/tile/environment and BSDF checks passed on {ctx.info['GL_RENDERER']}")


if __name__ == "__main__":
    if "--pane-endpoint" in sys.argv:
        gpu_checks(pane_only=True)
        sys.exit(0)
    nee_at_gl43_source()
    preparation_scaling_checks()
    stability_checks()
    estimator_checks()
    if "--gpu" in sys.argv:
        gpu_checks()
