"""Execute production volume transport against analytic homogeneous media.

Run under scripts/profiling/with-gpu-lock.ps1, like the other GPU shader checks.
Geometry/light connections are deterministic test fixtures; integration, phase,
sampling weights and medium extinction are production GLSL.
"""
import math
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl
from nee_at_glass import function

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
atmosphere = (SHADERS / "include/atmosphere.glsl").read_text(encoding="utf-8")
bsdf = (SHADERS / "include/bsdf.glsl").read_text(encoding="utf-8")
water_coefficients = bsdf[bsdf.index("const float LUMINA_WATER_IOR"):bsdf.index("vec3 luminaBeerLambert")]
tyndall = (SHADERS / "include/tyndall.glsl").read_text(encoding="utf-8")
fallback = function((SHADERS / "path_trace.comp").read_text(encoding="utf-8"), "vec3 luminaVolumeCelestial(")
sampling = function(bsdf, "void luminaOrthonormalBasis(") + "\n" + function(bsdf, "float luminaLuminance(") + "\n"
nee_at = ((SHADERS / "include/nee_at_media.glsl").read_text(encoding="utf-8") + (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8"))
water_direction = nee_at[nee_at.index("bool atWaterDirection"):nee_at.index("bool atTraceDistantConnection")]
ctx = moderngl.create_standalone_context(require=430)
prefix = r"""
layout(local_size_x = 64) in;
layout(std430, binding = 0) buffer Results { vec4 values[]; };
uniform float density, distanceLimit, litStart, litEnd, pathReach;
vec4 traceParams;
uniform float originY;
uniform bool water, blocked, split;
ivec4 samplingInfo;
vec4 celestialParams, sunDirection, skyColor;
float luminaNextFloat(inout uint seed) {
    seed = seed * 747796405u + 2891336453u;
    uint word = ((seed >> ((seed >> 28u) + 4u)) ^ seed) * 277803737u;
    return float(((word >> 22u) ^ word) >> 8u) * (1.0 / 16777216.0);
}
bool luminaFinite(vec3 x) { return !any(isnan(x)) && !any(isinf(x)); }
vec3 luminaCachedCelestialTransmittance(bool moon) { return vec3(1); }
bool atTraceDistantConnection(vec3 p, vec3 internal, float reach, float remaining, float waterIor, uint light,
    inout vec3 externalDirection, out vec3 transmission, out float boundary, out int rays, out bool inGlass) {
    transmission = vec3(1); boundary = 0.0; rays = 1; inGlass = false;
    return !blocked && p.y - originY >= litStart && p.y - originY < litEnd;
}

"""
main = r"""
void main() {
    uint index = gl_GlobalInvocationID.x;
    uint seed = index + 1u;
    traceParams = vec4(pathReach, 0, 0, 0);
    samplingInfo.z = int((floatBitsToUint(density) & 0xffffff00u) | 32u);
    celestialParams = vec4(1,0,.005,0);
    skyColor = vec4(0,0,0,.005);
    sunDirection = vec4(0,1,0,1);
    LuminaVolumeReservoir volume;
    volume.weight = 0.0;
    vec3 origin = vec3(0, originY, 0);
    vec3 direction = vec3(0, 1, 0);
    float first = split ? distanceLimit * .4 : distanceLimit;
    luminaConsiderVolumeSegment(volume, origin, direction, first, distanceLimit, water, vec3(1), seed);
    if (split)
        luminaConsiderVolumeSegment(volume, origin + direction * first, direction, distanceLimit - first,
            distanceLimit - first, water, luminaMediumTransmittance(first, distanceLimit, water), seed);
    vec3 scattering = volume.weight > 0.0
        ? volume.color * volume.weight * luminaVolumeCelestial(volume, seed) : vec3(0);
    values[index] = vec4(scattering, luminaMediumTransmittance(distanceLimit, distanceLimit, water).b);
}
"""
program = ctx.compute_shader("#version 430\n" + atmosphere + water_coefficients + prefix + water_direction
                             + sampling + tyndall + fallback + main)
COUNT = 65536
buffer = ctx.buffer(reserve=COUNT * 16)
buffer.bind_to_storage_buffer(0)


def evaluate(density, distance, water=False, blocked=False, lit_start=0, lit_end=1e6, origin_y=0, split=False, path_reach=0):
    for name, value in dict(density=density, distanceLimit=distance, water=water, originY=origin_y, pathReach=path_reach,
                            split=split, blocked=blocked,
                            litStart=lit_start, litEnd=lit_end).items():
        if name in program:
            program[name].value = value
    program.run(group_x=COUNT // 64)
    values = struct.unpack(f"{COUNT * 4}f", buffer.read())
    assert all(math.isfinite(v) and v >= 0 for v in values)
    return tuple(sum(values[c::4]) / COUNT for c in range(4))


def phase(g):
    return (1 + g) / (4 * math.pi * (1 - g) ** 2)


AIR_PHASE = .75 * phase(.68) + .25 / (4 * math.pi)


def tau(density, t):
    return density * t


for origin_y in (0, 256):
    for density, distance in ((0, 10), (1e-6, .01), (2e-5, 100), (.02, 50), (.1, 50), (.1, .01), (.05, 150)):
        actual = evaluate(density, distance, origin_y=origin_y)
        expected = -math.expm1(-tau(density, distance)) * AIR_PHASE
        assert math.isclose(actual[0], expected, rel_tol=2e-3, abs_tol=1e-8), (origin_y, density, distance, actual, expected)
        assert math.isclose(actual[3], math.exp(-tau(density, distance)), rel_tol=3e-4), (origin_y, actual)

assert evaluate(.1, 1000)[0] <= -math.expm1(-tau(.1, 1000)) * AIR_PHASE * 1.001

water_jacobian = 1 / 1.33 ** 2
for distance in (.01, 1, 10, 50):
    for split in (False, True):
        actual = evaluate(.02, distance, water=True, split=split)
        for channel, absorption in enumerate((.035, .005, .001)):
            extinction = .005 + absorption
            expected = .005 / extinction * -math.expm1(-extinction * distance) * phase(.85) * water_jacobian
            assert math.isclose(actual[channel], expected, rel_tol=.005), (split, actual, expected)

blue_transmission = math.exp(-(.001 + .005) * 30)
water_actual = evaluate(.02, 30, water=True)
assert water_actual[3] > .8
assert math.isclose(water_actual[3], blue_transmission, rel_tol=3e-4)
assert water_actual == evaluate(.1, 30, water=True)
assert evaluate(.02, 20, blocked=True)[:3] == (0, 0, 0)

sigma = .02
near = evaluate(sigma, 60, lit_start=2, lit_end=12)[0]
far = evaluate(sigma, 60, lit_start=32, lit_end=42)[0]
for actual, start in ((near, 2), (far, 32)):
    expected = (math.exp(-tau(sigma, start)) - math.exp(-tau(sigma, start + 10))) * AIR_PHASE
    assert math.isclose(actual, expected, rel_tol=.02), (actual, expected)
assert near > far
assert math.isclose(near, evaluate(sigma, 60, lit_start=2, lit_end=12, split=True)[0], rel_tol=.02)
near_short = evaluate(sigma, 15, lit_start=2, lit_end=12)[0]
assert math.isclose(near, near_short, rel_tol=.02), (near, near_short)

HAZE_RANGE = 32
for split in (False, True):
    bounded = evaluate(.05, 100, split=split, path_reach=100)
    assert math.isclose(bounded[0], -math.expm1(-tau(.05, HAZE_RANGE)) * AIR_PHASE, rel_tol=2e-3), (split, bounded)
    assert math.isclose(bounded[3], math.exp(-tau(.05, HAZE_RANGE)), rel_tol=3e-4), (split, bounded)
assert evaluate(sigma, 60, lit_start=32, lit_end=42, path_reach=60)[0] == 0
assert math.isclose(near, evaluate(sigma, 60, lit_start=2, lit_end=12, path_reach=60)[0], rel_tol=.02)
assert evaluate(.02, 100, water=True, path_reach=100)[3] < math.exp(-(.001 + .005) * 99)

transport = ctx.compute_shader("#version 430\n" + atmosphere + water_coefficients + prefix + sampling + tyndall + r"""
void main() {
    uint i = gl_GlobalInvocationID.x;
    uint seed = i + 1u;
    vec3 forward = normalize(vec3(1, 2, -1));
    float pdf;
    float mu = dot(forward, luminaSampleTyndallPhase(forward, water, seed, pdf));
    float uniformMu = 2.0 * (float(i) + 0.5) / 65536.0 - 1.0;
    float flight = luminaTyndallFreeFlight(.08, seed);
    values[i] = vec4(4.0 * LUMINA_PI * luminaTyndallPhase(uniformMu, water), mu,
        luminaTyndallPhase(mu, water) / pdf, flight >= 10.0 ? 1.0 : 0.0);
}
""")
for water, expected_mu in ((False, .75 * .68), (True, .85)):
    transport["water"].value = water
    transport.run(group_x=COUNT // 64)
    values = struct.unpack(f"{COUNT * 4}f", buffer.read())
    for channel, expected, tolerance in ((0, 1, 1e-4), (1, expected_mu, .008),
                                          (2, 1, 2e-5), (3, math.exp(-.8), .008)):
        actual = sum(values[channel::4]) / COUNT
        assert math.isclose(actual, expected, abs_tol=tolerance), (water, channel, actual, expected)

depth = ctx.compute_shader("#version 430\n" + atmosphere + r"""
layout(local_size_x=1) in;
layout(std430, binding=0) buffer Result { vec4 value; };
void main() {
    value = vec4(luminaOpticalDepthToSun(vec3(0,LUMINA_PLANET_RADIUS+100,0), vec3(0,1,0)),1);
}
""")
depth.run()
actual = struct.unpack("4f", buffer.read(size=16))
for channel, (rayleigh, ozone) in enumerate(zip((5.802e-6, 13.558e-6, 33.100e-6), (.650e-6, 1.881e-6, .085e-6))):
    ozone_column = 0
    for a, b in zip((0, .0625, .25, .5625), (.0625, .25, .5625, 1)):
        ds = 99900 * (b - a)
        h = 100 + 99900 * (a + b) / 2
        ozone_column += max(0, 1 - abs(h - 25000) / 15000) * ds
    expected = rayleigh * 8000 * math.exp(-100 / 8000) + 4.440e-6 * 1200 * math.exp(-100 / 1200) + ozone * ozone_column
    assert math.isclose(actual[channel], expected, rel_tol=3e-4), (actual, expected)

print("Production Tyndall reservoir, phase, free flight, extinction, visibility and atmospheric checks passed:", ctx.info["GL_RENDERER"])
