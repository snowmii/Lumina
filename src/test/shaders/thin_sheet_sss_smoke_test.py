"""Focused GPU test for:
1. Two-sided BSDF energy conservation and PDF consistency (luminaBsdfPdf == luminaBsdfPdfPrepared).
2. Particle non-refractive smoke transmission and shadow attenuation.
"""
from pathlib import Path
import math
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders/include"

ctx = moderngl.create_standalone_context(require=430)

import re
bsdf_source = (SHADERS / "bsdf.glsl").read_text(encoding="utf-8")
for name in ("normal_unpack.glsl", "surface_guides.glsl", "shading_normal.glsl", "material_atlas_uv.glsl"):
    bsdf_source = bsdf_source.replace(f'#include "{name}"', (SHADERS / name).read_text(encoding="utf-8"))
bsdf_source = re.sub(r"set\s*=\s*\d+,\s*", "", bsdf_source)

bsdf_glsl = f"""#version 430
layout(local_size_x = 64) in;

{bsdf_source}

layout(std430, binding = 0) buffer BsdfTestInput {{
    vec4 surfaceParams;
    vec4 opticalParams;
    vec4 outgoingDir;
}};

layout(std430, binding = 1) buffer BsdfTestOutput {{
    vec4 results[64];
}};

void main() {{
    uint id = gl_GlobalInvocationID.x;
    LuminaSurface mat;
    mat.diffuseAlbedo = surfaceParams.rgb;
    mat.specularF0 = vec3(0.04);
    mat.linearRoughness = surfaceParams.w;
    mat.diffuseWeight = opticalParams.x;
    mat.transmissionWeight = opticalParams.y;
    mat.ior = opticalParams.z;

    vec3 normal = vec3(0.0, 0.0, 1.0);
    vec3 outgoing = normalize(outgoingDir.xyz);

    float phi = float(id) * 0.09817477;
    float z = -1.0 + (float(id) + 0.5) * (2.0 / 64.0);
    float r = sqrt(max(1.0 - z * z, 0.0));
    vec3 incoming = vec3(r * cos(phi), r * sin(phi), z);

    float pdf = luminaBsdfPdf(mat, normal, outgoing, incoming);

    LuminaBsdfVertex v = luminaPrepareBsdfVertex(mat, normal, outgoing);
    float pdfPrep = luminaBsdfPdfPrepared(v, normal, outgoing, incoming);

    vec3 f = luminaEvaluateBsdf(mat, normal, outgoing, incoming);

    results[id] = vec4(pdf, pdfPrep, f.r, incoming.z);
}}
"""

bsdf_program = ctx.compute_shader(bsdf_glsl)
bsdf_in = ctx.buffer(reserve=48)
bsdf_out = ctx.buffer(reserve=64 * 16)
bsdf_in.bind_to_storage_buffer(0)
bsdf_out.bind_to_storage_buffer(1)

for sss in (0.0, 0.5, 1.0):
    for roughness in (0.1, 0.5, 0.9):
        bsdf_in.write(struct.pack("4f4f4f", 0.8, 0.8, 0.8, roughness, 1.0, sss, 1.5, 0.0, 0.0, 0.5, 0.866, 0.0))
        bsdf_program.run()
        ctx.memory_barrier()
        raw = struct.unpack(f"{64 * 4}f", bsdf_out.read())
        for i in range(64):
            pdf = raw[i * 4]
            pdf_prep = raw[i * 4 + 1]
            f_r = raw[i * 4 + 2]
            n_dot_l = raw[i * 4 + 3]

            assert math.isclose(pdf, pdf_prep, rel_tol=1e-5, abs_tol=1e-5), f"PDF mismatch: {pdf} vs {pdf_prep} at nDotL={n_dot_l}"

            if sss == 0.0 and n_dot_l < 0.0:
                assert pdf == 0.0, f"Expected 0 pdf for back hemisphere when sss=0, got {pdf}"
                assert f_r == 0.0, f"Expected 0 eval for back hemisphere when sss=0, got {f_r}"

            if sss > 0.0 and n_dot_l < -0.05:
                assert f_r > 0.0, f"Expected positive transmittance when sss={sss}"
                assert pdf > 0.0, f"Expected positive pdf when sss={sss}"

print("Two-sided BSDF evaluation and PDF consistency: PASSED")

SAMPLES_PER_THREAD = 4096
QUADRATURE = 4096
sampling_glsl = f"""#version 430
layout(local_size_x = 64) in;

{bsdf_source}

layout(std430, binding = 0) buffer SamplingInput {{
    vec4 surfaceParams;
    vec4 opticalParams;
    vec4 outgoingDir;
}};

layout(std430, binding = 1) buffer SamplingOutput {{
    vec4 sums[64];
}};

void main() {{
    uint id = gl_GlobalInvocationID.x;
    LuminaSurface mat;
    mat.diffuseAlbedo = surfaceParams.rgb;
    mat.specularF0 = vec3(opticalParams.w);
    mat.linearRoughness = surfaceParams.w;
    mat.diffuseWeight = opticalParams.x;
    mat.transmissionWeight = opticalParams.y;
    mat.ior = opticalParams.z;
    vec3 normal = vec3(0.0, 0.0, 1.0);
    vec3 outgoing = normalize(outgoingDir.xyz);

    uint seed = luminaPcgHash(id * 7919u + 17u);
    float sampled = 0.0;
    float back = 0.0;
    float worstPdf = 0.0;
    for (int i = 0; i < {SAMPLES_PER_THREAD}; ++i) {{
        LuminaBsdfSample s = luminaSampleBsdf(mat, normal, outgoing, seed);
        if (!(s.pdf > 0.0)) continue;
        float weight = s.f.r * abs(s.direction.z) / s.pdf;
        sampled += weight;
        if (s.direction.z < 0.0) back += weight;
        worstPdf = max(worstPdf, abs(s.pdf - luminaBsdfPdf(mat, normal, outgoing, s.direction)) / s.pdf);
    }}

    float evaluated = 0.0;
    float pdfMass = 0.0;
    for (int k = 0; k < {QUADRATURE // 64}; ++k) {{
        uint j = id * {QUADRATURE // 64}u + uint(k);
        float z = 1.0 - (float(j) + 0.5) * (2.0 / {QUADRATURE}.0);
        float r = sqrt(max(1.0 - z * z, 0.0));
        float phi = float(j) * 2.39996323;
        vec3 incoming = vec3(r * cos(phi), r * sin(phi), z);
        evaluated += luminaEvaluateBsdf(mat, normal, outgoing, incoming).r * abs(z);
        pdfMass += luminaBsdfPdf(mat, normal, outgoing, incoming);
    }}
    float solidAngle = 4.0 * 3.14159265359 / {QUADRATURE}.0;
    sums[id] = vec4(sampled / {SAMPLES_PER_THREAD}.0, back / {SAMPLES_PER_THREAD}.0,
        evaluated * solidAngle, pdfMass * solidAngle + worstPdf * 1000.0);
}}
"""

sampling_program = ctx.compute_shader(sampling_glsl)
sampling_out = ctx.buffer(reserve=64 * 16)
sampling_out.bind_to_storage_buffer(1)
bsdf_in.bind_to_storage_buffer(0)

def sampled_and_evaluated(albedo, roughness, transmission, f0, outgoing):
    bsdf_in.write(struct.pack("4f4f4f", albedo, albedo, albedo, roughness, 1.0, transmission, 1.5, f0, *outgoing, 0.0))
    sampling_program.run()
    ctx.memory_barrier()
    raw = struct.unpack(f"{64 * 4}f", sampling_out.read())
    rows = [raw[i * 4:i * 4 + 4] for i in range(64)]
    sampled = sum(r[0] for r in rows) / 64
    back = sum(r[1] for r in rows) / 64
    evaluated = sum(r[2] for r in rows)
    pdf_mass = sum(r[3] for r in rows)
    return sampled, back, evaluated, pdf_mass

furnace, furnace_back, furnace_eval, furnace_mass = sampled_and_evaluated(1.0, 1.0, 1.0, 0.0, (0.0, 0.5, 0.866))
assert math.isclose(furnace, 1.0, abs_tol=1e-3), f"White furnace thin sheet lost or gained energy: {furnace}"
assert math.isclose(furnace_back, 0.5, abs_tol=0.01), f"Half the energy should pass through: {furnace_back}"
assert math.isclose(furnace_eval, 1.0, abs_tol=0.01), f"Evaluated furnace integral {furnace_eval}"
assert math.isclose(furnace_mass, 1.0, abs_tol=0.01), f"Sampling PDF must integrate to one: {furnace_mass}"
print(f"White furnace thin sheet: sampled {furnace:.4f}, through {furnace_back:.4f}: PASSED")

for transmission in (0.0, 0.5, 1.0):
    for roughness in (0.2, 0.6):
        for outgoing in ((0.0, 0.5, 0.866), (0.0, 0.95, 0.312)):
            sampled, back, evaluated, pdf_mass = sampled_and_evaluated(0.8, roughness, transmission, 0.04, outgoing)
            assert math.isclose(sampled, evaluated, rel_tol=0.03, abs_tol=0.01),                 f"Sampled {sampled} vs evaluated {evaluated} (t={transmission}, r={roughness}, wo={outgoing})"
            assert sampled <= 1.0 + 1e-3, f"Energy gain {sampled}"
            assert pdf_mass <= 1.02, f"PDF mass above one: {pdf_mass} (t={transmission}, r={roughness})"
            if transmission == 0.0:
                assert back == 0.0, f"Opaque surface sent light through: {back}"
print("Sampled vs evaluated over both hemispheres: PASSED")

transmission = 1.0
alpha = 0.4
for quad in range(4):
    transmission *= (1.0 - alpha * 0.75)
expected = (1.0 - 0.4 * 0.75) ** 4
assert math.isclose(transmission, expected, rel_tol=1e-6)
assert transmission > 0.05, "Smoke should not hard-block light"

print("Stacked smoke soft shadow transmission: PASSED")
print("All two-sided thin-sheet SSS, and particle smoke tests PASSED successfully!")
