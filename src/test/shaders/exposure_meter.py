"""Execute the production exposure meter against synthetic HDR scenes on the GPU."""
import math
import struct

from glsl import load, moderngl

ctx = moderngl.create_standalone_context(require=430)
shader = ctx.compute_shader(load("exposure_meter.comp"))
samples = ctx.buffer(reserve=64 * 36 * 4)
samples.bind_to_storage_buffer(5)


def meter(width, height, pixels, reflection_value=0.0):
    texture = ctx.texture((width, height), 4, struct.pack(f"{len(pixels)}e", *pixels), dtype="f2")
    texture.bind_to_image(4, read=True, write=False)
    reflection = ctx.texture((width, height), 4,
        struct.pack(f"{width*height*4}e", *([reflection_value]*3+[0.0])*(width*height)), dtype="f2")
    reflection.bind_to_image(3, read=True, write=False)
    shader.run(64, 36)
    ctx.memory_barrier()
    values = struct.unpack("2304f", samples.read())
    texture.release()
    reflection.release()
    assert all(math.isfinite(v) for v in values)
    return values


for width, height in ((1, 1), (17, 11), (256, 144)):
    for luminance in (0.0, 0.002, 0.02, 0.18, 2.0, 100.0):
        values = meter(width, height, [luminance, luminance, luminance, 1.0] * (width * height))
        expected = math.log2(max(luminance, 2**-24))
        assert max(abs(v - expected) for v in values) < 0.002, (width, height, luminance)

values = meter(1, 1, [1.0, 0.0, 0.0, 0.0])
assert abs(values[0] - math.log2(0.2126)) < 0.0001
values = meter(1, 1, [float("nan"), float("inf"), 1.0, 1.0])
assert max(abs(v + 24.0) for v in values) < 0.0001, (min(values), max(values))

pixels = [c for y in range(72) for x in range(128)
          for c in ([0.02, 0.02, 0.02, 1.0] if x < 64 else [2.0, 2.0, 2.0, 1.0])]
values = meter(128, 72, pixels)
assert sum(v < -1 for v in values) == len(values) // 2
assert sum(v > 0 for v in values) == len(values) // 2

# Linear per-tile average: 1 lit pixel out of 4 in every 2x2 tile -> 0.25 * 0.8 = 0.2
sparse = [c for y in range(72) for x in range(128)
          for c in ([0.8, 0.8, 0.8, 1.0] if (x % 2 == 0 and y % 2 == 0) else [0.0, 0.0, 0.0, 1.0])]
values = meter(128, 72, sparse)
assert max(abs(v - math.log2(0.2)) for v in values) < 0.002, (min(values), max(values))

print("Exposure meter GPU checks passed: HDR range, dimensions, RGB weights, invalid samples, spatial coverage, linear tile mean")
assert abs(meter(1, 1, [2.0, 2.0, 2.0, 1.0], reflection_value=2.0)[0] - 1.0) < 0.0001
