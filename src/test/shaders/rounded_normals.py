"""GPU regression: authored rounded normals stay independent of the view."""
from pathlib import Path
import math
import re
import struct
import moderngl

ROOT = Path(__file__).resolve().parents[3]
INCLUDE = ROOT / 'src/main/resources/assets/lumina/shaders/include'
ctx = moderngl.create_standalone_context(require=430)
count = 2048
source = '''#version 430
layout(local_size_x=64) in;
layout(std430, binding=0) buffer Results { vec4 result[]; };
''' + (INCLUDE / 'shading_normal.glsl').read_text() + '''
void main() {
    uint i = gl_GlobalInvocationID.x;
    float angle = float(i) / 2047.0 * 1.57079632679;
    vec3 mapped = vec3(-sin(angle), 0.0, cos(angle));
    vec3 geometric = vec3(0.0, 0.0, 1.0);
    vec3 outgoing = vec3(0.8, 0.0, 0.6);
    vec3 adapted = luminaAdaptShadingNormal(mapped, geometric, outgoing);
    float cosine = dot(adapted, outgoing);
    vec3 otherView = luminaAdaptShadingNormal(mapped, geometric, vec3(-0.8, 0.0, 0.6));
    result[i * 2u] = vec4(adapted, cosine);
    result[i * 2u + 1u] = vec4(otherView, 0.0);
}
'''
shader = ctx.compute_shader(source)
output = ctx.buffer(reserve=count * 32)
output.bind_to_storage_buffer(0)
shader.run(group_x=count // 64)
ctx.memory_barrier()
values = struct.unpack(f'{count * 8}f', output.read())
for i in range(count):
    nx, ny, nz, cosine, ox, oy, oz, _ = values[i*8:i*8+8]
    angle = i / (count - 1) * math.pi / 2
    mapped = (-math.sin(angle), 0.0, math.cos(angle))
    assert all(math.isfinite(v) for v in (nx, ny, nz, cosine))
    assert abs(nx*nx + ny*ny + nz*nz - 1.0) < 1e-5
    assert max(abs(a-b) for a, b in zip((nx, ny, nz), mapped)) < 1e-5
    assert (nx, ny, nz) == (ox, oy, oz), (i, 'view-dependent normal')
print('Rounded normals: 2048 GPU samples retain authored rounding across both view horizons')

# Exercise actual transport, not just the normal helper: visible proxy faces
# must retain diffuse lighting when authored rounding crosses the view horizon.
bsdf = (INCLUDE / 'bsdf.glsl').read_text()
bsdf = re.sub(r'#include "([^"]+)"', lambda m: (INCLUDE / m[1]).read_text(), bsdf)
bsdf = re.sub(r'set\s*=\s*\d+,\s*', '', bsdf)
transport = ctx.compute_shader('''#version 430
layout(local_size_x=64) in;
layout(std430, binding=0) buffer Results { vec4 result[]; };
''' + bsdf + '''
void main() {
    uint i = gl_GlobalInvocationID.x;
    float cosine = (float(i) - 1024.0) * 1.0e-7;
    vec3 outgoing = normalize(vec3(1.0, 0.0, cosine));
    vec3 normal = vec3(0.0, 0.0, 1.0);
    LuminaSurface material = LuminaSurface(vec3(0.8), vec3(0.04), 0.1, 1.0, 0.0, 1.5);
    uint seed = i;
    LuminaBsdfSample sampled = luminaSampleBsdf(material, normal, outgoing, seed);
    float evaluated = luminaEvaluateBsdf(material, normal, outgoing, normal).r;
    float pdf = luminaBsdfPdf(material, normal, outgoing, normal);
    LuminaBsdfVertex prepared = luminaPrepareBsdfVertex(material, normal, outgoing);
    float preparedPdf = luminaBsdfPdfPrepared(prepared, normal, outgoing, normal);
    float samplePdf = luminaBsdfPdf(material, normal, outgoing, sampled.direction);
    result[i * 2u] = vec4(evaluated, pdf, sampled.pdf, sampled.f.r);
    result[i * 2u + 1u] = vec4(preparedPdf, samplePdf, 0.0, 0.0);
}
''')
transport.run(group_x=count // 64)
ctx.memory_barrier()
results = struct.unpack(f'{count * 8}f', output.read())
for i in range(count):
    result = results[i*8:i*8+8]
    assert all(math.isfinite(v) and v >= 0.0 for v in result), (i, result)
    assert result[0] < 1.0, (i, 'grazing energy spike', result)
    assert abs(result[1] - result[4]) < 1e-5, (i, 'prepared PDF', result)
    assert abs(result[2] - result[5]) < 1e-5, (i, 'sample PDF', result)
    if i <= 1024:
        assert result[0] > 0.2 and result[2] > 0.0 and result[3] > 0.0, (i, 'black diffuse', result)
print('Rounded normals: diffuse transport survives the back horizon with consistent finite PDFs')

# The first reported image uses rounded bark. Sweep its characteristic curved
# normal profile and both camera sides under a fixed frontal light. Lambert
# illumination must depend on the authored normal/light, never the camera.
lambert = ctx.compute_shader('''#version 430
layout(local_size_x=64) in;
layout(std430, binding=0) buffer Results { vec4 result[]; };
''' + bsdf + '''
void main() {
    uint i = gl_GlobalInvocationID.x;
    float x = mix(-0.44, 0.44, float(i) / 2047.0);
    vec3 normal = vec3(x, 0.0, sqrt(1.0 - x*x));
    LuminaSurface material = LuminaSurface(vec3(0.8), vec3(0.0), 0.4, 1.0, 0.0, 1.5);
    vec3 light = vec3(0.0, 0.0, 1.0);
    vec3 view = normalize(vec3(1.0, 0.0, 0.05));
    float first = luminaEvaluateBsdf(material, normal, view, light).r * dot(normal, light);
    float second = luminaEvaluateBsdf(material, normal, vec3(-view.x, view.y, view.z), light).r * dot(normal, light);
    result[i] = vec4(first, second, normal.z * 0.8 / LUMINA_BSDF_PI, 0.0);
}
''')
lambert.run(group_x=count // 64)
ctx.memory_barrier()
results = struct.unpack(f'{count * 4}f', output.read(size=count * 16))
for i in range(count):
    first, second, expected, _ = results[i*4:i*4+4]
    assert min(first, second) > 0.2, (i, 'black bark', first, second)
    assert abs(first - expected) < 1e-6 and abs(second - expected) < 1e-6
print('Rounded bark profile: diffuse lighting stays curved and camera independent')
