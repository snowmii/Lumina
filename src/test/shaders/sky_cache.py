"""Compare CPU sky tables against production GLSL, including lookup boundaries and disks.

Run gradlew test --tests '*CpuSkyCacheTest' first, then python src/test/shaders/sky_cache.py.
"""
import math
import re
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
atmosphere = (SHADERS / "include/atmosphere.glsl").read_text()
skylight = (SHADERS / "include/skylight.glsl").read_text().replace('#include "include/atmosphere.glsl"', atmosphere)
cache = (SHADERS / "include/sky_cache.glsl").read_text().replace("set = 0, ", "")
SKY_CACHE_BINDING = int(re.search(r"binding = (\d+), std430\) readonly buffer LuminaSkyCache", cache).group(1))
ctx = moderngl.create_standalone_context(require=430)
shader = ctx.compute_shader("#version 430\n" + skylight + cache + """
layout(local_size_x = 64) in;
layout(std430, binding = 0) buffer Results { vec4 results[]; };
layout(std430, binding = 1) readonly buffer Directions { vec4 directions[]; };
uniform vec3 sun;
uniform float radius;
void main() {
    uint index = gl_GlobalInvocationID.x;
    if (index >= directions.length()) return;
    vec3 direction = directions[index].xyz;
    results[index * 2] = vec4(luminaEvaluateAtmosphere(direction, sun, 1, -sun, 0.03, radius), 1);
    vec3 disks = luminaAtmosphereDisks(direction, sun, 1, -sun, 0.03, radius);
    results[index * 2 + 1] = vec4(luminaCachedSkyRadiance(direction, sun, vec3(0.5)) + disks, 1);
}
""")

def direction(elevation, azimuth):
    e, a = math.radians(elevation), math.radians(azimuth)
    return (math.cos(a) * math.cos(e), math.sin(e), math.sin(a) * math.cos(e))


worst = 0
for solar_elevation in (-90, -6, -3, 0, 3, 45, 90):
    table = (ROOT / f"build/reports/sky-cache/{solar_elevation}.bin").read_bytes()
    gpu_cache = ctx.buffer(table)
    gpu_cache.bind_to_storage_buffer(SKY_CACHE_BINDING)
    for solar_azimuth in (0, 67, 179.999):
        sun = direction(solar_elevation, solar_azimuth)
        rays = [direction(e, a + solar_azimuth)
                for e in (-90, -45, -0.001, 0, 0.001, 0.1, 1, 5, 15, 45, 89.999, 90)
                for a in (-180, -179.999, -90, -1, 0, 0.1, 1, 23, 90, 179.999, 180)]
        rays += [direction(math.degrees(math.asin(2 * (i + 0.5) / 512 - 1)), i * 137.507764)
                 for i in range(512)]
        rays += [sun, tuple(-v for v in sun)]
        directions = ctx.buffer(b"".join(struct.pack("4f", *ray, 0) for ray in rays))
        directions.bind_to_storage_buffer(1)
        output = ctx.buffer(reserve=len(rays) * 32)
        output.bind_to_storage_buffer(0)
        shader["sun"].value = sun
        for radius in (0, 0.00465, 0.0349066):
            shader["radius"].value = radius
            shader.run(group_x=(len(rays) + 63) // 64)
            values = struct.unpack(f"{len(rays) * 8}f", output.read())
            for i, ray in enumerate(rays):
                direct, cached = values[i*8:i*8+3], values[i*8+4:i*8+7]
                assert all(math.isfinite(c) and c >= 0 for c in cached), cached
                # The CPU integrates in double precision; GLSL loses sub-meter precision at planet scale.
                error = max(abs(a-b) for a, b in zip(direct, cached)) / max(0.001, max(direct))
                worst = max(worst, error)
                # Sparse twilight integration has shadow boundaries between samples. Use an
                # absolute HDR floor as well as relative tolerance for nearly black values.
                absolute_error = max(abs(a-b) for a, b in zip(direct, cached))
                assert absolute_error < 0.00015 + 0.02 * max(direct), (
                    solar_elevation, solar_azimuth, radius, ray, direct, cached, error)
        output.release()
        directions.release()
    gpu_cache.release()

print(f"CPU sky cache / production GLSL checks passed on {ctx.info['GL_RENDERER']}; worst normalized error {worst:.3%}")

if "--benchmark" in sys.argv:
    import statistics

    count = 1024 * 1024
    source = "#version 430\n" + skylight + cache + """
layout(local_size_x = 64) in;
layout(std430, binding = 0) buffer Results { vec4 results[]; };
void main() {
    uint index = gl_GlobalInvocationID.x;
    float elevation = (float(index & 1023u) + 0.5) / 1024.0;
    float azimuth = float(index >> 10u) * (2.0 * LUMINA_PI / 1024.0);
    vec3 ray = vec3(cos(azimuth) * sqrt(1.0 - elevation * elevation), elevation,
        sin(azimuth) * sqrt(1.0 - elevation * elevation));
    vec3 sun = normalize(vec3(1, 1, 0));
    results[index] = vec4(EVALUATE, 1);
}
"""
    output = ctx.buffer(reserve=count * 16)
    output.bind_to_storage_buffer(0)
    table = ctx.buffer((ROOT / "build/reports/sky-cache/45.bin").read_bytes())
    table.bind_to_storage_buffer(SKY_CACHE_BINDING)
    for name, expression in (
        ("direct atmosphere", "luminaEvaluateAtmosphere(ray, sun, 1, -sun, 0.03, 0)"),
        ("CPU cache lookup", "luminaCachedSkyRadiance(ray, sun, vec3(0.5))"),
    ):
        benchmark = ctx.compute_shader(source.replace("EVALUATE", expression))
        times = []
        for iteration in range(16):
            with ctx.query(time=True) as query:
                benchmark.run(group_x=count // 64)
            if iteration >= 4:
                times.append(query.elapsed / 1e6)
        print(f"{name}, {count:,} sky misses: median {statistics.median(times):.3f} ms (isolated GL workload)")
