"""Render production terrain G-buffer outputs with water/glass and IOR overrides."""
from pathlib import Path
import math
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"


def expand(source):
    return re.sub(r'#include ["<](?:lumina:|include/)?([^">]+)[">]',
                  lambda m: expand((SHADERS / "include" / m[1]).read_text(encoding="utf-8")), source)


source = expand((Path(__file__).parent / "test_raster_surface.frag").read_text(encoding="utf-8"))
source = source.replace("#version 450", "#version 450\n#define LUMINA_TRANSLUCENT_LAYER")
source = source.replace("layout(location = 0)", "uniform float packedIor, ripple;\nlayout(location = 0)", 1)
source = source.replace("material.tangentNormal = vec3(0.0, 0.0, 1.0);", "material.tangentNormal = normalize(vec3(ripple, 0, 1));")
source = source.replace("vec3(0.0, 0.0, -5.0)", "vec3((gl_FragCoord.xy - vec2(2)) * .1, -5)")
source = source.replace("vec2 uv = vec2(0.5, 0.5);", "vec2 uv = gl_FragCoord.xy / 4.;")
source = source.replace("material.ior = 1.5;", "material.ior = luminaDecodeMaterial(vec4(0),vec4(0),vec4(0,0,1,packedIor)).ior; material.transmissionWeight = 1.0;")
source = source.replace("vec4(0.8, 0.8, 0.8, 1.0)", "vec4(.02,.06,.1,.8)")
source = source.replace("viewPosition, uv, 0.0)", "viewPosition, vec3(0,0,1), uv, 0.0)")
ctx = moderngl.create_standalone_context(require=450)
program = ctx.program(vertex_shader="""#version 450
void main(){ vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2-1,0,1); }
""", fragment_shader=source)
program["LuminaMaterialSettings"].binding = 0
ubo = ctx.buffer(reserve=16)
ubo.bind_to_uniform_block(0)
textures = [ctx.texture((4,4),4,dtype="f4") for _ in range(8)]
framebuffer = ctx.framebuffer(textures)
framebuffer.use()
vao = ctx.vertex_array(program, [])
cases = 0
for water, base_ior in ((True,1.333),(False,1.5)):
    for emission_mapped in (0,128):
        packed = round((base_ior-1)/2*127)
        decoded = 1+2*packed/127
        program["packedIor"].value = (packed+emission_mapped)/255
        for override in (0.,1.,1.333,2.5):
            ubo.write(struct.pack("4f",0,override,0,0))
            vao.render(vertices=3)
            optical = struct.unpack("4f",framebuffer.read(viewport=(1,1,1,1),attachment=5,components=4,dtype="f4"))
            material = struct.unpack("4f",framebuffer.read(viewport=(1,1,1,1),attachment=4,components=4,dtype="f4"))
            assert optical[0] == (2 if water else 1), (water,override,optical)
            assert math.isclose(optical[2],decoded if water or override==0 else override,abs_tol=1e-6)
            if water:
                assert material == (1.,1.,1.,0.), material
            else:
                assert material[0] < .01 and material[3] == 1, material
            cases += 1
print(f"Water identity and IOR override: {cases} raster GPU cases passed")

for water, ior in ((True, 1.333), (False, 1.5)):
    program["packedIor"].value = round((ior - 1) / 2 * 127) / 255
    ubo.write(struct.pack("4f", 0, 0, 0, 0))
    normals = []
    for ripple in (-.3, 0., .3):
        program["ripple"].value = ripple
        vao.render(vertices=3)
        normal = struct.unpack("4f", framebuffer.read(viewport=(1,1,1,1), attachment=1, components=4, dtype="f4"))
        geometric = struct.unpack("4f", framebuffer.read(viewport=(1,1,1,1), attachment=6, components=4, dtype="f4"))
        normals.append(normal)
        assert geometric[:3] == (0., 0., 1.), geometric
        assert normal[3] == 0. and normal[2] > 0.
    if water:
        assert normals[0][0] < 0 < normals[2][0], normals
    else:
        assert normals[0] == normals[1] == normals[2], normals
print("Animated water normals move raster guides; glass and geometry remain stable")

# Ray-hit interfaces must use the same animated atlas, on both sides of the sheet.
ray_source = (SHADERS / "include/rt_query.glsl").read_text(encoding="utf-8")
hit_type = ray_source[ray_source.index("struct LuminaBounceHit {"):ray_source.index("LuminaBounceHit luminaEmptyBounceHit()")]
interface_start = ray_source.index("vec3 luminaDielectricInterfaceNormal(")
interface = ray_source[interface_start:ray_source.index("#endif", interface_start)]
bsdf = expand((SHADERS / "include/bsdf.glsl").read_text(encoding="utf-8")).replace("set = 0, ", "")
compute = ctx.compute_shader("""#version 430
layout(local_size_x=1) in;
layout(std430,binding=0) buffer Output { vec4 normals[]; };
""" + bsdf + hit_type + interface + """
void main() {
    LuminaBounceHit hit;
    hit.geometricNormal=vec3(0,0,1); hit.tangent=vec3(1,0,0);
    hit.tangentHandedness=1.; hit.uv=vec2(.5); hit.lod=0.;
    for(int water=0;water<2;water++) {
        hit.isWater=water==1;
        for(int back=0;back<2;back++) {
            vec3 direction=vec3(0,0,back==1?1:-1);
            vec3 n=luminaDielectricInterfaceNormal(hit,direction);
            normals[water*2+back]=vec4(n,dot(n,-direction));
        }
    }
}
""")
normal_atlas = ctx.texture_array((1,1,3), 4, dtype="f4")
normal_atlas.use(10)
normal_output = ctx.buffer(reserve=64)
normal_output.bind_to_storage_buffer(0)
frames = []
for normal_x in (.35, .65):
    normal_atlas.write(struct.pack("12f", normal_x, .5, 1, 1, *([0.] * 8)))
    compute.run()
    ctx.memory_barrier()
    frame = struct.unpack("16f", normal_output.read())
    assert frame[:4] == (0.,0.,1.,1.) and frame[4:8] == (0.,0.,-1.,1.), frame
    assert frame[11] > 0. and frame[15] > 0.
    for component in range(3):
        assert abs(frame[8+component] + frame[12+component]) < 1e-6
    frames.append(frame)
assert frames[0][8] < 0 < frames[1][8], frames
print("Animated PBR atlas changes water ray-hit normals on both faces; glass stays flat")
