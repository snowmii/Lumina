"""Execute the production atmosphere scattering on a standalone GL context.

Run: python -m pip install --target build/sky-test-python moderngl
     python src/test/shaders/atmosphere.py
"""
import math
import struct

from glsl import load, moderngl

ctx = moderngl.create_standalone_context(require=430)
compute = ctx.compute_shader("#version 430\n#define SKY_CACHE_WRITE\n" + load("include/light/atmosphere.glsl") + """
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Result { vec4 result; };
uniform vec3 ray, sun;
uniform float solar, lunar;
void main() {
    result = vec4(atmosphereScattering(normalize(ray), sun, solar, -sun, lunar), 1);
}
""")
buffer = ctx.buffer(reserve=16)
buffer.bind_to_storage_buffer(0)


def evaluate(ray, sun=(0, 1, 0), solar=1, lunar=0):
    for name, value in dict(ray=ray, sun=sun, solar=solar, lunar=lunar).items():
        compute[name].value = value
    compute.run()
    result = struct.unpack("4f", buffer.read())[:3]
    assert all(math.isfinite(c) and c >= 0 for c in result), result
    return result


blue = evaluate((0, 1, 0), sun=(math.sqrt(0.5), math.sqrt(0.5), 0))
assert blue[2] > blue[0] > 0, ("Day sky must scatter blue light", blue)
assert max(evaluate((0, 1, 0), solar=0, lunar=0)) == 0
assert max(evaluate((0, 1, 0), sun=(0, -1, 0), solar=0, lunar=0.03)) > 0

for elevation in (-6, -3, 0, 3, 45, 90):
    angle = math.radians(elevation)
    sun = (math.cos(angle), math.sin(angle), 0)
    for y in (-1, -0.01, 0, 0.01, 1):
        evaluate((1, y, 0), sun=sun)

print("Atmosphere GPU checks passed:", ctx.info["GL_RENDERER"])
print("Day sky:", blue)
