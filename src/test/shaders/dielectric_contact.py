"""Exercise the production contact resolver with analytic opaque-plane intersections on GL.

This validates the probe interval and restored path distance, not Vulkan traversal.
"""
from pathlib import Path
import math
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'build/sky-test-python'))
import moderngl

source = (ROOT / 'src/main/resources/assets/lumina/shaders/include/rt_query.glsl').read_text(encoding="utf-8")
helper = source[source.index('bool luminaResolveDielectricContact('):source.index('// Minecraft glass is a full block')]
shader = '''#version 430
layout(local_size_x=1) in;
layout(std430,binding=0) buffer Results { vec4 result; };
const float LUMINA_RAY_ORIGIN_MAX=0.001;
uniform float gap;
uniform bool blocker, translucent;
struct LuminaBounceHit { vec3 position; float distance; bool translucentLayer; };
bool luminaRayQueryNearestMaterial(vec3 origin, vec3 direction, float range, float width, float spread,
    bool skipDielectrics, out LuminaBounceHit hit) {
    if (!skipDielectrics) return false; // The probe must reject the glass plane itself.
    float t=(1.0+gap-origin.z)/direction.z;
    if (!blocker || t<0.0 || t>range) return false;
    hit.position=origin+direction*t;
    hit.distance=t;
    hit.translucentLayer=false;
    return true;
}
''' + helper + '''
void main() {
    LuminaBounceHit hit;
    hit.position=vec3(0,0,1); hit.distance=1; hit.translucentLayer=translucent;
    bool contact=luminaResolveDielectricContact(vec3(0,0,1),0.01,0.001,hit);
    result=vec4(float(contact),hit.distance,hit.position.z,float(hit.translucentLayer));
}
'''
ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(shader)
output = ctx.buffer(reserve=16)
output.bind_to_storage_buffer(0)
cases = 0
for gap in (0., -0.0005, 0.0005, 0.01, -0.01):
    for blocker in (False, True):
        for translucent in (False, True):
            for name, value in dict(gap=gap, blocker=blocker, translucent=translucent).items():
                program[name].value = value
            program.run()
            ctx.memory_barrier()
            contact, distance, z, glass = struct.unpack('4f', output.read())
            expected = blocker and translucent and abs(gap) <= 0.002
            assert bool(contact) == expected
            assert bool(glass) == (translucent and not expected)
            assert math.isclose(distance, 1.+gap if expected else 1., abs_tol=1e-6)
            assert math.isclose(z, distance, abs_tol=1e-6)
            cases += 1
print(f'Dielectric contact resolver: {cases} GPU cases passed')
