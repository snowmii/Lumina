"""GPU comparison of production visibility control flow with deterministic query candidates.

This tests early termination and returned transmission, not a Vulkan BVH/driver.
"""
from pathlib import Path
import itertools
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl
SHADERS = ROOT / "src/main/resources/assets/lumina/shaders/include"


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end+1]


header = """#version 430
layout(local_size_x=1) in;
layout(binding=0) uniform sampler2D blockAtlas;
layout(binding=1) uniform sampler2D luminaPropertiesAtlas;
layout(binding=2) uniform sampler2DArray luminaMaterialAtlas;
layout(std430,binding=0) buffer Output { vec4 results[]; };
struct Query { int index; bool committed; bool first; };
#define rayQueryEXT Query
#define gl_RayFlagsSkipClosestHitShaderEXT 0
#define gl_RayFlagsTerminateOnFirstHitEXT 1
#define gl_RayQueryCandidateIntersectionTriangleEXT 1
#define gl_RayQueryCommittedIntersectionNoneEXT 0
const int sceneTlas=0;
const float LUMINA_RAY_T_MIN=.001;
const uint LUMINA_GEOM_FLAG_DIRECT = 4u;
struct LuminaTriangleRecord { uvec4 uv01; uvec4 uv2Meta; uvec4 frame; };
struct LuminaTriangleRecordBuffer { LuminaTriangleRecord records[6]; };
struct LuminaPrimitiveRefBuffer { uint values[6]; };
#define LuminaPlacementBuffer int
#define LuminaCanonicalMeshPointer int
#define LuminaAttributeBuffer int
struct LuminaTriangle { vec3 normal, tangent; float handedness; vec2 uv0, uv1, uv2; };
vec2 luminaRecordBarycentricUv(uvec4 uv01, uvec4 uv2Meta, vec2 bary) { return vec2(0.0); }
float luminaRecordLayer(uvec4 uv2Meta) { return 0.0; }
#define LUMINA_TRI_FLAG_TILED 1u
LuminaTriangle luminaDecodeTriangleRecord(LuminaTriangleRecord rec) { LuminaTriangle t; return t; }
vec2 luminaTileAtlasUv(vec2 uv, vec3 pos, vec3 norm, vec3 tan, float hand, vec2 uv0, vec2 uv1, vec2 uv2) { return uv; }
struct LuminaGeometryInfo {
 LuminaPrimitiveRefBuffer primitiveRefs;
 int placements, meshes;
 LuminaTriangleRecordBuffer fallbackRecords;
 int shading;
 uint primitiveRefBase;
 uint flags;
};
LuminaGeometryInfo geometry[1];
int calls=0;
int kind(int index) { uint n=gl_GlobalInvocationID.x; for(int i=0;i<index;i++)n/=6u;return int(n%6u); }
void rayQueryInitializeEXT(out Query q,int scene,int flags,uint mask,vec3 origin,float near,vec3 dir,float far) {
 q.index=-1;q.committed=false;q.first=(flags&1)!=0;
}
bool rayQueryProceedEXT(inout Query q) {
 calls++;
 while(++q.index<5) {
  if(kind(q.index)==5){q.committed=true;if(q.first)return false;continue;}
  return true;
 }
 return false;
}
int rayQueryGetIntersectionTypeEXT(Query q,bool committed) { return committed ? (q.committed?1:0) : 1; }
float rayQueryGetIntersectionTEXT(Query q,bool committed){return float(5-q.index);}
vec2 rayQueryGetIntersectionBarycentricsEXT(Query q,bool committed){return vec2(0);}
void rayQueryConfirmIntersectionEXT(inout Query q){q.committed=true;}
void rayQueryTerminateEXT(inout Query q){q.index=5;}
uvec2 luminaTriangleAttrIndex(Query q,bool committed){return uvec2(0,kind(q.index));}
uint rayQueryGetIntersectionInstanceCustomIndexEXT(Query q,bool committed){return 0u;}
uint rayQueryGetIntersectionGeometryIndexEXT(Query q,bool committed){return 0u;}
uint rayQueryGetIntersectionPrimitiveIndexEXT(Query q,bool committed){return uint(kind(q.index));}
void luminaFetchCandidateUv(LuminaGeometryInfo info,uint ref,vec2 bary,out vec2 uv,out float layer) {
 uv=vec2((float(ref)+.5)/6.,.5);layer=ref==1u?0.:ref==2u||ref==3u?1.:2.;
}
bool luminaEvaluateAlphaTest(LuminaGeometryInfo info,vec2 uv){return uv.x>1./6.;}
float luminaCandidateAlpha(LuminaGeometryInfo info,vec2 uv){return textureLod(blockAtlas,uv,0.).a;}
float luminaShadingValue(uvec2 attr,uint component){return 1.;}
vec3 luminaCandidateTint(LuminaGeometryInfo info,uint ref){return vec3(1.);}
void luminaFetchCandidateUv(int placements,int meshes,LuminaTriangleRecordBuffer records,uint ref,vec2 bary,vec3 position,out vec2 uv,out float layer) {
 luminaFetchCandidateUv(geometry[0],ref,bary,uv,layer);
}
float luminaGeometryAlpha(LuminaGeometryInfo info,uint ref,vec2 uv){return luminaCandidateAlpha(info,uv);}
vec3 luminaCandidateTint(int placements,int meshes,LuminaTriangleRecordBuffer records,int shading,uint ref){return vec3(1.);}
"""
bsdf = (SHADERS / "bsdf.glsl").read_text()
material = (SHADERS / "material.glsl").read_text()
opacity = (SHADERS / "lumina_atlas_hit.glsl").read_text(encoding="utf-8")
header += function(material, "vec3 luminaSrgbToLinear(")
header += function(bsdf, "vec3 luminaTranslucentTransmittance(")
header += function(opacity, "void luminaHitOpacity(vec4 texel, float layerType")
body = """
void main(){for(uint i=0u;i<6u;i++)geometry[0].primitiveRefs.values[i]=i;
geometry[0].primitiveRefBase=0u;
geometry[0].flags=0u;
vec3 transmission;bool visible=luminaTraceSunVisibility(vec3(0),vec3(0,1,0),100.,transmission);
results[gl_GlobalInvocationID.x*2u]=vec4(visible?transmission:vec3(0),float(visible));
results[gl_GlobalInvocationID.x*2u+1u]=vec4(calls,0,0,0);}
"""
ctx = moderngl.create_standalone_context(require=430)
texels = [(1.,1.,1.,0.),(1.,1.,1.,1.),(.5,.7,.9,.5),(.01,.02,.03,.8),(.15,.3,.08,1.),(1.,1.,1.,1.)]
atlas = ctx.texture((6,1),4,struct.pack("24f",*itertools.chain.from_iterable(texels)),dtype="f4")
atlas.filter=(moderngl.NEAREST,moderngl.NEAREST)
atlas.use(0)
props = [(0.,0.,1.,round((ior-1)/2*127)/255) for ior in (1.5,1.5,1.5,1.333,1.5,1.5)]
properties = ctx.texture((6,1),4,struct.pack("24f",*itertools.chain.from_iterable(props)),dtype="f4")
properties.filter=(moderngl.NEAREST,moderngl.NEAREST)
properties.use(1)
materials = ctx.texture_array((6,1,3),4,struct.pack("72f", *([0.]*48 + list(itertools.chain.from_iterable(props)))),dtype="f4")
materials.filter=(moderngl.NEAREST,moderngl.NEAREST)
materials.use(2)
count=6**5
buffer=ctx.buffer(reserve=count*32)
buffer.bind_to_storage_buffer(0)
outputs=[]
for source in ((Path(__file__).parent / "fixtures/rt_hit_reference.glsl").read_text(),(SHADERS / "rt_query.glsl").read_text()):
    program=ctx.compute_shader(header+function(source,"bool luminaTraceSunVisibility(")+body)
    program.run(group_x=count)
    ctx.memory_barrier()
    outputs.append(struct.unpack(f"{count*8}f",buffer.read()))
saved_calls=0
for i in range(count):
    old,new=(o[i*8:(i+1)*8] for o in outputs)
    assert old[:4]==new[:4], (i,old,new)
    assert new[4]<=old[4], (i,old,new)
    saved_calls+=old[4]-new[4]
assert saved_calls>0
print(f"Sun visibility: {count} candidate sequences preserve visible transmission; {int(saved_calls)} traversal calls avoided")
