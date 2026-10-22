"""Exercise production hit/visibility lookups for mixed BLAS geometry groups on GL.

The query supplies a geometry-local primitive index; records share a section buffer.
This checks material selection, cutout visibility and missing transformed tangents,
not Vulkan traversal itself.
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
layout(std430,binding=0) buffer Output { vec4 results[4]; };
uniform uint recordBase, primitive;
uniform mat4 objectTransform;
""" + (INCLUDE / "triangle_record.glsl").read_text(encoding="utf-8") + """
struct LuminaTriangleRecordBuffer { LuminaTriangleRecord records[6]; };
struct LuminaGeometryInfo {
    LuminaTriangleRecordBuffer fallbackRecords;
    uint primitiveRefBase, flags;
};
LuminaGeometryInfo geometry[1];
// Stand in for a non-null Vulkan buffer reference, retaining real array indexing.
#define uint64_t(value) 1u
struct Query { bool visited, committed; };
#define rayQueryEXT Query
const int sceneTlas=0;
#define LUMINA_PROFILE_BEGIN(name)
#define LUMINA_PROFILE_END(stage, name)
#define gl_RayFlagsSkipClosestHitShaderEXT 0
#define gl_RayFlagsTerminateOnFirstHitEXT 1
#define gl_RayQueryCandidateIntersectionTriangleEXT 1
#define gl_RayQueryCommittedIntersectionNoneEXT 0
const float LUMINA_RAY_T_MIN=0.0;
void rayQueryInitializeEXT(out Query q,int scene,int flags,uint mask,vec3 origin,float near,vec3 dir,float far) {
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
mat4 rayQueryGetIntersectionObjectToWorldEXT(Query q,bool committed) { return objectTransform; }
mat4 rayQueryGetIntersectionWorldToObjectEXT(Query q,bool committed) { return inverse(objectTransform); }
float luminaCandidateAlpha(LuminaGeometryInfo info,vec2 uv) { return textureLod(blockAtlas,uv,0).a; }
"""
shader += function((INCLUDE / "lumina_atlas_hit.glsl").read_text(),
                   "void luminaHitOpacity(vec4 texel, float layerType")
shader += function(source, "LuminaTriangle luminaLoadTriangle(LuminaGeometryInfo")
shader += function(source, "bool luminaLoadCandidateRecord(")
shader += function((INCLUDE / "nee_at_visibility.glsl").read_text(), "bool atVisible(")
shader = shader.replace("0ul", "0u")
shader += """
void main() {
    geometry[0].primitiveRefBase=recordBase;
    geometry[0].flags=0u;
    for(uint i=0u;i<6u;i++) {
        vec2 uv=vec2((float(i)+0.5)/6.0,0.5);
        uint layer=i%3u; // solid, dielectric, cutout hole
        geometry[0].fallbackRecords.records[i]=LuminaTriangleRecord(
            uvec4(floatBitsToUint(uv),floatBitsToUint(uv)),
            uvec4(floatBitsToUint(uv),layer,floatBitsToUint(float(i))),
            uvec4(0u,32767u,0u,0xffffffffu));
    }
    LuminaTriangle hit=luminaLoadTriangle(geometry[0],primitive);
    LuminaTriangleRecord candidate;
    bool loaded=luminaLoadCandidateRecord(geometry[0],primitive,0u,candidate);
    vec2 uv=luminaRecordBarycentricUv(candidate.uv01,candidate.uv2Meta,vec2(0));
    results[0]=vec4(hit.uv0,float(hit.layer),hit.emissionLevel);
    results[1]=vec4(uv,luminaRecordLayer(candidate.uv2Meta),float(loaded));
    results[2]=vec4(float(atVisible(vec3(0),vec3(0,1,0),10.0)));
    LuminaTriangle tri=hit;
    LuminaGeometryInfo committedGeom=geometry[0];
    committedGeom.flags=8u;
    Query query;
""" + function(source, "if ((committedGeom.flags & 8u)") + """
    results[3]=vec4(tri.tangent,1.0);
}
"""

ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(shader)
texels = [v for i in range(6) for v in (1., 1., 1., 0. if i % 3 == 2 else 1.)]
atlas = ctx.texture((6, 1), 4, struct.pack("24f", *texels), dtype="f4")
atlas.filter = (moderngl.NEAREST, moderngl.NEAREST)
atlas.use(0)
output = ctx.buffer(reserve=64)
output.bind_to_storage_buffer(0)
program["objectTransform"].write(struct.pack("16f", 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1))
cases = 0
for base in (0, 1, 3):
    for primitive in range(6 - base):
        if "recordBase" in program:
            program["recordBase"].value = base
        program["primitive"].value = primitive
        program.run()
        ctx.memory_barrier()
        values = struct.unpack("16f", output.read())
        index = base + primitive
        expected = ((index + .5) / 6, .5, index % 3, index,
                    (index + .5) / 6, .5, index % 3, 1,
                    *([float(index % 3 == 2)] * 4))
        assert all(math.isclose(a, b, abs_tol=1e-6) for a, b in zip(values[:12], expected)), (base, primitive, values, expected)
        assert values[12:] == (0., 0., 0., 1.), ("Missing tangent must remain finite after rigid transform", values[12:])
        cases += 1
for transform in (
    (0, 0, -1, 0, 0, 1, 0, 0, 1, 0, 0, 0, 3, 4, 5, 1),
    (-2, 0, 0, 0, 0, 3, 0, 0, 0, 0, .5, 0, 0, 0, 0, 1),
):
    program["objectTransform"].write(struct.pack("16f", *transform))
    program.run()
    ctx.memory_barrier()
    assert struct.unpack("16f", output.read())[12:] == (0., 0., 0., 1.)
print(f"Geometry record offsets: {cases} GPU cases passed; missing tangents stay finite under identity, rotation and mirrored scale")
