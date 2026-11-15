"""Glass cell walk and one-query glass visibility: analytic optics and production GLSL with plane-query mocks.

GPU checks exercise the crossing and connection code, not a Vulkan BVH or a game scene.
"""
from math import asin, cos, sin, sqrt, tan, pi, isclose
from pathlib import Path
import re
import struct

ROOT = Path(__file__).resolve().parents[3]
INCLUDE = ROOT / "src/main/resources/assets/lumina/shaders/include"


def read_path_trace_shader():
    pattern = re.compile(r'#include\s+"(include/(?:path_trace_guide|nee_at_requests|nee_at_passes)\.glsl)"')
    shaders = INCLUDE.parent
    text = (shaders / "path_trace.comp").read_text(encoding="utf-8")
    return pattern.sub(lambda m: (shaders / m.group(1)).read_text(encoding="utf-8"), text)


def fresnel(c, n1, n2):
    st2 = (n1 / n2) ** 2 * max(1 - c * c, 0)
    if st2 >= 1:
        return 1.0
    ct = sqrt(1 - st2)
    rs = (n1 * c - n2 * ct) / (n1 * c + n2 * ct)
    rp = (n1 * ct - n2 * c) / (n1 * ct + n2 * c)
    return (rs * rs + rp * rp) / 2


def slab(degrees, ior=1.5):
    angle = degrees * pi / 180
    ci = sqrt(1 - (sin(angle) / ior) ** 2)
    return ci, (1 - fresnel(cos(angle), 1, ior)) ** 2


def cpu_checks():
    for degrees in (0, 30, 60, 80, 89):
        ci, energy = slab(degrees)
        assert isclose(1.5 * sqrt(max(0, 1 - ci * ci)), sin(degrees * pi / 180), abs_tol=1e-12)
        assert 0 < energy < 1
        assert isclose(fresnel(ci, 1.5, 1), fresnel(cos(degrees * pi / 180), 1, 1.5), abs_tol=1e-12)
    taker = read_path_trace_shader()
    assert "if (!atTrackGlassBoundary(frontFace, inMedium, geometricNormal, material.ior," in taker
    assert "misDistantSupported && !misInsideGlass" in taker
    assert "glass = luminaCrossGlass(position, geometricNormal, direction, material.ior, vertexTable)" in taker
    visibility = ((INCLUDE / "nee_at_visibility_media.glsl").read_text(encoding="utf-8") + (INCLUDE / "nee_at_visibility.glsl").read_text(encoding="utf-8"))
    assert "atGlassBefore" not in visibility and "gl_RayFlagsNoOpaqueEXT" not in visibility
    print("Glass slab energy, reciprocity and taker crossing contracts passed")


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end + 1]


def gpu_checks(ctx):
    query = ((INCLUDE / "rt_query_translucent.glsl").read_text(encoding="utf-8") + (INCLUDE / "rt_query.glsl").read_text(encoding="utf-8"))
    codes = tuple(range(19)) + (31,)
    encoded = tuple(codes[(i + i // 18) % len(codes)] for i in range(18 ** 3))
    packed = tuple(sum(encoded[i + lane] << (lane * 5) for lane in range(6))
                   for i in range(0, len(encoded), 6))
    expected = tuple(255 if code == 31 else code for code in encoded)
    decoder = ctx.compute_shader("""#version 430
layout(local_size_x = 64) in;
struct Cells { uint words[972]; };
struct LuminaGeometryInfo { Cells mediumCells; };
layout(std430, binding = 0) readonly buffer Input { LuminaGeometryInfo info; };
layout(std430, binding = 1) writeonly buffer Output { uint decoded[]; };
""" + query[query.index("const uint LUMINA_CELL_AIR"):query.index("struct LuminaGlassCrossing")] + """
void main() {
    uint index = gl_GlobalInvocationID.x;
    if (index >= 5832u) return;
    ivec3 cell = ivec3(index % 18u, index / 324u, (index / 18u) % 18u) - 1;
    decoded[index] = luminaMediumCell(info, cell);
}
""")
    source = ctx.buffer(struct.pack(f"{len(packed)}I", *packed))
    decoded = ctx.buffer(reserve=4 * len(expected))
    try:
        source.bind_to_storage_buffer(0)
        decoded.bind_to_storage_buffer(1)
        decoder.run(group_x=(len(expected) + 63) // 64)
        ctx.memory_barrier()
        assert struct.unpack(f"{len(expected)}I", decoded.read()) == expected
    finally:
        source.release()
        decoded.release()
        decoder.release()

    cells = query[query.index("const uint LUMINA_CELL_AIR"):query.index("uint luminaMediumCell(")]
    crossing = query[query.index("struct LuminaGlassCrossing"):query.index("float luminaGlassThickness(")]
    crossing += function(query, "float luminaGlassThickness(") + "\n" + function(query, "LuminaGlassCrossing luminaCrossGlass(")
    visibility = ((INCLUDE / "nee_at_visibility_media.glsl").read_text(encoding="utf-8") + (INCLUDE / "nee_at_visibility.glsl").read_text(encoding="utf-8"))
    connection = visibility[visibility.index("vec3 atMediumTransmission"):visibility.index("bool atCandidateBlocks(")]
    connection += function(visibility, "bool atCandidateBlocks(") + "\n"
    connection += visibility[visibility.index("const int AT_GLASS_CROSSINGS"):visibility.index("const int AT_GLASS_BOUNDARIES")]
    bsdf = (INCLUDE / "bsdf.glsl").read_text(encoding="utf-8")
    material = (INCLUDE / "material.glsl").read_text(encoding="utf-8")
    source = "#version 430\nlayout(local_size_x=22) in;\n" + (INCLUDE / "surface_guides.glsl").read_text(encoding="utf-8")
    source += (INCLUDE / "triangle_record.glsl").read_text(encoding="utf-8")
    source += function((INCLUDE / "lumina_atlas_hit.glsl").read_text(encoding="utf-8"), "void luminaHitOpacity(vec4 texel, float layerType")
    for signature, text in (("vec3 luminaSrgbToLinear(", material),
                            ("vec3 luminaTranslucentTransmittance(", bsdf),
                            ("vec3 luminaBeerLambert(", bsdf)):
        source += function(text, signature) + "\n"
    source += bsdf[bsdf.index("const float LUMINA_WATER_IOR"):bsdf.index("const vec3 LUMINA_WATER_ABSORPTION")]
    source += "const vec3 LUMINA_WATER_ABSORPTION = vec3(0.0);\n" + function(bsdf, "vec3 luminaWaterBeerLambert(") + "\n"
    source += r'''
#define LUMINA_PROFILE_BEGIN(name)
#define LUMINA_PROFILE_END(stage, name)
#define gl_RayFlagsSkipClosestHitShaderEXT 0u
#define gl_RayFlagsTerminateOnFirstHitEXT 1u
#define gl_RayQueryCandidateIntersectionTriangleEXT 1
#define gl_RayQueryCommittedIntersectionNoneEXT 0
const int sceneTlas = 0;
const float LUMINA_RAY_T_MIN = 0.0;
const vec4 traceParams = vec4(0, 0, 0, 1.5);
const ivec4 sceneData = ivec4(0);
const int luminaMaterialAtlas = 0;
struct LuminaTriangleRecordBuffer { uint ptr; LuminaTriangleRecord records[3]; };
uint uint64_t(LuminaTriangleRecordBuffer p) { return p.ptr; }
uint uint64_t(uint p) { return p; }
struct LuminaGeometryInfo {
    uint flags, primitiveRefBase; LuminaTriangleRecordBuffer fallbackRecords; uint mediumCells; int sectionX, sectionY, sectionZ;
};
LuminaGeometryInfo geometry[1];
const int SLAB = 0, SLAB2 = 1, SIDE = 2, WATER = 3, OTHER = 4, PANE = 5, PIPE = 6;
const int CLEAR = 7, BELOW = 8, ABOVE = 9, BENT_HOLE = 10, STRAIGHT_HOLE = 11, SIDE_VIS = 12, NO_GLASS = 13, WATER_VIS = 14;
const int DEEP_VIS = 15;
const int WATER_FACES = 16;
const uint AT_DISTANT = 7u;
float probeReach, probeY;
int mode, queries;
vec3 candidate;
float bentX, straightX;
uint luminaMediumCell(LuminaGeometryInfo info, ivec3 c) {
    if (mode == SIDE || mode == SIDE_VIS) return c.y == 2 && c.x == 3 ? 2u : 0u;
    if (mode == PIPE) return c.y == 2 && c.x >= 3 && c.x <= 10 ? 2u : 0u;
    if (c.y == 2) return 2u;
    if (mode == DEEP_VIS) return c.y >= 3 && c.y <= 5 ? 1u : 0u;
    if (c.y == 3) return mode == SLAB2 ? 2u : mode == WATER || mode == WATER_VIS ? 1u : mode == OTHER ? 255u : 0u;
    return 0u;
}
''' + cells + crossing.replace("0ul", "0u") + r'''
struct Query { vec3 o, d; float tmax, committedT; int cursor, committed; };
#define rayQueryEXT Query
bool primExists(int prim) {
    if (prim < 2) return mode != NO_GLASS;
    return mode == BELOW || mode == ABOVE || mode == BENT_HOLE || mode == STRAIGHT_HOLE;
}
float primT(Query q, int prim) {
    float y = prim == 0 ? 2.0 : prim == 1 ? 3.0 : mode == BELOW ? 1.5 : 5.0;
    return (y - q.o.y) / q.d.y;
}
void rayQueryInitializeEXT(out Query q, int scene, uint flags, uint mask, vec3 o, float lo, vec3 d, float hi) {
    queries++; q.o = o; q.d = d; q.tmax = hi; q.cursor = -1; q.committed = -1; q.committedT = hi;
}
bool rayQueryProceedEXT(inout Query q) {
    if (q.committed >= 0) return false;
    while (++q.cursor < 3) {
        if (!primExists(q.cursor)) continue;
        float t = primT(q, q.cursor);
        if (t > 1e-6 && t < q.tmax) { candidate = q.o + q.d * t; return true; }
    }
    return false;
}
float rayQueryGetIntersectionTEXT(Query q, bool committed) { return committed ? q.committedT : primT(q, q.cursor); }
int rayQueryGetIntersectionTypeEXT(Query q, bool committed) { return committed ? (q.committed < 0 ? 0 : 1) : 1; }
uint rayQueryGetIntersectionInstanceCustomIndexEXT(Query q, bool committed) { return 0u; }
uint rayQueryGetIntersectionGeometryIndexEXT(Query q, bool committed) { return 0u; }
uint rayQueryGetIntersectionPrimitiveIndexEXT(Query q, bool committed) { return uint(committed ? q.committed : q.cursor); }
vec2 rayQueryGetIntersectionBarycentricsEXT(Query q, bool committed) { return vec2(.25); }
void rayQueryConfirmIntersectionEXT(inout Query q) { q.committed = q.cursor; q.committedT = primT(q, q.cursor); }
float luminaCandidateAlpha(LuminaGeometryInfo g, vec2 uv) {
    float hole = mode == BENT_HOLE ? bentX : mode == STRAIGHT_HOLE ? straightX : -100.0;
    return abs(candidate.x - hole) < .2 ? 0.0 : 1.0;
}
vec4 luminaTextureTexel(LuminaGeometryInfo g, vec2 uv) { return vec4(1); }
vec4 luminaSampleMaterialLod(int atlas, vec2 uv, int layer, float lod) {
    return vec4(0, 0, 1, (mode == WATER_FACES ? 64.0 : 63.0) / 255.0);
}
vec3 luminaOffsetRayOrigin(vec3 p, vec3 n, vec3 d) { return p + d * 1e-4; }
bool atWaterExit(vec3 p, vec3 w, float reach, float ior, float below, vec3 d, out vec3 o, out float t, out vec3 tr) {
    queries++; probeReach = reach; probeY = p.y; t = 1.0 / w.y; o = p + w * t; tr = vec3(.5); return true;
}
''' + connection + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uint id = gl_LocalInvocationIndex; mode = id == 16u ? CLEAR : id == 17u ? WATER_VIS : id >= 20u ? WATER_FACES : id >= 18u ? OTHER : int(id); queries = 0; probeReach = -1.0; probeY = -1.0;
    geometry[0].flags = 0u; geometry[0].primitiveRefBase = 0u; geometry[0].mediumCells = 1u;
    geometry[0].sectionX = 0; geometry[0].sectionY = 0; geometry[0].sectionZ = 0;
    geometry[0].fallbackRecords.ptr = 1u;
    for (int i = 0; i < 3; ++i) geometry[0].fallbackRecords.records[i] = LuminaTriangleRecord(
        uvec4(0), uvec4(0, 0, i < 2 ? 1u : 0u, 0),
        uvec4(packSnorm2x16(vec2(0, i == 0 ? -1 : 1)), 0, 0, 0xffffffffu));
    float a = radians(60.0);
    vec3 d = vec3(sin(a), cos(a), 0);
    float ti = asin(sin(a) / 1.5);
    bentX = 4.0 * tan(a) + tan(ti);
    straightX = 5.0 * tan(a);
    vec3 position = vec3(2.0 * tan(a), 2.0, 0.5), n = vec3(0, -1, 0);
    if (mode == PANE || mode == PIPE) {
        d = normalize(vec3(1, mode == PIPE ? .35 : .5, 0));
        n = vec3(-1, 0, 0);
        position = mode == PANE ? vec3(5.4375, .5, .5) : vec3(3, 2.5, .5);
    }
    if (mode < CLEAR && id < 18u) {
        vec3 inside = normalize(refract(d, n, 1.0 / 1.5));
        LuminaGlassCrossing glass = luminaCrossGlass(position, n, inside, 1.5, 0u);
        results[id * 4u] = vec4(glass.distance, glass.transmission, float(glass.exitCell), dot(inside, -n));
        results[id * 4u + 1u] = vec4(glass.exitNormal, 0);
        results[id * 4u + 2u] = vec4(glass.direction, 0);
        results[id * 4u + 3u] = vec4(glass.position, 0);
    } else {
        vec3 tr; int rays; bool inGlass;
        vec3 light = d;
        bool visible = atVisibleThroughGlass(vec3(0), id >= 16u && id != 19u ? AT_DISTANT : 0u, light,
            id == 20u ? 2.5 / d.y : id == 18u || id == 19u ? 3.0 / d.y - 0.01 : 64.0, 64.0, tr, rays, inGlass);
        results[id * 4u] = vec4(tr, visible ? 1 : 0);
        results[id * 4u + 1u] = vec4(float(rays), float(queries), probeY, probeReach);
        results[id * 4u + 2u] = vec4(inGlass ? 1 : 0, 0, 0, 0);
    }
}
'''
    program = ctx.compute_shader(source)
    output = ctx.buffer(reserve=22 * 64)
    try:
        output.bind_to_storage_buffer(26)
        program.run()
        ctx.memory_barrier()
        rows = struct.unpack("352f", output.read())
        row = lambda mode: rows[mode * 16:(mode + 1) * 16]
        a = 60 * pi / 180
        ci, energy = slab(60)
        exit_t = 1 - fresnel(ci, 1.5, 1)
        for mode, blocks in ((0, 1), (1, 2)):
            r = row(mode)
            assert isclose(r[0], blocks / ci, rel_tol=1e-5) and isclose(r[1], exit_t, rel_tol=1e-5) and r[2] == 0, (mode, r)
            assert r[4:7] == (0, 1, 0), (mode, r)
            assert all(isclose(x, y, abs_tol=1e-5) for x, y in zip(r[8:11], (sin(a), cos(a), 0))), (mode, r)
            assert isclose(r[12], 2 * tan(a) + blocks * sqrt(1 - ci * ci) / ci, rel_tol=1e-5) and isclose(r[13], 2 + blocks), (mode, r)
        r = row(2)
        assert r[0] > 0 and r[8] * sin(a) + r[9] * cos(a) < .999, r
        r = row(3)
        water_ior = 1 + 2 * 21 / 127
        assert r[2] == 1 and isclose(r[8], sin(a) / water_ior, rel_tol=1e-5), r
        assert row(4)[0] == 0, row(4)
        r = row(5)
        assert isclose(r[0], .125 / r[3], rel_tol=1e-5) and r[4:7] == (1, 0, 0), r
        r = row(6)
        d = (1 / sqrt(1 + .35 ** 2), .35 / sqrt(1 + .35 ** 2))
        assert r[4:7] == (1, 0, 0) and isclose(r[12], 11, abs_tol=1e-4), r
        assert isclose(r[8], d[0], rel_tol=1e-5) and isclose(abs(r[9]), d[1], rel_tol=1e-5), r
        inside_x = cos(asin(d[1] / 1.5))
        assert isclose(r[0], 8 / inside_x, rel_tol=1e-5), r
        for mode, visible, rays, transmission in ((7, 1, 2, energy), (8, 0, 1, None), (9, 0, 2, None),
                                                  (10, 1, 2, energy), (11, 0, 2, None), (12, 0, 1, None),
                                                  (13, 1, 1, 1.0), (14, 1, 3, None), (15, 1, 3, None),
                                                  (16, 1, 2, energy), (17, 0, 1, None)):
            r = row(mode)
            assert r[3] == visible and r[4] == rays == r[5], (mode, r)
            if transmission is not None:
                assert all(isclose(x, transmission, rel_tol=2e-4) for x in r[:3]), (mode, r, transmission)
        r = row(18)
        entry = (1 - fresnel(cos(a), 1, 1.5)) / 1.5 ** 2
        assert r[3] == 1 and r[4] == 2 and r[5] == 1 and r[8] == 1, r
        assert all(isclose(x, entry, rel_tol=2e-4) for x in r[:3]), (r, entry)
        r = row(19)
        assert r[3] == 0 and r[8] == 0, r
        water_ior = 1 + 2 * 21 / 127
        entry = 1 - fresnel(cos(a), 1, water_ior)
        for mode, rays, transmission in ((20, 2, entry * (5 / (water_ior * 4 + 1)) ** 2), (21, 3, entry * entry)):
            r = row(mode)
            assert r[3] == 1 and r[4] == rays == r[5], (mode, r)
            assert all(isclose(x, transmission, rel_tol=2e-4) for x in r[:3]), (mode, r, transmission)
        water_y = sqrt(1 - (sin(a) / (1 + 2 * 21 / 127)) ** 2)
        for mode, top in ((14, 4), (15, 6)):
            r = row(mode)
            assert top - 1 <= r[6] < top and isclose(r[7], (top - r[6]) / water_y + .01, rel_tol=1e-4), (mode, r)
    finally:
        output.release()
        program.release()
    print("Production GLSL glass: cell walk (slabs, side exit, water, solids, pane, TIR pipe) and one-query visibility passed")
