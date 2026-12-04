"""Exercise production NEE-AT preparation, sampling and pane transport GLSL on the GPU.

GPU execution must be wrapped in run/scripts/profiling/with-gpu-lock.ps1.
Python dependencies: pip install --target build/nee-at-test-python moderngl.
Use --pane-endpoint to run the pane emissive-hit GLSL regression on its own.
"""
from math import isclose, sin, cos
from pathlib import Path
import os
import re
import struct
import sys

from glsl import function, load, moderngl


def pane_endpoint_source():
    dielectric = load("include/path_dielectric.glsl", includes=False)
    triangle_record = load("include/triangle_record.glsl", includes=False)
    normal_unpack = load("include/normal_unpack.glsl", includes=False)
    surface_guides = load("include/surface_guides.glsl", includes=False)
    bsdf = load("include/bsdf.glsl", includes=False)
    rt_query = load("include/rt_query.glsl", includes=False)
    dielectric_consts = dielectric[dielectric.index("const uint BRANCH_SEED"):dielectric.index("vec3 pathInterfaceNormal")]
    source = "\n".join((
        """#version 430
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Results { vec4 results[]; };
ivec3 sceneData = ivec3(0);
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
        "const uint LUMINA_INDEXED_TEXTURE_FLAG = 1u;\n"
        "vec3 luminaFeatureTranslucentTint(LuminaGeometryInfo geom, LuminaTriangleRecord record, vec2 uv) { return vec3(1.0); }",
        dielectric_consts,
        *(function(dielectric, name) for name in ("vec3 pathInterfaceNormal(", "bool pathStepIndirectDielectric(")),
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
            vec3 reflectionNormal;
            pathStepIndirectDielectric(nearest, origin, dir, previousPos, throughput,
                coneWidth, 0.0, inMedium, lightListMis, stepSeed, reflectionNormal);
            keptDirection = keptDirection && length(dir - vec3(0, 0, 1)) < 1.0e-5 && lightListMis;
        }
        results[n] = vec4(previousPos == vec3(0, 0, 2) ? 1.0 : 0.0, 0.0, keptDirection ? 1.0 : 0.0, 0.0);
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
    vec3 reflectionNormal;
    pathStepIndirectDielectric(bentNearest, origin, dir, previousPos, throughput,
        coneWidth, 0.0, inMedium, lightListMis, stepSeed, reflectionNormal);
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
        coneWidth, 0.0, inMedium, lightListMis, stepSeed, reflectionNormal);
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
    for kept_origin, _, kept_direction, _ in results[:4]:
        assert kept_origin == kept_direction == 1.0, results
    assert results[4][:2] == (1.0, 1.0), results[4]
    straight, refracted, direction_x, transmitted = results[5]
    assert transmitted == 1.0 and direction_x > 0.0 and 0.0 < refracted < straight, results[5]
    print("Production GLSL kept the emissive-hit MIS origin across straight-through panes")
    print(f"Water probe reaches x={refracted:.3f} after refraction and x={straight:.3f} on the straight connection")


def camera_gpu_checks(ctx):
    primary_hits = load("include/primary_hits.glsl", includes=False)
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


def nee_shader_prefix():
    hit_policy = load("include/lumina_atlas_hit.glsl", includes=False)
    bsdf = load("include/bsdf.glsl", includes=False)
    radiance = load("include/rt_query.glsl", includes=False)
    path_interface = load("include/path_trace_interface.glsl", includes=False)
    return "\n".join((
        r'''
uniform ivec4 sceneData, lightParams, samplingInfo;
uniform vec4 cameraOffset, sunDirection, celestialParams, traceParams;
uniform mat4 feedbackReprojection;
const uint LUMINA_NO_MATERIAL_TEXTURE = 0xFFFFFFFFu;
uniform sampler2D textures[1];
const uint LUMINA_BLOCK_ATLAS_TEXTURE_INDEX = 0u;
const float LUMINA_HORIZON_OFFSET = -.07;
#define LUMINA_BSDF_PI 3.14159265359
float luminaSampleHitAtlasEmission(uint materialTexture, vec2 uv, float lod) { return 1.0; }
vec3 luminaCachedSkyRadiance(vec3 d, vec3 sun) { return vec3(1.0 + max(d.y, 0.0)); }
const vec3 LUMINA_MOON_DISK_RADIANCE = vec3(1.0);
float luminaDiskHorizonFade(float y) { return 1.0; }
float luminaSunHorizonOverlap(float elevation, float horizon, float radius) { return 1.0; }
vec3 luminaCachedCelestialTransmittance(bool moon) { return vec3(1.0); }
struct LuminaBounceHit { bool blockMaterial; vec3 position; vec3 geometricNormal; };
''',
        function(hit_policy, "bool luminaCutoutCovered("),
        function(hit_policy, "bool luminaHasBrightness("),
        function(radiance, "float luminaCombineEmission("),
        function(bsdf, "vec3 luminaSrgbToLinear("),
        function(path_interface, "vec3 luminaBlockEmission("),
        *(function(bsdf, signature) for signature in (
            "float luminaLuminance(", "int luminaSignExtend(", "uint luminaPcgHash(", "uint luminaPcg32(", "float luminaNextFloat(",
            "void luminaOrthonormalBasis(", "vec3 luminaToWorld(", "vec3 luminaSampleSunDirection("
        )),
    ))


def light_sampling_checks(ctx):
    data = load("include/nee_at_data.glsl", includes=False)
    nee_at = load("include/nee_at.glsl", includes=False)
    prefix = nee_shader_prefix()
    local_size = "layout(local_size_x = 64) in;"

    def compute(source):
        source = re.sub(r"sampler2D\(textures\[nonuniformEXT\([^)]*\)\], tracerTextureSampler\)", "textures[0]", source)
        return ctx.compute_shader(re.sub(r"\bpacked\b", "packedValue", source))

    def production(name):
        return (load(name, includes=False)
                .replace("#extension GL_EXT_ray_query : require", "")
                .replace('#include "include/path_trace_interface.glsl"', prefix)
                .replace('#include "include/nee_at_data.glsl"', data)
                .replace('#include "include/alias_build.glsl"', load("include/alias_build.glsl", includes=False)))

    prepare = compute(production("nee_at_prepare.comp")
                      .replace("layout(constant_id = 0) const int atPhase = 0;", "uniform int atPhase;"))
    environment = compute(production("nee_at_environment.comp"))
    skies = compute("\n".join(("#version 430", local_size, prefix, data, '''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uint idx = gl_GlobalInvocationID.x;
    uint seed = luminaPcgHash(idx + 1u);
    uint light = AT_SKY_FIRST + idx % AT_OCTANTS;
    uint patchIndex = (idx / AT_OCTANTS) % AT_PATCHES_PER_OCTANT;
    vec2 inside = vec2(luminaNextFloat(seed), luminaNextFloat(seed)) * 0.9 + 0.05;
    vec3 direction = atSkyPatchDirection(light, patchIndex, inside);
    float pdf = atSkyDirectionPdf(direction);
    float expected = atPatchDirectionPdf(light, patchIndex);
    vec3 moon = luminaSampleSunDirection(-sunDirection.xyz, celestialParams.z, seed);
    results[idx] = vec4(atSkyOctant(direction) == light && pdf == expected ? 1.0 : 0.0, pdf,
        dot(moon, -sunDirection.xyz), luminaLuminance(atMoonRadiance(-sunDirection.xyz)) * (atMoonRadiance(-moon) == vec3(0.0) ? 1.0 : 0.0));
}
''')))
    at_point = nee_at[nee_at.index("struct AtPoint"):nee_at.index("float atEndpointWeight(")]
    probes = compute("\n".join(("#version 430", local_size, prefix, data, at_point,
                                function(nee_at, "bool atSampleBlockPoint("), '''
uniform vec3 position;
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uint idx = gl_GlobalInvocationID.x;
    uint seed = luminaPcgHash(idx + 1u);
    float total = atTotalCelestialPower();
    float celestial = atCelestialShare(total);
    uint light = atSelectLight(luminaNextFloat(seed), total, celestial);
    AtPoint point;
    bool hit = atSampleBlockPoint(AT_FIRST_STATIC, position, vec3(0.0), true, 1e6, 1.0, point, seed);
    float analytic = hit ? point.distance * point.distance / abs(point.direction.y) : 0.0;
    results[idx] = vec4(light == AT_FIRST_STATIC ? atLightPdf(light, total, celestial) : 0.0,
        hit ? 1.0 : 0.0, hit ? point.solidAnglePdf : 0.0, analytic);
}
''')))

    def float_bits(value):
        return struct.unpack("I", struct.pack("f", value))[0]

    def half2(x, y):
        return struct.unpack("I", struct.pack("2e", x, y))[0]

    octants, patches_per_octant = 2 ** 3, 4 * 8
    first_dynamic = 2 + octants
    static_light = 1 << 15
    surface_count = 1
    budget = (1 + 8) * surface_count
    words = [0] * 32

    def region(contents):
        first = len(words)
        words.extend(contents)
        return first

    face_class = 2
    lights_base = region([0, 0, 0, 0, 1 << 16, *([0] * 7), 0, 0, 1 << (8 * (face_class - 2)), 0])
    origin, e1, e2 = (0.0, 0.0, 0.0), (0.0, 0.0, 1.0), (1.0, 0.0, 0.0)
    cutout = 1 << 5
    has_pixels = 1 << 6
    texture_cutout = 1 << 28
    quads_base = region([*(float_bits(v) for v in (*origin, *e1, *e2)), 0, 0, cutout | has_pixels,
                         0, 0, half2(0, 1), half2(1, 0)])
    pixels_base = region([0] * (2 * 3))
    bake_base = region([texture_cutout, (1 << 16) | 1, 0, 0, 1, 0xFFFFFFFF, float_bits(1.0), 1, 0])
    active_base = region([static_light])
    dirty_base = region([static_light])
    multiplicity_base = region([0] * (static_light - first_dynamic + 1))
    prefix_base = region([0] * surface_count)
    proxies_base = region([0] * budget)
    groups_base = region([0])
    alias_base = region([0])
    sky_base = region([0] * (first_dynamic + octants * patches_per_octant * 2))
    words[:26] = [lights_base, quads_base, quads_base, pixels_base, bake_base, active_base, dirty_base,
                  multiplicity_base, prefix_base, proxies_base, groups_base, alias_base, sky_base,
                  0, 0, 0, 0,
                  surface_count, 1, surface_count, static_light + 1, 0, 0, 0, 0, 0]

    storage = ctx.buffer(struct.pack(f"{len(words)}I", *words))
    sample_count = 4096
    output = ctx.buffer(reserve=sample_count * 16)
    atlas = ctx.texture((1, 1), 4, dtype="f4")
    storage.bind_to_storage_buffer(25)
    output.bind_to_storage_buffer(26)
    atlas.use(0)
    for shader in (prepare, probes, environment, skies):
        for name, value in (("sceneData", (0, 0, 0, 0)), ("lightParams", (1, 4, 0, 0)),
                            ("cameraOffset", (0, 0, 0, 1)), ("celestialParams", (0, 0, .01, 0)),
                            ("sunDirection", (0, 1, 0, 0)), ("traceParams", (64, 0, 0, 0))):
            if name in shader:
                shader[name].value = value

    def bake(alpha):
        storage.write(struct.pack(f"{len(words)}I", *words))
        atlas.write(struct.pack("4f", .8, .4, .2, alpha))
        for phase in range(8):
            prepare["atPhase"].value = phase
            prepare.run(group_x=1)
            ctx.memory_barrier()

    def sample(position):
        probes["position"].value = position
        probes.run(group_x=sample_count // 64)
        ctx.memory_barrier()
        return list(struct.iter_unpack("4f", output.read()))

    front, back = (0.3, 2.0, 0.6), (0.3, -2.0, 0.6)
    bake(1.0)
    for selection_pdf, hit, pdf, analytic in sample(front):
        assert isclose(selection_pdf, 1.0, rel_tol=1e-6), "Sun and sky without power still received proxies"
        assert hit == 1.0 and isclose(pdf, analytic, rel_tol=1e-4), (hit, pdf, analytic)
    assert all(hit == 0.0 for _, hit, _, _ in sample(back)), "Light was sampled from behind its glowing face"

    for shader in (environment, skies):
        shader["celestialParams"].value = (0, 1, .01, 0)
    environment.run(group_x=octants)
    ctx.memory_barrier()
    skies.run(group_x=sample_count // 64)
    ctx.memory_barrier()
    sky = list(struct.iter_unpack("4f", output.read()))
    assert all(found == 1.0 for found, _, _, _ in sky), "Sky direction and patch PDFs disagreed"
    assert all(weight > 0.0 for _, weight, _, _ in sky), "Sky pass left a patch without weight"
    disc_cosine = cos(.01)
    assert all(cosine >= disc_cosine - 1e-6 for _, _, cosine, _ in sky), "A sampled moon direction left the moon disc"
    assert all(lit > 0.0 for _, _, _, lit in sky), "Moon was dark at its centre or shone from the opposite side"

    bake(.25)
    assert all(hit == 0.0 for _, hit, _, _ in sample(front)), "Transparent cutout contributed light"

    for resource in (atlas, output, storage, skies, environment, probes, prepare):
        resource.release()
    print("Production NEE validates surface proxies, area PDFs, backface culling, cutouts, sky PDFs, and the moon disc")


def bsdf_energy_checks(ctx):
    bsdf = load("include/bsdf.glsl")
    bsdf_test = ctx.compute_shader("#version 430\n" + bsdf + r'''
layout(local_size_x = 64) in;
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uint i = gl_GlobalInvocationID.x;
    uint seed = luminaPcgHash(i + 1u);
    LuminaSurface m = luminaSurfaceFromPrimary(vec3(.5), vec3(0), 1.0, 1.0);
    vec3 n = vec3(0, 0, 1);
    LuminaBsdfSample s = luminaSampleBsdf(m, n, n, n, 1, 1, seed);
    results[i * 3u] = vec4(s.f * max(dot(n, s.direction), 0.0) / s.pdf, 0.0);
    m.diffuseWeight = 0.0;
    s = luminaSampleBsdf(m, n, n, n, 1, 1, seed);
    results[i * 3u + 1u] = vec4(s.pdf, luminaBsdfPdf(m, n, n, n), 0, 0);
    m.specularF0 = vec3(.9); m.linearRoughness = .25;
    s = luminaSampleBsdf(m, n, n, n, 1, 1, seed);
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
    assert 0.0 < energy <= 1.0
    output.release()


def gpu_checks(pane_only=False):
    lock = Path(os.environ["USERPROFILE"]) / "gpu-bench.lock"
    owner = lock.read_text(encoding="utf-8").strip() if lock.exists() else ""
    assert owner.startswith("codex-lumina-nee-at "), "Run through with-gpu-lock.ps1"
    ctx = moderngl.create_standalone_context(require=430)
    try:
        pane_endpoint_checks(ctx)
        if not pane_only:
            camera_gpu_checks(ctx)
            light_sampling_checks(ctx)
            bsdf_energy_checks(ctx)
    finally:
        ctx.release()


if __name__ == "__main__":
    if "--pane-endpoint" in sys.argv:
        gpu_checks(pane_only=True)
        sys.exit(0)
    gpu_checks()
