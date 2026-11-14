"""GPU regression for opaque/emissive primary output and steep authored normals."""
from pathlib import Path
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
try:
    import moderngl
except ImportError:
    sys.path.insert(0, str(ROOT / "build/sky-test-python"))
    import moderngl
SHADERS = ROOT / 'src/main/resources/assets/lumina/shaders/include'


def expand(name):
    return re.sub(r'#include <lumina:([^>]+)>', lambda m: expand(m[1]),
                  (SHADERS / name).read_text(encoding='utf-8'))


ctx = moderngl.create_standalone_context(require=430)
fragment = '''#version 430
layout(location=0) out vec4 luminaNormal;
layout(location=1) out vec4 luminaPosition;
layout(location=2) out vec4 luminaSpecularAlbedo;
layout(location=3) out vec4 luminaPrimaryMaterial;
layout(location=4) out vec4 luminaPrimaryOptical;
layout(location=5) out vec4 luminaGeometricNormal;
uniform float emission;
uniform int sidewall;
''' + expand('material.glsl') + expand('terrain_surface.glsl') + '''
void main() {
    vec2 uv = gl_FragCoord.xy / 4.0;
    LuminaMaterial material = luminaDefaultMaterial();
    if (sidewall != 0) material.tangentNormal = vec3(1.0, 0.0, 0.0);
    if (sidewall == 2) material.tangentNormal = vec3(-0.8, 0.0, 0.6);
    luminaWriteTerrainSurface(vec4(1.0), vec4(1.0), material,
        vec3(uv.x - 2.0, uv.y - 0.5, -1.0),
        vec3(0.0, 0.0, 1.0), uv, emission, 0.5);
}
'''
program = ctx.program(vertex_shader='''#version 430
void main() {
    vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
''', fragment_shader=fragment)
outputs = [ctx.texture((4, 4), 1, dtype='f2') if i == 2 else ctx.texture((4, 4), 4, dtype='f4') for i in range(7)]
fbo = ctx.framebuffer(outputs)
fbo.use()
vao = ctx.vertex_array(program, [])
for wall in (0, 1):
    for emission in (0.0, 0.75, 1.0):
        program['sidewall'].value = wall
        program['emission'].value = emission
        fbo.clear(7.0, 7.0, 7.0, 7.0)
        vao.render(vertices=3)
        emitted = struct.unpack('16e', outputs[2].read())
        normals = struct.unpack('64f', outputs[0].read())
        for pixel in range(16):
            assert emitted[pixel] == emission, (wall, emission, emitted)
            expected = (1.0, 0.0, 0.0) if wall else (0.0, 0.0, 1.0)
            assert all(abs(a - b) < 1e-5 for a, b in zip(normals[pixel * 4:pixel * 4 + 3], expected)), normals
print('Primary surface: 6 GPU cases preserve FP16 emission and steep authored normals')

program['sidewall'].value = 2
vao.render(vertices=3)
normals = struct.unpack('64f', outputs[0].read())
emitted = struct.unpack('16e', outputs[2].read())
for pixel in range(16):
    assert max(abs(a-b) for a, b in zip(normals[pixel*4:pixel*4+3], (-0.8, 0.0, 0.6))) < 1e-5
    assert emitted[pixel] == 1.0
print('Back-facing authored rounding preserves primary emission')

filtering_source = (SHADERS / 'material_sampling.glsl').read_text()
filtering_source = filtering_source[:filtering_source.rfind('\nvoid luminaSampleMaterialLayers(')] + '\n#endif\n'
filtering = ctx.compute_shader('''#version 430
layout(local_size_x=1) in;
const vec4 LuminaRelief = vec4(0);
layout(binding=0) uniform sampler2DArray materials;
layout(std430,binding=0) buffer Results { vec4 result[]; };
''' + filtering_source + '''
void main() {
    uint i = gl_GlobalInvocationID.x;
    vec2 du = i == 0u ? vec2(0) : vec2(0.0, 0.25);
    vec4 a, b;
    luminaSampleMaterialLayers(materials, vec2(0.5), vec2(0.5), false, a, b, du, vec2(0));
    result[i] = (a + b) / 2.0;
}
''')
constant = ctx.texture_array((2, 2, 3), 4, bytes((50,100,150,200)) * 12)
constant.use(0)
finite = ctx.buffer(reserve=32)
finite.bind_to_storage_buffer(0)
filtering.run(group_x=2)
ctx.memory_barrier()
for i, value in enumerate(struct.unpack('8f', finite.read())):
    assert abs(value - (50,100,150,200)[i % 4] / 255.0) < 1e-5, (i, value)
print('Material reconstruction: zero and single-axis footprints preserve finite material samples')

thin_program = ctx.program(vertex_shader='''#version 430
void main() {
    vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
''', fragment_shader='''#version 430
layout(location=0) out vec4 luminaNormal;
layout(location=1) out vec4 luminaPosition;
layout(location=2) out vec4 luminaSpecularAlbedo;
layout(location=3) out vec4 luminaPrimaryMaterial;
layout(location=4) out vec4 luminaPrimaryOptical;
layout(location=5) out vec4 luminaGeometricNormal;
uniform float thin;
''' + expand('material.glsl') + expand('terrain_surface.glsl') + '''
void main() {
    LuminaMaterial material = luminaDefaultMaterial();
    material.transmissionWeight = 0.5;
    luminaWriteTerrainSurface(vec4(1.0), vec4(1.0), material, vec3(0.0, 0.0, -1.0),
        vec3(0.0, 0.0, 1.0), vec2(0.5), 0.5, 0.5, thin);
}
''')
thin_vao = ctx.vertex_array(thin_program, [])
for thin in (0.0, 1.0):
    thin_program['thin'].value = thin
    fbo.clear(7.0, 7.0, 7.0, 7.0)
    thin_vao.render(vertices=3)
    optical = struct.unpack('64f', outputs[4].read())
    for pixel in range(16):
        assert optical[pixel * 4] == (-0.5 if thin else 0.0), (thin, optical)
        assert abs(optical[pixel * 4 + 1] - 0.04) < 1e-6, optical
print('Thin-sheet SSS: optical x = -subsurface only for thin quads, solid layer included')

atlas = ctx.texture_array((8, 8, 3), 4)
atlas_data = bytearray(8 * 8 * 3 * 4)
lookup_start = 8 * 8 * 2 * 4
atlas_data[lookup_start:lookup_start + 4] = bytes((4, 4, 2, 167))
cell = 1 + 2 * 4 + 2
atlas_data[lookup_start + cell * 4:lookup_start + (cell + 1) * 4] = struct.pack('>HH', 32768 - 8, 32768 - 8)
atlas_data[:4] = bytes((40, 80, 120, 160))
atlas.write(atlas_data)
atlas.use(0)
atlas_check = ctx.compute_shader('''#version 430
layout(local_size_x = 1) in;
layout(binding = 0) uniform sampler2DArray atlas;
layout(std430, binding = 0) buffer Results { vec4 values[]; };
''' + expand('material_atlas_uv.glsl') + '''
void main() {
    vec2 authored = vec2(8.5 / 16.0);
    LuminaMaterialUv remapped = luminaRemapMaterialUv(atlas, authored);
    values[0] = vec4(remapped.uv, remapped.scale);
    values[1] = luminaSampleMaterialLod(atlas, authored, 0, 0.0);
    values[2] = luminaSampleMaterialLod(atlas, vec2(0.25), 1, 0.0);
}
''')
atlas_values = ctx.buffer(reserve=48)
atlas_values.bind_to_storage_buffer(0)
atlas_check.run()
ctx.memory_barrier()
values = struct.unpack('12f', atlas_values.read())
assert values[:4] == (0.0625, 0.0625, 2.0, 2.0), values
assert all(abs(got - expected / 255.0) < 1e-6
           for got, expected in zip(values[4:], (40, 80, 120, 160, 255, 255, 10, 0))), values
print('Compact material atlas preserves signed texel offsets, derivative scale and default materials')
