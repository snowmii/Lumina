"""Execute the production primary dielectric split on GL, including water medium state."""
from pathlib import Path
import math
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"


def include(path):
    source = path.read_text()
    return re.sub(r'#include "([^"]+)"', lambda m: include(path.parent / m[1]), source)


taker = (SHADERS / "taker_gi_hw.comp").read_text()
types = taker[taker.index("struct PrimarySurface"):taker.index("struct MirrorGuide")]
generation = taker[taker.index("float primaryDielectricWeight("):taker.index("vec3 evaluateHitEmission(")]
bsdf = include(SHADERS / "include/bsdf.glsl").replace("set = 0, ", "")
header = """#version 430
layout(local_size_x = 1) in;
layout(std430, binding=0) buffer Result { vec4 result[]; };
uniform float ior, transmission, cosine;
uniform bool water;
vec3 luminaOffsetRayOrigin(vec3 p, vec3 n, vec3 d) { return p + n * sign(dot(n,d)) * .001; }
"""
body = """
void main() {
    PrimarySurface s;
    s.surfacePos = vec3(0);
    s.shadingNormal = s.geometricNormal = vec3(0,0,1);
    s.outgoingDirection = vec3(sqrt(1-cosine*cosine),0,cosine);
    s.albedo = vec3(.02,.06,.1); // Deliberately dark texture: water must ignore it.
    s.isDielectric = true;
    s.material.ior = ior;
    s.material.transmissionWeight = transmission;
    s.opticalTexel = vec4(water ? 2 : 1, transmission, ior, .8);
    for (int lobe=0;lobe<2;lobe++) {
        uint seed = 713u;
        PathState p;
        bool transmit;
        bool valid = generatePrimaryRay(s,lobe==1,transmit,seed,p);
        result[lobe*4] = vec4(valid ? p.throughput : vec3(0),float(valid));
        result[lobe*4+1] = vec4(valid ? p.direction : vec3(0),float(transmit));
        result[lobe*4+2] = vec4(p.mediumColor,float(p.inMedium));
        result[lobe*4+3] = vec4(float(p.mediumIsWater),p.mediumIor,0,0);
    }
}
"""
ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(header + bsdf + types + generation + body)
buffer = ctx.buffer(reserve=8 * 16)
buffer.bind_to_storage_buffer(0)
cases = 0
# Hollow glass no longer exists in the taker; only solid dielectric transport is exercised.
for water in (False, True):
    for hollow in (False,):
        for ior in ((1.333,) if water else (1.0, 1.333, 1.5, 2.5)):
            for transmission in (0., .25, 1.):
                for cosine in (.02, .25, .7, 1.):
                    for key, value in locals().copy().items():
                        if key in ("water", "ior", "transmission", "cosine"):
                            program[key].value = value
                    program.run()
                    ctx.memory_barrier()
                    a = struct.unpack("32f", buffer.read())
                    ct = math.sqrt(1 - (1-cosine*cosine)/(ior*ior))
                    r = .5 * (((cosine-ior*ct)/(cosine+ior*ct))**2 + ((ct-ior*cosine)/(ct+ior*cosine))**2)
                    if hollow:
                        r = 2*r/(1+r)
                    expected = r + transmission*(1-r)
                    tint = 1 if water or not hollow else 1 + (.02-1)*math.sqrt(.8)
                    expected = r + transmission*(1-r)*tint
                    assert math.isclose(a[0]+a[16], expected, abs_tol=2e-5), (water,hollow,ior,transmission,cosine,a,expected)
                    if transmission == 0:
                        assert a[3] == 0 and a[19] == 1, "Zero transmission belongs only to the reflection pass"
                    else:
                        assert a[6] < 0 and a[22] > 0, "Transmission and reflection need opposite hemispheres"
                        if water and not hollow:
                            assert a[8:12] == (1.,1.,1.,1.) and a[12] == 1., "Water must retain neutral medium color"
                        if not water:
                            assert a[12] == 0., "Low glass IOR must not change material identity"
                    cases += 1
print(f"Primary dielectric transport: {cases} GPU cases passed")

# Deterministic refraction must stay identical across frame seeds.
for cosine in (.1, .5, 1.):
    program['cosine'].value = cosine
    program['ior'].value = 1.5
    program['transmission'].value = 1.
    program['water'].value = False
    program.run()
    ctx.memory_barrier()
    first = buffer.read()
    program.run()
    ctx.memory_barrier()
    assert buffer.read() == first

# Execute the production boundary advance: exit attenuation and TIR, without consuming a lighting bounce.
boundary = taker[taker.index('bool advanceThroughDielectricBoundary('):taker.index('bool sampleSurfaceScattering(')]
boundary_header = """
struct LuminaBounceHit { vec3 geometricNormal; float ior; float transmissionWeight; bool isWater; vec4 texel; vec3 tint; vec3 position; };
vec3 luminaDielectricInterfaceNormal(LuminaBounceHit h, vec3 d) { return dot(d,h.geometricNormal)<0 ? h.geometricNormal : -h.geometricNormal; }
"""
boundary_body = """
void main() {
    LuminaBounceHit h;
    h.geometricNormal=vec3(0,0,1); h.ior=ior; h.transmissionWeight=transmission;
    h.isWater=water; h.texel=vec4(1); h.tint=vec3(1); h.position=vec3(0);
    PathState p;
    p.direction=vec3(sqrt(1-cosine*cosine),0,cosine); p.origin=vec3(0);
    p.throughput=vec3(1); p.pathLength=0; p.inMedium=true; p.mediumIsWater=water;
    p.mediumIor=ior; p.mediumColor=vec3(1); p.sunEstimated=false;
    uint seed=713u;
    bool valid=advanceThroughDielectricBoundary(h,1,true,p,seed);
    result[0]=vec4(p.throughput,float(valid));
    result[1]=vec4(p.direction,float(p.inMedium));
    result[2]=vec4(float(p.pathLength),p.mediumIor,0,0);
}
"""
boundary_program = ctx.compute_shader(header + bsdf + types + boundary_header + boundary + boundary_body)
for cosine, tir in ((1.,False),(.9,False),(.2,True)):
    for key,value in dict(cosine=cosine,ior=1.5,transmission=1.,water=False).items():
        if key in boundary_program: boundary_program[key].value=value
    boundary_program.run()
    ctx.memory_barrier()
    rows=struct.unpack('32f',buffer.read())
    assert rows[3]==1 and rows[8]==0
    assert (rows[6]<0)==tir and bool(rows[7])==tir
    if tir: assert rows[0]==1
    elif cosine==1.: assert math.isclose(rows[0],.96,abs_tol=1e-5)
print('Transmission boundary GPU cases passed: exit Fresnel, TIR, and one-bounce receiver budget')
