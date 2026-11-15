"""Execute the production atmosphere evaluation on a standalone GL context.

Run: python -m pip install --target build/sky-test-python moderngl
     python src/test/shaders/atmosphere.py
"""
import math
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

shaders = ROOT / "src/main/resources/assets/lumina/shaders"
atmosphere = (shaders / "include/atmosphere.glsl").read_text(encoding="utf-8")
ctx = moderngl.create_standalone_context(require=430)
ctx.disable_direct(0x0BD0)
compute = ctx.compute_shader("#version 430\n" + atmosphere + """
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Result { vec4 result; };
uniform vec3 ray, sun;
uniform float solar, lunar, radius;
void main() {
    result = vec4(luminaEvaluateAtmosphere(ray, sun, solar, -sun, lunar, radius), 1);
}
""")
buffer = ctx.buffer(reserve=16)
buffer.bind_to_storage_buffer(0)


def evaluate(ray, sun=(0, 1, 0), solar=1, lunar=0, radius=0.00465):
    for name, value in dict(ray=ray, sun=sun, solar=solar, lunar=lunar, radius=radius).items():
        compute[name].value = value
    compute.run()
    result = struct.unpack("4f", buffer.read())[:3]
    assert all(math.isfinite(c) and c >= 0 for c in result), result
    return result


noon = evaluate((0, 1, 0))
assert min(noon) > 10, ("Sun disk must survive planet intersections behind the ray", noon)
assert max(evaluate((0, -1, 0), sun=(0, -1, 0))) < 0.1, "Planet must hide the sun below the observer"
blue = evaluate((0, 1, 0), sun=(math.sqrt(0.5), math.sqrt(0.5), 0), radius=0)
assert blue[2] > blue[0] > 0, ("Day sky must scatter blue light", blue)
assert max(evaluate((0, 1, 0), solar=0, lunar=0)) == 0
assert max(evaluate((0, 1, 0), sun=(0, -1, 0), solar=0, lunar=0.03)) > 0.1

direction = (0.1, 1, 0)
day = evaluate(direction, radius=0)
night = evaluate(direction, sun=(0, -1, 0), solar=0, lunar=1, radius=0)
for a, b, tint in zip(day, night, (0.75, 0.88, 1.15)):
    assert math.isclose(a * tint, b, rel_tol=1e-4), (day, night)

for elevation in (-6, -3, 0, 3, 45, 90):
    angle = math.radians(elevation)
    sun = (math.cos(angle), math.sin(angle), 0)
    for y in (-1, -0.01, 0, 0.01, 1):
        evaluate((1, y, 0), sun=sun)

print("Atmosphere GPU checks passed:", ctx.info["GL_RENDERER"])
print("Noon disk:", noon, "day sky:", blue)
