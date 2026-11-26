"""Exercise production hit/visibility lookups for mixed BLAS geometry groups on GL.

The query supplies a geometry-local primitive index. The fixture offsets the
section buffer to emulate each geometry's device address.
"""
from pathlib import Path
import math
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

INCLUDE = ROOT / "src/main/resources/assets/lumina/shaders/include"


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end + 1]


source = (INCLUDE / "rt_query.glsl").read_text(encoding="utf-8")
shader = """#version 430
layout(local_size_x=1) in;
layout(binding=0) uniform sampler2D blockAtlas;
layout(std430,binding=0) buffer Output { vec4 results[7]; };
uniform uint recordBase, primitive, quadCount;
""" + (INCLUDE / "triangle_record.glsl").read_text(encoding="utf-8") + """
layout(std430,binding=1) readonly buffer Input { LuminaTriangleRecord sourceRecords[6]; };
struct LuminaTriangleRecordBuffer { LuminaTriangleRecord records[6]; };
struct LuminaGeometryInfo {
    LuminaTriangleRecordBuffer fallbackRecords;
    uint quadCount, flags;
};
LuminaGeometryInfo geometry[1];
#define uint64_t(value) 1u
struct Query { bool visited, committed; };
#define rayQueryEXT Query
const int sceneTlas=0;
#define LUMINA_PROFILE_BEGIN(name)
#define LUMINA_PROFILE_END(stage, name)
#define gl_RayFlagsSkipClosestHitShaderEXT 0u
#define gl_RayFlagsTerminateOnFirstHitEXT 1u
#define gl_RayFlagsCullBackFacingTrianglesEXT 2u
#define gl_RayQueryCandidateIntersectionTriangleEXT 1
#define gl_RayQueryCommittedIntersectionNoneEXT 0
const float LUMINA_RAY_T_MIN=0.0;
void rayQueryInitializeEXT(out Query q,int scene,uint flags,uint mask,vec3 origin,float near,vec3 dir,float far) {
    q.visited=false; q.committed=false;
}
bool rayQueryProceedEXT(inout Query q) { if(q.visited)return false; q.visited=true; return true; }
int rayQueryGetIntersectionTypeEXT(Query q,bool committed) { return committed ? int(q.committed) : 1; }
uint rayQueryGetIntersectionInstanceCustomIndexEXT(Query q,bool committed) { return 0u; }
uint rayQueryGetIntersectionGeometryIndexEXT(Query q,bool committed) { return 0u; }
uint rayQueryGetIntersectionPrimitiveIndexEXT(Query q,bool committed) { return primitive; }
vec2 rayQueryGetIntersectionBarycentricsEXT(Query q,bool committed) { return vec2(0); }
float rayQueryGetIntersectionTEXT(Query q,bool committed) { return 1.0; }
void rayQueryConfirmIntersectionEXT(inout Query q) { q.committed=true; }
vec4 luminaTextureTexel(LuminaGeometryInfo info,vec2 uv) { return textureLod(blockAtlas,uv,0); }
"""
atlas_hit = (INCLUDE / "lumina_atlas_hit.glsl").read_text(encoding="utf-8")
shader += function(atlas_hit, "bool luminaCutoutCovered(")
shader += function(atlas_hit, "void luminaHitOpacity(vec4 texel, float layerType")
shader += function(source, "LuminaTriangleRecord luminaLoadTriangleRecord(")
shader += function(source, "LuminaTriangle luminaLoadTriangle(LuminaGeometryInfo")
visibility = (INCLUDE / "nee_at_visibility.glsl").read_text(encoding="utf-8")
shader += function(visibility, "bool atCandidateBlocks(")
shader += function(visibility, "vec3 atTransmittance(")
shader = shader.replace("0ul", "0u")
shader += """
void main() {
    geometry[0].quadCount=quadCount;
    geometry[0].flags=0u;
    for(uint i=0u;i+recordBase<6u;i++) geometry[0].fallbackRecords.records[i]=sourceRecords[recordBase+i];
    LuminaTriangle hit=luminaLoadTriangle(geometry[0],primitive);
    uvec4 uvFlags=luminaLoadTriangleRecord(geometry[0],primitive).uvFlags;
    vec2 uv=luminaRecordBarycentricUv(uvFlags,vec2(0));
    results[0]=vec4(hit.uv0,float(hit.layer),hit.emissionLevel);
    results[1]=vec4(uv,float(luminaRecordLayer(uvFlags)),hit.handedness);
    results[2]=vec4(atTransmittance(vec3(0),vec3(0,1,0),10.0),0.0);
    results[3]=vec4(hit.normal,0.0);
    results[4]=hit.rainReach;
    results[5]=vec4(hit.uv1,hit.uv2);
    results[6]=vec4(float(hit.secondTri),luminaQuadRainReach(hit,vec2(0)),0.0,0.0);
}
"""

ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(shader)
texels = [v for i in range(6) for v in (1., 1., 1., 0. if i % 3 == 2 else 1.)]
atlas = ctx.texture((6, 1), 4, struct.pack("24f", *texels), dtype="f4")
atlas.filter = (moderngl.NEAREST, moderngl.NEAREST)
atlas.use(0)
output = ctx.buffer(reserve=7 * struct.calcsize("4f"))
output.bind_to_storage_buffer(0)
normals = ((1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1))
oct_normals = (0x7FFF, 0x8001, 0x7FFF0000, 0x80010000, 0, 0x7FFF7FFF)
uv_scale = 1 << 15
uv_codes = [round((i + .5) / 6 * uv_scale) for i in range(6)]
rain = (3, 7, 11, 15)
rain_flags = sum(value << (16 + 4 * corner) for corner, value in enumerate(rain))
records = bytearray()
du = uv_scale // 64
for i, u in enumerate(uv_codes):
    v0 = (uv_scale // 2) << 16
    v1 = (uv_scale * 3 // 4) << 16
    uv0, uv1, uv2 = u | v0, (u + du) | v0, (u + du) | v1
    emission = struct.unpack("<I", struct.pack("<f", -i - .5))[0]
    records.extend(struct.pack("<8I", uv0, uv1, uv2, rain_flags | i % 3, oct_normals[i], 0, 0xFFFFFFFF, emission))
record_buffer = ctx.buffer(records)
record_buffer.bind_to_storage_buffer(1)
cases = 0
for base, quads in ((0, 0), (1, 0), (3, 0), (0, 2), (1, 1), (3, 3)):
    for primitive in range(6 - base + quads):
        program["recordBase"].value = base
        program["quadCount"].value = quads
        program["primitive"].value = primitive
        program.run()
        ctx.memory_barrier()
        values = struct.unpack("28f", output.read())
        paired = primitive < 2 * quads
        second = paired and primitive % 2 == 1
        index = base + (primitive // 2 if paired else primitive - quads)
        u = uv_codes[index] / uv_scale
        right = u + du / uv_scale
        coords = (right, .75, u, .75, u, .5) if second else (u, .5, right, .5, right, .75)
        expected = (*coords[:2], index % 3, -index - .5,
                    *coords[:2], index % 3, 1,
                    *([float(index % 3 == 2)] * 3), 0,
                    *normals[index], 0, *(value / 15 for value in rain),
                    *coords[2:], float(second), rain[2 if second else 0] / 15, 0, 0)
        assert all(math.isclose(a, b, abs_tol=1e-6) for a, b in zip(values, expected)), (base, quads, primitive, values, expected)
        cases += 1
print(f"Geometry record offsets: {cases} GPU cases passed")
