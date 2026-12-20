"""Execute the production 2-pass scalar exposure meter against synthetic HDR scenes on the GPU."""
import math
import struct

from glsl import load, moderngl

ctx = moderngl.create_standalone_context(require=430)
source = load("exposure_meter.comp")
pass0 = ctx.compute_shader(source.replace("layout(constant_id = 0) const int PASS = 0;", "const int PASS = 0;"))
pass1 = ctx.compute_shader(source.replace("layout(constant_id = 0) const int PASS = 0;", "const int PASS = 1;"))

histogram = ctx.buffer(data=bytes(256 * 8))
histogram.bind_to_storage_buffer(1)
result = ctx.buffer(reserve=4)
result.bind_to_storage_buffer(2)


def meter(width, height, pixels):
    texture = ctx.texture((width, height), 4, struct.pack(f"{len(pixels)}e", *pixels), dtype="f2")
    texture.bind_to_image(0, read=True, write=False)
    pass0.run(64, 36)
    ctx.memory_barrier()
    pass1.run(1, 1)
    ctx.memory_barrier()
    value = struct.unpack("f", result.read())[0]
    texture.release()
    return value


for width, height in ((1, 1), (17, 11), (256, 144)):
    for luminance in (0.0, 0.002, 0.02, 0.18, 2.0, 100.0):
        val = meter(width, height, [luminance, luminance, luminance, 1.0] * (width * height))
        expected = math.log2(max(luminance, 2**-24))
        assert math.isfinite(val) and abs(val - expected) < 0.002, (width, height, luminance, val, expected)

val = meter(1, 1, [1.0, 0.0, 0.0, 0.0])
assert abs(val - math.log2(0.2126)) < 0.001, val

nan_val = meter(1, 1, [float("nan"), float("inf"), 1.0, 1.0])
assert math.isnan(nan_val), nan_val

split = [c for y in range(72) for x in range(128)
         for c in ([0.02, 0.02, 0.02, 1.0] if x < 64 else [2.0, 2.0, 2.0, 1.0])]
split_val = meter(128, 72, split)
expected_mid = 0.5 * (math.log2(0.02) + math.log2(2.0))
assert abs(split_val - expected_mid) < 0.02, (split_val, expected_mid)

centered = [c for y in range(72) for x in range(128)
            for c in ([5.0, 5.0, 5.0, 1.0] if y < 24 else [0.02, 0.02, 0.02, 1.0])]
centered_val = meter(128, 72, centered)
assert centered_val < math.log2(0.02) + 0.5 * (math.log2(5.0) - math.log2(0.02)), centered_val

outliers = [c for y in range(72) for x in range(128)
            for c in ([10000.0, 10000.0, 10000.0, 1.0] if (x < 16 and y < 8)
                      else ([0.0, 0.0, 0.0, 1.0] if (x >= 112 and y < 8)
                            else [0.02, 0.02, 0.02, 1.0]))]
outlier_val = meter(128, 72, outliers)
assert abs(outlier_val - math.log2(0.02)) < 0.002, (outlier_val, math.log2(0.02))

sparse = [c for y in range(72) for x in range(128)
          for c in ([0.8, 0.8, 0.8, 1.0] if (x % 2 == 0 and y % 2 == 0) else [0.0, 0.0, 0.0, 1.0])]
sparse_val = meter(128, 72, sparse)
assert abs(sparse_val - math.log2(0.2)) < 0.002, (sparse_val, math.log2(0.2))

print("Exposure meter 2-pass scalar GPU checks passed")
