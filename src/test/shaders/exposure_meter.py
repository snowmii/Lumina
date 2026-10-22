"""Execute the production exposure meter against synthetic HDR scenes on the GPU."""
from pathlib import Path
import math
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

ctx = moderngl.create_standalone_context(require=430)
source = (ROOT / "src/main/resources/assets/lumina/shaders/exposure_meter.comp").read_text(encoding="utf-8")
shader = ctx.compute_shader(source.replace("#version 460", "#version 430").replace("set = 0, ", ""))
samples = ctx.buffer(reserve=64 * 36 * 4)
samples.bind_to_storage_buffer(5)


def meter(width, height, pixels, reflection_value=0.0):
    texture = ctx.texture((width, height), 4, struct.pack(f"{len(pixels)}e", *pixels), dtype="f2")
    texture.bind_to_image(4, read=True, write=False)
    reflection = ctx.texture((width, height), 4,
        struct.pack(f"{width*height*4}e", *([reflection_value]*3+[0.0])*(width*height)), dtype="f2")
    reflection.bind_to_image(3, read=True, write=False)
    shader.run(8, 5)
    ctx.memory_barrier()
    values = struct.unpack("2304f", samples.read())
    texture.release()
    reflection.release()
    assert all(math.isfinite(v) for v in values)
    return values


for width, height in ((1, 1), (17, 11), (256, 144)):
    for luminance in (0.0, 0.002, 0.02, 0.18, 2.0, 100.0):
        values = meter(width, height, [luminance, luminance, luminance, 1.0] * (width * height))
        expected = math.log2(max(luminance, 2**-16))
        assert max(abs(v - expected) for v in values) < 0.002, (width, height, luminance)

# RGB luminance weights and alpha independence (RR alpha is not coverage).
values = meter(1, 1, [1.0, 0.0, 0.0, 0.0])
assert abs(values[0] - math.log2(0.2126)) < 0.0001
values = meter(1, 1, [float("nan"), float("inf"), 1.0, 1.0])
assert max(abs(v + 16.0) for v in values) < 0.0001, (min(values), max(values))

# Sample the whole image rather than a fixed center or camera light value.
pixels = [c for y in range(72) for x in range(128)
          for c in ([0.02, 0.02, 0.02, 1.0] if x < 64 else [2.0, 2.0, 2.0, 1.0])]
values = meter(128, 72, pixels)
assert sum(v < -1 for v in values) == 1152
assert sum(v > 0 for v in values) == 1152
print("Exposure meter GPU checks passed: HDR range, dimensions, RGB weights, invalid samples, spatial coverage")
# Reflection is already composited; the meter must not add its old separate layer twice.
assert abs(meter(1, 1, [2.0, 2.0, 2.0, 1.0], reflection_value=2.0)[0] - 1.0) < 0.0001
