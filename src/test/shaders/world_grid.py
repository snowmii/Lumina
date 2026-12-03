"""Exercise the production world-grid feedback, resolve and local sampling GLSL on the GPU.

GPU execution must be wrapped in run/scripts/profiling/with-gpu-lock.ps1.
"""
import struct

from glsl import function, load, moderngl

ATOMIC_FLOAT = "#extension GL_NV_shader_atomic_float : require"
bsdf = load("include/bsdf.glsl", includes=False)
grid = load("include/world_grid.glsl", includes=False)
PREFIX = "\n".join((
    "uniform ivec4 sceneData;",
    *(function(bsdf, s) for s in ("uint luminaPcgHash(", "uint luminaPcg32(", "float luminaNextFloat(")),
    grid,
))
HEADER, SLOTS, SPOT_WORDS = 16, 64, 7 + 64 * 3 + 64 * 2
CAPACITY = 64
LIGHT_A, LIGHT_B = (5, 1 << 18), (0x00030002, 7 | 1 << 17)


def kernel(ctx, body):
    return ctx.compute_shader("\n".join(("#version 430", ATOMIC_FLOAT, "layout(local_size_x = 64) in;", PREFIX, body)))


def pcg(v):
    state = (v * 747796405 + 2891336453) & 0xFFFFFFFF
    word = (((state >> ((state >> 28) + 4)) ^ state) * 277803737) & 0xFFFFFFFF
    return (word >> 22) ^ word


ctx = moderngl.create_standalone_context(require=430)
POINT = "WgPoint point = WgPoint(vec3(3.5, 2.0, 7.5), 3u, vec2(0.0), 0u);"
feedback = kernel(ctx, POINT.join(("void main() {\n", '''
    uint seed = luminaPcgHash(gl_GlobalInvocationID.x + 1u);
    bool a = (gl_GlobalInvocationID.x & 1u) == 0u;
    wgFeedback(point, a ? uvec2(%du, %du) : uvec2(%du, %du), a ? 3.0 : 1.0, seed);
}''' % (*LIGHT_A, *LIGHT_B))))
resolve = ctx.compute_shader(load("world_grid_resolve.comp", includes=False)
                             .replace("#extension GL_EXT_shader_atomic_float : require", ATOMIC_FLOAT)
                             .replace('#include "include/path_trace_interface.glsl"\n', "")
                             .replace('#include "include/bsdf.glsl"\n', "")
                             .replace('#include "include/world_grid.glsl"', PREFIX))
check = kernel(ctx, "layout(std430, binding = 26) buffer Results { vec4 results[]; };\n" + POINT.join(("void main() {\n", '''
    uint spot = wgSamplingSpot(point);
    if (spot == WG_NONE) { results[gl_GlobalInvocationID.x] = vec4(-1.0); return; }
    float pdf;
    uvec2 key = wgSampleLocal(spot, (float(gl_GlobalInvocationID.x) + 0.5) / 4096.0, pdf);
    results[gl_GlobalInvocationID.x] = vec4(key == uvec2(%du, %du) ? 1.0 : 0.0, pdf,
        wgLocalPdf(spot, uvec2(%du, %du)), wgLocalPdf(spot, uvec2(%du, %du)));
}''' % (*LIGHT_A, *LIGHT_A, *LIGHT_B))))
hash_probe = kernel(ctx, '''layout(std430, binding = 26) buffer Results { uint hashes[]; };
void main() { hashes[gl_GlobalInvocationID.x] = wgHash(uvec3(gl_GlobalInvocationID.x, 0xFFFFFFFDu, 0x80140003u)); }''')

words = [0] * (HEADER + CAPACITY * SPOT_WORDS + CAPACITY)
words[0:9] = [CAPACITY - 1, CAPACITY, 1, 4, HEADER + CAPACITY * SPOT_WORDS, 0, 0, 1, 1]
storage = ctx.buffer(struct.pack(f"{len(words)}I", *words))
changes = ctx.buffer(struct.pack("4I", 0, 0, 0, 0))
results = ctx.buffer(reserve=4096 * 16)
storage.bind_to_storage_buffer(23)
changes.bind_to_storage_buffer(24)
results.bind_to_storage_buffer(26)
for program in (feedback, resolve, check, hash_probe):
    if "sceneData" in program:
        program["sceneData"].value = (0, 0, 0, 0)

feedback.run(64)
ctx.memory_barrier()
header = struct.unpack("9I", storage.read(36))
assert header[5] == 5 and header[6] == 1, header
resolve.run(header[6])
ctx.memory_barrier()
check.run(64)
ctx.memory_barrier()
rows = [struct.unpack_from("4f", results.read(), i * 16) for i in range(4096)]
assert all(r[0] >= 0.0 for r in rows), "levels 0..4 should all hold a built list"
share_a, pdf_a, pdf_b = sum(r[0] for r in rows) / 4096, rows[0][2], rows[0][3]
assert abs(pdf_a + pdf_b - 1.0) < 1e-6, (pdf_a, pdf_b)
assert abs(share_a - pdf_a) < 1e-6, (share_a, pdf_a)
assert abs(pdf_a - 0.75) < 0.15, pdf_a
assert all(abs(r[1] - (pdf_a if r[0] else pdf_b)) < 1e-6 for r in rows)

hash_probe.run(1)
ctx.memory_barrier()
gpu_hashes = struct.unpack("64I", results.read(256))
assert all(gpu_hashes[x] == pcg(x ^ pcg(0xFFFFFFFD ^ pcg(0x80140003))) for x in range(64))
assert gpu_hashes[0] == 0x6D0C4D91 or print(hex(gpu_hashes[0])), "GridChangesTest pins the same value"

key = (0, 0, (0 & 0xFFFF) | 4 << 16 | 1 << 31)
slot = pcg(key[0] ^ pcg(key[1] ^ pcg(key[2]))) & 1
table = [0] * (4 + 2 * 4)
table[0] = 2
table[4 + slot * 4:8 + slot * 4] = [*key, 1]
changes.write(struct.pack(f"{len(table)}I", *table))
ctx.memory_barrier()
check.run(64)
ctx.memory_barrier()
assert all(struct.unpack_from("f", results.read(), i * 16)[0] == -1.0 for i in range(4096)), \
    "a changed section must hide every spot that was built before the change"
print("World grid GPU checks passed: feedback, resolve, local pdf vs sampling, change invalidation, hash")
