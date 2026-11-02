"""Exact estimator checks; --gpu also executes the production NEE-AT preparation GLSL.

GPU execution must be wrapped in scripts/profiling/with-gpu-lock.ps1.
Python dependencies: pip install --target build/nee-at-test-python moderngl.
"""
from itertools import product
from math import isclose, pi, sin, cos, sqrt, ceil, asin, exp, tanh
from pathlib import Path
import os
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"


def nee_at_gl43_source():
    direct = (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8")
    direct = direct.replace('#include "nee_at_data.glsl"', '').replace('#include "nee_at_visibility.glsl"', '')
    direct = direct.replace('#include "height_fog.glsl"', (SHADERS / "include/height_fog.glsl").read_text(encoding="utf-8"))
    assert "#include" not in direct, "Unresolved include in GL 4.3 NEE-AT harness"
    return direct


def preparation_scaling_checks():
    shader = (SHADERS / "nee_at_prepare.comp").read_text(encoding="utf-8")
    bake = shader[shader.index("void bakeTriangleRadiance"):shader.index("bool reproject")]
    assert "clamp(int(ceil(sqrt(uvArea * atlasSize.x * atlasSize.y))), 1, 8)" in bake
    assert "int sampleCount = side * side" in bake
    assert "atEmitterRadiance(light" in bake
    assert "i < sampleCount" in bake and "i < 64" not in bake
    assert "index < count && (at[25] != 0u || at[26] != 0u)" in shader
    assert "at[25] != 0u && all(equal(gl_WorkGroupID.xy, uvec2(0)))" in shader
    source = (ROOT / "src/main/kotlin/me/snowmii/lumina/engine/gi/NeeAtLights.kt").read_text(encoding="utf-8")
    assert "left.data === right.data" in source
    assert source.index("val requestedRevision = scene.sceneRevision") < source.index("scene.forEachSectionNeeAtTriangles")
    assert "srcOffset(9L * 4).dstOffset(9L * 4).size(15L * 4)" in source # preserve baked power
    for footprint, expected in ((0.01, 1), (1.0, 1), (16.0, 16), (128.0, 64), (1e6, 64)):
        side = max(1, min(8, ceil(sqrt(footprint))))
        assert side * side == expected
        # Every stratum of the area-preserving square-to-triangle map participates.
        cells = [((i % side + .5) / side, (i // side + .5) / side) for i in range(side * side)]
        assert isclose(sum(x for x, y in cells) / len(cells), .5)
        assert isclose(sum(y for x, y in cells) / len(cells), .5)
    print("NEE-AT preparation sampling and CPU snapshot scaling checks passed")


def guide_and_prefix_checks():
    taker = (SHADERS / "taker_gi_hw.comp").read_text(encoding="utf-8")
    guide = taker[taker.index("bool luminaTraceGuidePlane"):taker.index("// NEE runs as its own pass")]
    main = taker[taker.index("void main()"):]
    radiance = main[main.index("for (int sampleIndex"):main.index("if (guidePending) virtualGuide")]
    # CPU-checkable source contracts: the first radiance segment supplies the guides; one fallback
    # trace after all SPP/branches, with no radiance/RNG work.
    assert main.count("luminaTraceGuidePlane(") == 1
    assert main.index("luminaTraceGuidePlane(") > main.index("for (int sampleIndex")
    assert "bool guidePending = (atMode & 2u) != 0u && valid && (primarySplit || luminaExactDelta(primary.material));" in main
    assert "bool guideSegment = guidePending && depth == 0 && !passThroughHop && !reflectionBranch;" in main
    assert not any(name in guide for name in ("seed", "throughput", "atDirect(", "evaluateHitEmission(", "atSky(", "luminaSample"))
    assert "eventIndex < 8" in guide and "totalLimit" not in guide
    assert "vec3 direction = reflect(-outgoing, normal)" in guide
    assert "vec3 transmitted = refract(-outgoing, normal, n1 / max(n2, 1.0e-4))" in guide
    assert "if (dot(transmitted, transmitted) > 1.0e-8)" in guide
    for name in ("luminaTraceSegment(", "luminaCrossGlass(",
                 "luminaSurfaceFromRayHit(", "luminaDielectricInterfaceNormal("):
        assert name in guide and name in radiance
    segment = taker[taker.index("bool luminaTraceSegment"):taker.index("bool luminaTraceGuidePlane")]
    assert "luminaRayQueryNearestMaterial(" in segment and "luminaResolveDielectricContact(" in segment
    assert "specularDistance" not in guide
    # Invalid mirror hemisphere keeps raster motion; zero-distance contact still owns motion.
    for distance, valid in ((-1.0, False), (0.0, True), (3.0, True), (65504.0, True)):
        assert (distance >= 0.0) == valid
    assert "guideChain" not in taker
    assert "luminaSampleDielectric(-outgoing, normal, n1, n2," in radiance
    assert "if ((samplingInfo.z & 8) != 0 && !dielectric && vertex + 1 >= rrStart)" in radiance
    # Radiance writes guides only from the deterministic first segment.
    assert radiance.count("virtualGuide = true;") == 2 and radiance.count("if (guideSegment) {") == 2
    # Block-light MIS holds across glass slabs into air and water entered from an air vertex; it drops
    # once a path leaves water from an underwater vertex.
    assert "else if (water && misWaterIor > 0.0) misThroughWater = true;" in radiance
    assert "if (intoWater) misThroughWater = true;" in radiance
    assert "misPdf > 0.0 && !misThroughWater && !misInsideGlass" in radiance
    # A particle pass-through is a null event: NEE (whose shadows ignore particles) and the BSDF hit behind it
    # must keep complementary weights, measured from the NEE vertex rather than the particle.
    pass_through = radiance[radiance.index("if (primaryPassThrough) {"):radiance.index("} else if (dielectric) {")]
    assert "misPdf" not in pass_through
    assert "atHitLight(hit, hit.position - direction * (travelled - misTravelled), solidAnglePdf)" in radiance
    assert "misTravelled = travelled;" in radiance
    # Glass/water boundaries spend the total bounce budget, never the diffuse one, and never advance
    # the NEE vertex index, without a cap.
    assert "dielectricHops++;" in radiance and "dielectricHops < 8" not in radiance
    assert "int bounces = depth - passThroughHops;" in radiance and "bool continuation = bounces < totalLimit;" in radiance
    assert "if (continuation && !dielectric && diffuseEvents >= diffuseLimit)" in radiance
    dielectric_branch = radiance[radiance.index("} else if (dielectric) {"):radiance.index("LuminaBsdfSample event = luminaSampleBsdf(")]
    assert "diffuseEvents" not in dielectric_branch
    # A last vertex without NEE skips its surface decode; guides and pass-through particles still continue.
    skip = radiance.index("int nextBounces = depth + 1 - passThroughHops;")
    assert radiance.index("secondaryPassThrough = true;") < skip < radiance.index("LuminaHitSurface surface = luminaSurfaceFromRayHit")
    assert "nextBounces >= totalLimit && !guideSegment && (hit.translucentLayer || reflectionBranch || !atEnabled() ||" in radiance
    assert "nextBounces - dielectricHops > neeMaxVertex)) break;" in radiance
    # Stock BSDF feedback has no 1/pdf^0.65 boost; with it, rarely sampled lights fed themselves and pulsed.
    assert "0.3 * luminaLuminance(throughput * emitted) / float(spp), seed);" in radiance
    # BSDF-hit feedback (RTXPT InsertFeedbackFromBSDF) reaches the deferred NEE pass through the feedback output.
    assert radiance.index("atFeedbackAdd(feedback, light") < radiance.index("emitted *= atEndpointWeight(light")
    nee_pass = taker[taker.index("void atNeeMain()"):taker.index("// One ordinary BSDF path per sample.")]
    assert "AtFeedback found = atReadFeedback(at[11], atPixel(pixel), 3u, false);" in nee_pass
    assert "atWriteFeedback(at[11], atPixel(pixel), 3u, feedback);" in main[main.index("if (deferNee()) {\n        // The NEE pass"):]
    # One deferred request per NEE vertex index; the option, config and buffer share one cap.
    lights = (ROOT / "src/main/kotlin/me/snowmii/lumina/engine/gi/NeeAtLights.kt").read_text(encoding="utf-8")
    config = (ROOT / "src/main/kotlin/me/snowmii/lumina/LuminaConfig.kt").read_text(encoding="utf-8")
    assert "val slots = LuminaConfig.neeAtMaxVertex + 1" in lights
    assert "field = value.coerceIn(0, MAX_NEE_AT_VERTEX)" in config
    # Unit-radiance slab: sum every later sampled internal reflection, not only direct transmission.
    # Enumerate event probabilities and roulette survival analytically (no Monte Carlo tolerance).
    fresnel = ((1.5 - 1) / (1.5 + 1)) ** 2
    eta2 = 1.5 ** 2
    def slab_exit(events, throughput, transmission, roulette):
        if events == 0:
            return 0.0
        reflected_keep = max(.05, min(.95, throughput)) if roulette else 1.0
        exit_throughput = throughput * eta2
        exit_keep = max(.05, min(.95, exit_throughput)) if roulette else 1.0
        return (fresnel * reflected_keep * slab_exit(events - 1, throughput / reflected_keep, transmission, roulette)
                + (1 - fresnel) * transmission * exit_keep * (exit_throughput / exit_keep))
    for transmission in (0.0, .7, 1.0):
        primary_throughput = (1 - fresnel) * transmission / eta2
        for events in (1, 2, 8, 16):
            expected = fresnel + (1 - fresnel) * transmission ** 2 * (1 - fresnel ** events)
            for roulette in (False, True):
                keep = max(.05, min(.95, primary_throughput)) if roulette else 1.0
                actual = fresnel + keep * slab_exit(events, primary_throughput / keep, transmission, roulette)
                assert isclose(actual, expected, rel_tol=1e-14), (events, transmission, roulette, actual, expected)
    old_biased = fresnel + (1 - fresnel) ** 2
    assert isclose(old_biased, .9616) and isclose(expected, 1.0)
    assert expected > old_biased
    # Model production's 64-lane chunk scan, including empty lanes and partial chunks.
    shader = (SHADERS / "nee_at_prepare.comp").read_text(encoding="utf-8")
    prefix = shader[shader.index("if (phase == 3)"):shader.index("if (phase == 4)")]
    assert "uint chunk = (groups + 63u) / 64u" in prefix and "if (index != 0u) return" not in prefix
    for groups in (1, 2, 63, 64, 65, 127, 4096):
        values = [(i * 97 + 13) % 262144 for i in range(groups)]
        chunk = (groups + 63) // 64
        chunks = [(min(lane * chunk, groups), min((lane + 1) * chunk, groups)) for lane in range(64)]
        scan = [sum(values[begin:end]) for begin, end in chunks]
        for stride in (1, 2, 4, 8, 16, 32):
            scan = [v + (scan[i - stride] if i >= stride else 0) for i, v in enumerate(scan)]
        actual = [None] * groups
        for lane, (begin, end) in enumerate(chunks):
            total = scan[lane] - sum(values[begin:end])
            for i in range(begin, end):
                actual[i] = total
                total += values[i]
        expected, total = [], 0
        for value in values:
            expected.append(total)
            total += value
        assert actual == expected and scan[63] == total
    print("Guide/radiance separation, stochastic slab energy/roulette and parallel group-prefix checks passed")


def water_boundary_regressions():
    taker = (SHADERS / "taker_gi_hw.comp").read_text(encoding="utf-8")
    primary = (SHADERS / "include/primary_surface.glsl").read_text(encoding="utf-8")
    bsdf = (SHADERS / "include/bsdf.glsl").read_text(encoding="utf-8")
    direct = (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8") + (SHADERS / "include/nee_at_visibility.glsl").read_text(encoding="utf-8")
    kotlin = ROOT / "src/main/kotlin/me/snowmii/lumina"
    atlas = (kotlin / "engine/material/PbrMaterialAtlases.kt").read_text(encoding="utf-8")
    renderer = (kotlin / "LuminaRenderer.kt").read_text(encoding="utf-8")
    assert 'Target("PrimaryOptical", GpuFormat.RGBA16_FLOAT' in renderer
    assert "copy(ior = 1.333f" in atlas
    packed = round((1.333 - 1) * 127 / 2)
    assert packed == 21
    water_ior = 1 + 2 * packed / 127
    raster_ior = struct.unpack("e", struct.pack("e", water_ior))[0]
    # Previously every primary-water NEE connection failed the 1e-4 boundary match.
    assert abs(raster_ior - water_ior) > 1e-4, (raster_ior, water_ior)
    assert "LUMINA_WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0" in bsdf
    assert "primaryOpticalTexel.x > 1.5 ? LUMINA_WATER_IOR" in primary
    assert "abs(hit.ior - waterIor) > 1e-4" in direct
    # Camera medium also surrounds opaque primaries, not just a visible water interface.
    assert taker.count("bool inMedium = cameraInWater || (dielectric && !frontFace)") == 2
    assert taker.count("float mediumIor = cameraInWater ? LUMINA_WATER_IOR") == 2
    assert "bool mediumWater = cameraInWater || (inMedium && water)" in taker
    for camera_water, dielectric, front in product((False, True), repeat=3):
        in_medium = camera_water or (dielectric and not front)
        initial_ior = water_ior if camera_water else (1.5 if in_medium else 1)
        if camera_water:
            assert in_medium and initial_ior == water_ior
    # Reverse-wound exit used to give n1 == n2, transmitting even beyond the critical angle.
    c = cos(50 * pi / 180)
    for in_water, winding_front in product((False, True), repeat=2):
        optical_front = not in_water
        n1 = water_ior if in_water else 1
        n2 = water_ior if optical_front else 1
        discriminant = 1 - (n1 / n2) ** 2 * (1 - c * c)
        assert (discriminant < 0) == in_water  # Only the water-side ray has TIR.
        if in_water and winding_front:
            old_n2 = water_ior  # Reverse-wound exit was mistaken for entry.
            assert 1 - (n1 / old_n2) ** 2 * (1 - c * c) > 0
    assert "frontFace = hit.isWater ? !inMedium : windingFrontFace" in taker
    assert "frontFace = dielectric && water ? !inMedium : windingFrontFace" in taker
    assert taker.count("geometricNormal = normalize(windingFrontFace ?") == 2
    assert taker.count("windingFrontFace ? hit.tangentHandedness : -hit.tangentHandedness") == 2
    assert "vec3 n = luminaDielectricInterfaceNormal(hit, inWater)" in direct
    # Last receiver still shades, with zero continuation rays and therefore no BSDF MIS competitor.
    assert "if (depth + 1 >= totalLimit) break" not in taker
    assert "depth - passThroughHops <= totalLimit" in taker and "bool continuation = bounces < totalLimit" in taker
    # Dielectric hops consume the total bounce budget but never the NEE vertex index: a glass cube needing two
    # TIR bounces still reaches its receiver at vertex 0, and ground lit above water, seen from the
    # floor below through the surface, is vertex 1 and keeps NEE.
    assert "bool neeVertex = vertex <= neeMaxVertex && !reflectionBranch;" in taker and "if (!dielectric && !primaryPassThrough && !secondaryPassThrough && neeVertex)" in taker and "dielectricHops++;" in taker
    # Uncapped: a receiver behind ten boundaries is still vertex 0 (a cap of 8 made it vertex 2).
    for events, expected in (((True, True, True, False), 0), ((True, False, True, False), 1), ((True,) * 10 + (False,), 0)):
        hops = 0
        for depth, dielectric in enumerate(events):
            vertex = depth - hops
            if dielectric:
                hops += 1
        assert vertex == expected
    # The deferred NEE pass reads the medium IOR at full precision, so water keeps its canonical IOR.
    assert "at[b + 12u * stride] = floatBitsToUint(mediumIor);" in taker
    assert "uintBitsToFloat(at[b + 12u * stride])," in taker
    assert taker.index("sampleRadiance += throughput * atDirect(") < taker.index("if (!continuation) break")
    for limit in (0, 1, 2, 4):
        vertices = list(range(limit + 1))
        assert vertices[-1] == limit
        assert sum(depth < limit for depth in vertices) == limit
    # Twelve-block water does not intrinsically extinguish daylight; eta factors cancel round trip.
    f = ((water_ior - 1) / (water_ior + 1)) ** 2
    entry = (1 - f) / water_ior ** 2
    exit = (1 - f) * water_ior ** 2
    for absorption in (.035, .005, .001):
        transmitted = entry * exit * exp(-absorption * 24)
        assert .4 < transmitted < 1
    print("Water FP16 IOR, camera medium, reverse-wound exits/TIR and terminal NEE regressions passed")


def planar_optics_checks():
    def fresnel(c, n1, n2):
        st2 = (n1 / n2) ** 2 * max(1 - c * c, 0)
        if st2 >= 1:
            return 1.0
        ct = sqrt(1 - st2)
        rs = (n1 * c - n2 * ct) / (n1 * c + n2 * ct)
        rp = (n1 * ct - n2 * c) / (n1 * ct + n2 * c)
        return (rs * rs + rp * rp) / 2

    for nm in (1.2, 4 / 3, 1 + 2 * 21 / 127): # include packed material IOR
        mapped = lambda angle: asin(sin(angle) / nm)
        for degrees in (0, 15, 30, 60, 80, 89):
            external = degrees * pi / 180
            internal = mapped(external)
            assert isclose(nm * sin(internal), sin(external), abs_tol=1e-14)
            jacobian = cos(external) / (nm ** 2 * cos(internal))
            if degrees:
                h = 1e-6
                numeric = sin(internal) / sin(external) * (mapped(external + h) - mapped(external - h)) / (2 * h)
                assert isclose(jacobian, numeric, rel_tol=1e-7)
            else:
                assert isclose(jacobian, 1 / nm ** 2)
            assert isclose(nm ** 2 * jacobian * cos(internal), cos(external))
            f = fresnel(cos(internal), nm, 1)
            assert isclose(f, fresnel(cos(external), 1, nm), abs_tol=1e-12)
            # Same q_vertex in RIS, selected estimator and complementary endpoint MIS.
            for selection_sum in (.1, 1, 1.7):
                q_external, q_bsdf = .3, .2
                q_nee = selection_sum * q_external / jacobian
                light_weight = q_nee / (q_nee + q_bsdf)
                endpoint_weight = q_bsdf / (q_bsdf + q_nee)
                assert isclose(light_weight + endpoint_weight, 1)
                target_external = 2 / q_external
                assert isclose(target_external * jacobian, 2 / (q_external / jacobian))
                # Integration in the internal measure includes both eta^2 and J, once each.
                value = (1 - f) * nm ** 2 * cos(internal) / (q_external / jacobian)
                assert isclose(value, (1 - f) * cos(external) / q_external)
            distance = 2 / cos(internal)
            assert distance <= 2 / cos(external) + 1e-12
        critical = asin(1 / nm)
        assert nm * sin(critical - 1e-7) < 1 < nm * sin(critical + 1e-7)
        assert fresnel(cos(critical + 1e-7), nm, 1) == 1
        assert fresnel(cos(critical - 1e-7), nm, 1) < 1
        assert isclose(fresnel(1, 1, nm), ((nm - 1) / (nm + 1)) ** 2)
        assert fresnel(0, 1, nm) == 1
    assert isclose(asin(sin(pi / 3) / (4 / 3)) * 180 / pi, 40.5053503274, abs_tol=1e-9)
    # Parallel glass uses each face's external geometric angle, by Fresnel reciprocity.
    assert fresnel(cos(pi / 3), 1, 1.5) > fresnel(1, 1, 1.5)
    assert isclose((1 - fresnel(1, 1, 1.5)) ** 2, .9216)
    direct = (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8") + (SHADERS / "include/nee_at_visibility.glsl").read_text(encoding="utf-8")
    assert "luminaDielectricFresnel(clamp(-dot(n, lightDirection), 0.0, 1.0), 1.0, waterIor)" in direct
    # Case 4: double-precision reciprocity hides float32 cancellation near the critical angle.
    f32 = lambda x: struct.unpack("f", struct.pack("f", x))[0]
    def transmission32(c, n1, n2):
        eta = f32(n1 / n2)
        st2 = f32(f32(eta * eta) * f32(1 - f32(c * c)))
        ct = f32(sqrt(max(f32(1 - st2), 0)))
        rs = f32(f32(f32(n1 * c) - f32(n2 * ct)) / f32(f32(n1 * c) + f32(n2 * ct)))
        rp = f32(f32(f32(n1 * ct) - f32(n2 * c)) / f32(f32(n1 * ct) + f32(n2 * c)))
        return f32(1 - f32(.5 * f32(f32(rs * rs) + f32(rp * rp))))
    external = 89 * pi / 180
    ci = f32(sqrt(1 - (.75 * sin(external)) ** 2))
    expected = 1 - fresnel(cos(external), 1, 4 / 3)
    stable = transmission32(f32(cos(external)), 1, f32(4 / 3))
    unstable = transmission32(ci, f32(4 / 3), 1)
    assert isclose(stable, expected, rel_tol=3e-5), (stable, expected)
    assert not isclose(unstable, expected, rel_tol=3e-5), (unstable, expected)
    assert "candidate.radianceOverPdf *= candidate.jacobian" in direct
    assert "luminaBsdfPdf(material, normal, outgoing, candidate.vertexDirection)" in direct
    assert "luminaEvaluateBsdf(material, normal, outgoing, chosen.vertexDirection)" in direct
    assert "f - luminaEvaluateBsdf(continuationMaterial, normal, outgoing, chosen.vertexDirection)" in direct
    assert "atSunPdf() / s.jacobian" in direct
    assert "continuationRays >= connectionRays" in direct
    # One ray can hit the water exit but cannot continue to the distant endpoint.
    for rays in (0, 1, 2, 3):
        q_light = .3 / .4
        q_bsdf = .2 if rays > 1 else 0
        light_weight = q_light / (q_light + q_bsdf)
        assert (light_weight == 1) == (rays < 2)
        assert isclose(light_weight + q_bsdf / (q_light + q_bsdf), 1)
    taker = (SHADERS / "taker_gi_hw.comp").read_text(encoding="utf-8")
    assert "atSunPdf() / jacobian, misPdf" in taker
    assert "lightDirection = refract(misDirection, vec3(0, -1, 0), misWaterIor)" in taker
    assert "abs(material.ior - misWaterIor) > 1e-4" in taker
    print("Planar water Snell/inverse/Jacobian/Fresnel/TIR, RIS and complementary-MIS checks passed")


def estimator_checks():
    # Enumerate all candidate sets and integrate reservoir selection analytically.
    # This tests the estimator independently of the production implementation.
    global_pdf = (0.2, 0.3, 0.5)
    local_pdf = (0.0, 0.9, 0.1)
    bsdf_pdf = (0.1, 0.7, 0.2)
    contribution = (1.0, 3.0, 5.0)
    for total, local_count in ((1, 0), (2, 1), (4, 0), (4, 3), (8, 5), (8, 7)):
        sources = [global_pdf] * (total - local_count) + [local_pdf] * local_count
        expected = 0.0
        for candidates in product(range(3), repeat=total):
            probability = 1.0
            weights = []
            for light, source in zip(candidates, sources):
                probability *= source[light]
                weights.append((contribution[light] + 0.17) / max(source[light], 1e-30))
            if probability == 0:
                continue
            weight_sum = sum(weights)
            conditional = 0.0
            for i, (light, source, weight) in enumerate(zip(candidates, sources, weights)):
                q_sum = global_pdf[light] + (local_pdf[light] if local_count else 0)
                source_count = local_count if i >= total - local_count else total - local_count
                mis = q_sum / (q_sum + bsdf_pdf[light])
                selected = contribution[light] * weight_sum / (weight * source_count * q_sum) * mis
                conditional += weight / weight_sum * selected
            expected += probability * conditional
        bsdf = sum(f * bsdf_pdf[i] / (bsdf_pdf[i] + global_pdf[i] + (local_pdf[i] if local_count else 0))
                   for i, f in enumerate(contribution))
        assert isclose(expected + bsdf, sum(contribution), rel_tol=1e-12), (total, local_count, expected, bsdf)
    # Terminal NEE owns its complete contribution; absent competitors retain endpoint emission.
    assert sum(contribution) == 9
    print("Exact NEE-AT multi-source RIS / complementary balance MIS expectations passed")


def water_connection_gpu_checks(ctx):
    # Optional GL check: execute production connection/math with traversal mocked, no RT context.
    source = nee_at_gl43_source()
    from nee_at_glass import function
    water_exit = function((SHADERS / "include/nee_at_visibility.glsl").read_text(encoding="utf-8"), "bool atWaterExit(")
    optics = source[source.index("bool atWaterDirection"):source.index("float atSampleSolidAnglePdf")]
    endpoint = source[source.index("float atEndpointWeight"):source.index("vec3 atDirect")]
    guides = (SHADERS / "include/surface_guides.glsl").read_text(encoding="utf-8")
    program = ctx.compute_shader("#version 430\nlayout(local_size_x = 16) in;\n" + guides + r'''
struct LuminaBounceHit {
    vec3 position; vec3 geometricNormal; bool translucentLayer; bool isWater;
    float ior; float distance; float transmissionWeight;
    bool blockMaterial; uvec2 triangleId; vec2 barycentric; vec2 uv; float lod;
    vec3 tangent; float tangentHandedness;
};
uniform ivec4 samplingInfo;
uniform sampler2D blockAtlas;
uniform sampler2DArray luminaMaterialAtlas;
int mode, queries;
vec3 luminaOffsetRayOrigin(vec3 p, vec3 n, vec3 d) { return p; }
vec3 luminaWaterBeerLambert(float d) { return exp(-vec3(.035, .005, .001) * d); }
const float AT_WATER_CAUSTIC_STRENGTH = 0.8;
vec4 sunDirection, celestialParams;
vec3 luminaSunDiskRadiance(vec3 d, vec3 sun, float intensity, float radius) { return vec3(dot(d, sun) > .9999 ? 1.0 : 0.0); }
// Flat interface facing the water side; mode 15 adds ripple focusing, which only scales brightness.
float luminaWaterNormalDivergence(LuminaBounceHit hit) { return mode == 15 ? 1.0 : 0.0; }
vec3 luminaDielectricInterfaceNormal(LuminaBounceHit hit, vec3 d) {
    vec3 n = normalize(hit.geometricNormal);
    return dot(n, d) > 0.0 ? -n : n;
}
bool luminaRayQueryNearestMaterial(vec3 p, vec3 d, float reach, float width, float spread, out LuminaBounceHit hit) {
    queries++;
    hit.distance = 2.0 / d.y;
    hit.position = p + d * hit.distance;
    hit.geometricNormal = mode == 9 ? vec3(.6, .8, 0) : vec3(0, 1, 0);
    hit.translucentLayer = mode != 7; hit.isWater = mode != 8;
    hit.ior = mode == 14 ? 1.2 : 4.0 / 3.0; hit.transmissionWeight = .9;
    return mode != 6 && mode != 13 && hit.distance < reach;
}
// This harness isolates the underwater connector. Glass visibility has its own
// production-GLSL regression in nee_at_glass.py.
bool atVisibleThroughGlass(vec3 p, uint light, inout vec3 d, float reach, out vec3 tr, out int rays, out bool inGlass) {
    queries++; rays = 1; inGlass = false; tr = vec3(.8, .6, .4); return mode != 10;
}
uint atCount() { return 2u; }
bool atEnabled() { return true; }
float atSelectionSum(uint light, uint tile, bool localAvailable) { return .7; }
''' + water_exit + optics + endpoint + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uint i = gl_LocalInvocationIndex;
    mode = int(i); queries = 0;
    float angle = (i < 5u ? float[5](0, 30, 60, 80, 89)[i] : 60.0) * 3.14159265359 / 180.0;
    vec3 externalDirection = vec3(sin(angle), cos(angle), 0);
    if (i == 5u) externalDirection.y = -externalDirection.y;
    vec3 internal; float jacobian;
    bool mapped = atWaterDirection(externalDirection, vec3(0, 1, 0), 4.0 / 3.0, internal, jacobian);
    vec3 tr = vec3(0); float boundary = 0; int connectionRays; bool inGlass;
    bool visible = false;
    sunDirection = vec4(externalDirection, 1); celestialParams = vec4(1, 0, .02, 0);
    vec3 lightDirection = externalDirection;
    if (mapped) visible = atTraceDistantConnection(vec3(0), internal, 32.0,
        i == 12u ? 0.0 : 4.0 / 3.0, 0u, lightDirection, tr, boundary, connectionRays, inGlass);
    results[i * 4u] = vec4(internal, jacobian);
    results[i * 4u + 1u] = vec4(tr, visible ? 1 : 0);
    results[i * 4u + 2u] = vec4(float(queries), boundary, 0, 0);
    float lightPdf = .7 * .3 / max(jacobian, 1e-20);
    float balance = lightPdf / (lightPdf + .2) + atEndpointWeight(0u, .3 / max(jacobian, 1e-20), .2, 0u, false);
    float critical = asin(.75);
    vec3 inverse = refract(internal, vec3(0, -1, 0), 4.0 / 3.0);
    results[i * 4u + 3u] = vec4(luminaDielectricFresnel(cos(critical + 1e-4), 4.0 / 3.0, 1.0),
        luminaDielectricFresnel(cos(critical - 1e-4), 4.0 / 3.0, 1.0), balance, length(inverse - externalDirection));
}
''')
    output = ctx.buffer(reserve=16 * 64)
    output.bind_to_storage_buffer(26)
    program.run(); ctx.memory_barrier()
    result = struct.unpack("256f", output.read())
    for i in range(16):
        row = result[i * 16:(i + 1) * 16]
        valid = i not in (5, 6, 7, 8, 9, 10, 13, 14)
        assert row[7] == float(valid), (i, row)
        assert row[12] == 1 and 0 < row[13] < 1 and isclose(row[14], 1, abs_tol=1e-6), (i, row)
        if i != 5:
            assert row[15] < 1e-4, (i, row)
        if i < 5:
            external = (0, 30, 60, 80, 89)[i] * pi / 180
            ci = sqrt(1 - (sin(external) * .75) ** 2)
            assert isclose(row[1], ci, abs_tol=1e-6)
            assert isclose(row[3], cos(external) / ((4 / 3) ** 2 * ci), rel_tol=2e-5)
            assert row[8] == 2 and isclose(row[9], 2 / ci, rel_tol=1e-6)
            # Recover F independently using air-side coefficients.
            ce = cos(external)
            f = .5 * (((ce - (4 / 3) * ci) / (ce + (4 / 3) * ci)) ** 2 +
                      ((ci - (4 / 3) * ce) / (ci + (4 / 3) * ce)) ** 2)
            for channel, (outside, absorption) in enumerate(zip((.8, .6, .4), (.035, .005, .001))):
                expected = outside * exp(-absorption * 2 / ci) * .9 * (1 - f) * (4 / 3) ** 2
                assert isclose(row[4 + channel], expected, rel_tol=3e-5), (i, channel, f"expected={expected!r}", row)
        if i == 15:
            # Same 60 degree connection as mode 2, scaled by focus = depth 2 * (1 - 3/4) * divergence 1.
            caustic = 1 + .8 * tanh(.5)
            assert row[8] == 2 and all(isclose(v, e * caustic, rel_tol=1e-5) for v, e in zip(row[4:7], result[36:39])), row
        if i == 12:
            assert row[8] == 1 and all(isclose(v, e, rel_tol=1e-6) for v, e in zip(row[4:7], (.8, .6, .4)))
        assert 0 <= row[8] <= 2
    output.release()


def gpu_checks():
    lock = Path(os.environ["USERPROFILE"]) / "gpu-bench.lock"
    owner = lock.read_text(encoding="utf-8").strip() if lock.exists() else ""
    assert owner.startswith("codex-lumina-nee-at "), "Run through with-gpu-lock.ps1"
    sys.path.insert(0, str(ROOT / "build/nee-at-test-python"))
    import moderngl
    ctx = moderngl.create_standalone_context(require=430)
    # The actual production preparation shader contains no traversal. Replace only
    # its Vulkan interface with ordinary GL uniforms; all algorithm code stays intact.
    data = (SHADERS / "include/nee_at_data.glsl").read_text(encoding="utf-8").replace("set = 0, ", "")
    shader = (SHADERS / "nee_at_prepare.comp").read_text(encoding="utf-8")
    # GL has no SPIR-V specialization API here; use its uniform to execute every production phase.
    shader = shader.replace("layout(constant_id = 0) const int atPhase = 0;\n#define phase atPhase", "")
    shader = shader.replace("#version 460", "#version 430").replace("#extension GL_EXT_ray_query : require", "")
    shader = shader.replace('#include "include/path_trace_interface.glsl"', r'''
uniform int phase;
uniform ivec4 samplingInfo;
uniform ivec4 lightParams;
uniform ivec4 sceneData;
uniform vec4 skyColor;
uniform vec4 sunDirection;
uniform vec4 celestialParams;
uniform vec4 cameraOffset;
uniform mat4 specularReprojection;
uniform sampler2D sceneDepthTex;
uniform sampler2D blockAtlas;
uniform sampler2DArray luminaMaterialAtlas;
struct LuminaBounceHit {
    bool blockMaterial; vec3 position; vec3 geometricNormal;
    bool translucentLayer; bool isWater; float ior; float distance; float transmissionWeight;
    uvec2 triangleId; vec2 barycentric; vec2 uv; float lod; vec3 tangent; float tangentHandedness;
};
uint luminaWangHash(uint s) {
    s = (s ^ 61u) ^ (s >> 16u); s *= 9u; s ^= s >> 4u; s *= 0x27d4eb2du; return s ^ (s >> 15u);
}
uint luminaPixelSeed(uvec2 p, uint width, uint frame, uint passIndex) {
    return luminaWangHash(p.y * width + p.x ^ luminaWangHash(frame ^ passIndex));
}
float luminaNextFloat(inout uint seed) { seed = luminaWangHash(seed); return float(seed >> 8u) / 16777216.0; }
float luminaLuminance(vec3 c) { return dot(c, vec3(.2126, .7152, .0722)); }
vec3 luminaSrgbToLinear(vec3 c) { return mix(c / 12.92, pow((c + .055) / 1.055, vec3(2.4)), step(vec3(.04045), c)); }
float luminaResolveEmissionLevel(float level, vec2 uv) {
    return level >= 0.0 ? level : -level * textureLod(luminaMaterialAtlas, vec3(uv, 1.0), 0.0).g;
}
vec3 luminaBlockEmission(vec4 texel, vec3 tint, float level) {
    return luminaSrgbToLinear(clamp(texel.rgb * tint, 0.0, 1.0)) * texel.a * level;
}
vec3 luminaCachedSkyRadiance(vec3 d, vec3 sun) {
    return skyColor.rgb * (.1 + 3.0 * max(d.y, 0.0)) * (1.0 + 5.0 * pow(max(dot(d, sun), 0.0), 24.0));
}
vec3 luminaAtmosphereDisks(vec3 d, vec3 a, float b, vec3 c, float e, float f) { return vec3(0.0); }
const float LUMINA_HORIZON_OFFSET = -.07;
float luminaSunHorizonOverlap(float elevation, float horizon, float radius) { return elevation > horizon - radius ? 1.0 : 0.0; }
vec3 luminaCachedCelestialTransmittance(bool moon) { return vec3(1); }
''').replace('#include "include/nee_at_data.glsl"', data)
    program = ctx.compute_shader(shader)
    prefix = shader[:shader.index("shared uint scan[128];")]
    environment = (SHADERS / "nee_at_environment.comp").read_text(encoding="utf-8")
    environment = environment[environment.index("vec3 environmentRadiance("):]
    env_program = ctx.compute_shader(prefix.replace("local_size_x = 8, local_size_y = 8", "local_size_x = 64") + environment)
    floats = lambda x: struct.unpack("I", struct.pack("f", x))[0]
    identity = struct.pack("16f", 1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1)
    for width, height in ((17, 11), (32, 24)):
        count = 91
        pixels = width * height
        tiles_x, tiles_y = (width + 14) // 8, (height + 14) // 8
        low_pixels = ((width + 1) // 2) * ((height + 1) // 2)
        cursor = 32
        def take(n):
            nonlocal cursor
            old = cursor
            cursor += n
            return old
        offsets = [take(4096), take(count), take(count), take(24 * count),
                   take(3 * pixels), take(3 * pixels), take(2 * pixels), take(2 * low_pixels),
                   take(tiles_x * tiles_y * 128), take(count + 1), take(((count + 64) // 64) * 2), take(88 * 8), take(4096), take(88)]
        cursor = (cursor + 3) & ~3
        offsets.append(take(count * 12))
        words = [0] * (cursor + 16)
        h = [0] * 32
        h[0] = count
        h[1:4] = [offsets[0], offsets[0] + 56, 15]
        h[8] = floats(1)
        h[4:7] = offsets[1:4]
        h[10:15] = offsets[4:9]
        h[15:21] = [tiles_x, width, height, offsets[9], offsets[10], (width + 1) // 2]
        h[21:24] = offsets[11:14]
        h[27] = offsets[14]
        words[:32] = h
        for triangle in range(2):
            base = offsets[0] + triangle * 28
            words[base + 7] = floats(1)
            words[base + 11] = 0x00FFFFFF
            words[base + 15] = floats(.5)
            words[base + 8] = floats(1)
            words[base + 13] = floats(1)
            for j, value in enumerate((.25, .5, .75)): words[base + 4+j] = floats(value)
            words[base + 23] = floats(.5)
            for j in range(6): words[base + 16 + j] = floats(.5)
        words[cursor:] = [0xDEADBEEF] * 16
        storage = ctx.buffer(struct.pack(f"{len(words)}I", *words))
        storage.bind_to_storage_buffer(25)
        storage.bind_to_storage_buffer(23)
        depth = ctx.texture((width, height), 1, struct.pack(f"{pixels}f", *([.5] * pixels)), dtype="f4")
        depth.use(0)
        atlas = ctx.texture((1, 1), 4, struct.pack("4f", .8, .4, .2, 1), dtype="f4")
        atlas.use(1)
        materials = ctx.texture_array((1, 1, 3), 4, struct.pack("12f", *([0.0] * 12)), dtype="f4")
        materials.use(2)
        program["sceneDepthTex"].value = 0
        program["blockAtlas"].value = 1
        program["luminaMaterialAtlas"].value = 2
        program["specularReprojection"].write(identity)
        program["cameraOffset"].value = (0, 0, 0, 1)
        env_program["skyColor"].value = (.3, .5, .8, 0)
        program["sunDirection"].value = (0, 1, 0, 1)
        program["celestialParams"].value = (3, 0, .02, 0)
        program["lightParams"].value = (1, 8, 65 | (75 << 8) | (3 << 16), floats(.005))
        for key in ("sunDirection", "celestialParams"):
            if key in env_program: env_program[key].value = program[key].value
        for frame in range(4):
            program["samplingInfo"].value = (0, frame, 8, 0)
            program["sceneData"].value = (frame, 0, 0, width)
            h[9] = int(frame > 0)
            h[25] = int(frame == 0)
            h[26] = 1 # sceneData's section origin changes every frame in this fixture
            if frame:
                h[10], h[11] = h[11], h[10]
            # Match the host: GPU owns proxy totals and cached environment state.
            storage.write(struct.pack("7I", *h[:7]), offset=0)
            storage.write(struct.pack("15I", *h[9:24]), offset=36)
            storage.write(struct.pack("2I", *h[25:27]), offset=100)
            storage.write(struct.pack("I", h[27]), offset=108)
            env_program.run()
            ctx.memory_barrier()
            # Host order: reproject (5), half-resolution blend (6), merge (8), tiles (7).
            for phase in (0, 1, 2, 3, 4, 5, 6, 8, 7):
                program["phase"].value = phase
                if phase in (0, 2, 4): gx, gy = (count + 64) // 64, 1
                elif phase == 3: gx, gy = 1, 1
                elif phase == 6: gx, gy = ((width + 1) // 2 + 7) // 8, ((height + 1) // 2 + 7) // 8
                elif phase == 7: gx, gy = tiles_x, tiles_y
                else: gx, gy = (width + 7) // 8, (height + 7) // 8
                program.run(group_x=gx, group_y=gy)
                ctx.memory_barrier()
            values = struct.unpack(f"{len(words)}I", storage.read())
            for triangle in range(2):
                packed = struct.unpack("12f", struct.pack("12I", *values[h[27]+triangle*12:h[27]+(triangle+1)*12]))
                assert packed[:4] == (.25 - frame*16, .5, .75, 0), packed
                assert packed[4:11] == (1, 0, 0, 0, 0, 1, 0), packed
                for channel, srgb in enumerate((.8, .4, .2)):
                    baked = struct.unpack("f", struct.pack("I", values[offsets[0] + triangle*28 + 25 + channel]))[0]
                    assert isclose(baked, ((srgb+.055)/1.055)**2.4, rel_tol=1e-5)
                    if channel == 0: assert isclose(packed[11], baked*.5, rel_tol=1e-6)
            assert values[cursor:] == (0xDEADBEEF,) * 16
            proxy_count = values[7]
            counts = values[h[4]:h[4]+count]
            pairs = values[h[6]:h[6]+2*proxy_count]
            proxies, multiplicities = pairs[0::2], pairs[1::2]
            assert proxy_count == sum(counts) and 0 < proxy_count <= 12 * count
            assert all(proxies.count(i) == counts[i] for i in range(count))
            assert all(m == counts[light] for light, m in zip(proxies, multiplicities))
            assert set(values[h[22]:h[22]+4096]) == set(range(1, 89))
            for leaf in range(88):
                baked = struct.unpack("3f", struct.pack("3I", *values[h[21]+leaf*8+2:h[21]+leaf*8+5]))
                assert all(c > 0 and c < 100 for c in baked), baked
                assert isclose(baked[0] / baked[2], .3/.8, rel_tol=1e-5), baked
                maximum = struct.unpack("f", struct.pack("I", values[h[21]+leaf*8+5]))[0]
                assert maximum == max(baked)
            for tile in range(tiles_x * tiles_y):
                row = values[h[14]+128*tile:h[14]+128*(tile+1)]
                indices = [v & 0x7FFFFF for v in row]
                assert indices == sorted(indices)
                assert all(i < count for i in indices)
                assert all((v >> 23) == indices.count(i) for v, i in zip(row, indices))
            # Feed a coherent visible light, then check the next frame's local and global adaptation.
            feedback = []
            for i in range(pixels): feedback.extend((0x80000000 | 42, floats(10), floats(.5)))
            storage.write(struct.pack(f"{len(feedback)}I", *feedback), offset=h[11] * 4)
            if frame > 0: assert counts[42] / proxy_count > .65
        # A wide emitter's endpoint can land many cells away from its centroid; the catalog lists
        # it under that cell too. Exercise the actual complementary-MIS lookup, not a CPU copy.
        lookup = ctx.compute_shader(prefix + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    if (gl_LocalInvocationIndex != 0u) return;
    LuminaBounceHit hit;
    hit.blockMaterial = true; hit.position = vec3(7, .3, .5); hit.geometricNormal = vec3(0, 0, 1);
    float pdf;
    uint light = atHitLight(hit, vec3(7, .3, 2), pdf);
    results[0] = vec4(float(light), pdf, 0, 0);
    light = atHitLight(hit, vec3(7, .3, -1), pdf);
    results[1] = vec4(light == AT_NONE ? 1.0 : 0.0, pdf, 0, 0);
}
''')
        b = offsets[0]
        record = [0] * 28
        record[3] = 2 + 2 * 16
        for j, value in enumerate((.25, .25, .5)): record[4+j] = floats(value)
        record[8] = floats(8); record[13] = floats(8); record[15] = floats(32)
        storage.write(struct.pack("28I", *record), offset=b*4)
        # 16 heads (h[3] = 15), then (light + 1, next entry + 1) pairs: cell (7, 0, 0) -> entry 1 -> light 0.
        cell_hash = [0] * 18
        cell_hash[(7 * 73856093) & 15] = 1
        cell_hash[16] = 1
        storage.write(struct.pack("18I", *cell_hash), offset=h[2]*4)
        output = ctx.buffer(reserve=32)
        output.bind_to_storage_buffer(26)
        lookup["sceneData"].value = (0, 0, 0, width)
        lookup.run(); ctx.memory_barrier()
        result = struct.unpack("8f", output.read())
        light, pdf = result[:2]
        assert light == 89 and isclose(pdf, 2.25/32, rel_tol=1e-6), (light, pdf)
        assert result[4:] == (1.0, 0.0, 0.0, 0.0), result
        output.release()
        storage.release(); depth.release(); atlas.release(); materials.release()
    # Exercise the production equal-area maps, including seams, poles and both hemispheres.
    prefix = shader[:shader.index("shared uint scan[128];")]
    maps = ctx.compute_shader(prefix + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uvec2 p = gl_GlobalInvocationID.xy;
    if (any(greaterThanEqual(p, uvec2(128)))) return;
    vec2 uv = (vec2(p) + .5) / 128.0;
    vec3 d = atSquareToSphere(uv);
    results[(p.y * 128u + p.x) * 2u] = vec4(d, length(atSphereToSquare(d) - uv));
    results[(p.y * 128u + p.x) * 2u + 1u] = vec4(d * d, 0.0);
}
''')
    output = ctx.buffer(reserve=128*128*32)
    output.bind_to_storage_buffer(26)
    maps.run(group_x=16, group_y=16)
    ctx.memory_barrier()
    result = struct.unpack(f"{128*128*8}f", output.read())
    assert max(result[3::8]) < 2e-5
    for axis in range(3):
        assert abs(sum(result[axis::8]) / (128*128)) < 1e-5
        assert abs(sum(result[axis+4::8]) / (128*128) - 1/3) < 2e-4
    output.release()
    # Execute the production reservoir/direct-light code with a visibility-only stub.
    # A finite remaining path radius must not suppress distant lights at later vertices.
    direct = nee_at_gl43_source()
    stubs = r'''
#define LUMINA_TYNDALL_MEDIUM
const float LUMINA_WATER_SCATTERING = .005;
const vec3 LUMINA_WATER_ABSORPTION = vec3(0.035, 0.005, 0.001);
#define LUMINA_PROFILE_BEGIN(name)
#define LUMINA_PROFILE_END(stage, name)
#define LUMINA_PROFILE_SCOPE_BEGIN(name, scope)
#define LUMINA_PROFILE_SCOPE_END(stage, name, scope)
uniform vec4 traceParams;
struct LuminaSurface { vec3 albedo; float transmissionWeight; };
bool luminaExactDelta(LuminaSurface m) { return false; }
float luminaBsdfPdf(LuminaSurface m, vec3 n, vec3 wo, vec3 wi) { return max(dot(n, wi), 0.0) / AT_PI; }
vec3 luminaEvaluateBsdf(LuminaSurface m, vec3 n, vec3 wo, vec3 wi) { return m.albedo / AT_PI; }
vec3 luminaOffsetRayOrigin(vec3 p, vec3 n, vec3 d) { return p; }
vec3 luminaSampleSunDirection(vec3 d, float r, inout uint seed) { return d; }
vec3 luminaSunDiskRadiance(vec3 d, vec3 s, float a, float r) { return vec3(a); }
bool atVisibleThroughGlass(vec3 p, uint light, inout vec3 d, float reach, out vec3 tr, out int rays, out bool inGlass) { tr = vec3(1); rays = 1; inGlass = false; return true; }
bool atWaterExit(vec3 p, vec3 w, float reach, float ior, float below, vec3 d, out vec3 o, out float t, out vec3 tr) { return false; }
bool atVisible(vec3 p, vec3 d, float reach) { return true; }
bool luminaRayQueryNearestMaterial(vec3 p, vec3 d, float reach, float width, float spread, out LuminaBounceHit hit) { return false; }
vec3 luminaWaterBeerLambert(float d) { return vec3(1); }
vec3 luminaBeerLambert(vec3 color, float d) { return vec3(1); }
'''
    guides = (SHADERS / "include/surface_guides.glsl").read_text(encoding="utf-8")
    direct_program = ctx.compute_shader(prefix.replace('#define LUMINA_NEE_AT_PACK_SAMPLES', '') + guides + stubs + direct + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
vec3 sampleAtRadius(float radius, uint seed) {
    AtFeedback feedback = atEmptyFeedback();
    LuminaSurface material = LuminaSurface(vec3(1), 0.0);
    return atDirect(vec3(0), vec3(0,1,0), vec3(0,1,0), vec3(0,1,0), material, material,
        0, 0u, false, radius, false, false, 1.0, vec3(1), vec3(1), 1.0, feedback, seed);
}
void main() {
    uint i = gl_LocalInvocationIndex;
    vec3 full = sampleAtRadius(256.0, i + 17u);
    vec3 shortPath = sampleAtRadius(1.0, i + 17u);
    results[i] = vec4(full, length(full-shortPath));
    results[i + 64u] = vec4(shortPath, 0.0);
}
''')
    words = [0] * 128
    words[0] = 2; words[4] = 40; words[6] = 42; words[7] = 1; words[21] = 64
    words[41] = 1; words[42] = 1; words[43] = 1  # proxy (light, count) pair
    words[64] = (2 << 28) | (1 << 14) | 1
    words[69] = floats(1)
    storage = ctx.buffer(struct.pack("128I", *words))
    storage.bind_to_storage_buffer(25); storage.bind_to_storage_buffer(23)
    output = ctx.buffer(reserve=128*16); output.bind_to_storage_buffer(26)
    direct_program["traceParams"].value = (256, 4, 2, 1.5)
    direct_program["lightParams"].value = (1, 8, 65, floats(.005))
    direct_program["skyColor"].value = (.3, .5, .8, 0)
    direct_program["sunDirection"].value = (0, 1, 0, 1)
    direct_program.run(); ctx.memory_barrier()
    result = struct.unpack("512f", output.read())
    assert all(v > 0 for v in result[0::4]), result
    assert max(result[3::4]) == 0, result
    # A distant connection crosses the same air as the BSDF miss segment (the remaining radius), so the
    # MIS partners agree: a longer reach attenuates more, never less.
    density = .01
    packed_density = (floats(density) & 0xffffff00) | 32
    direct_program["samplingInfo"].value = (0, 0, packed_density, 0)
    direct_program.run(); ctx.memory_barrier()
    attenuated = struct.unpack("512f", output.read())
    for index in range(64):
        for channel in range(3):
            full = attenuated[index * 4 + channel]
            short = attenuated[(index + 64) * 4 + channel]
            assert 0.0 < full < short, (index, channel, full, short)
    output.release(); storage.release()
    # Execute the same FP32 accumulation used by the production integrator. Startup ignores
    # poisoned history, warmup does not modify it, and completed targets keep the last mean.
    accumulation = (SHADERS / "include/reference_accumulation.glsl").read_text(encoding="utf-8").replace("set = 0, ", "")
    accum_program = ctx.compute_shader("#version 430\nlayout(local_size_x = 1) in;\n"
        "uniform ivec4 samplingInfo; uniform vec4 sunDirection; uniform vec3 incoming;\n" + accumulation + r'''
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() { results[0] = vec4(referenceComplete() ? referenceMean[0].rgb : referenceRadiance(0u, incoming), 1); }
''')
    history = ctx.buffer(struct.pack("4f", float("nan"), float("nan"), float("nan"), 0))
    history.bind_to_storage_buffer(13)
    output = ctx.buffer(reserve=16)
    output.bind_to_storage_buffer(26)
    def accumulate(prior, sample, spp=1):
        accum_program["samplingInfo"].value = (0, 0, 0, prior)
        accum_program["sunDirection"].value = (0, 1, 0, spp)
        accum_program["incoming"].value = sample
        accum_program.run(); ctx.memory_barrier()
        return struct.unpack("4f", output.read())[:3]
    assert accumulate(0, (100000, 2, 3)) == (100000, 2, 3)
    assert accumulate(-1, (9, 9, 9)) == (9, 9, 9)
    assert accumulate(1, (0, 4, 5)) == (50000, 3, 4)
    assert accumulate(2, (0, 0, 0), 0) == (50000, 3, 4)
    assert accumulate(0, (1, 1, 1)) == (1, 1, 1)
    output.release(); history.release()

    def expand(file):
        text = file.read_text(encoding="utf-8")
        return re.sub(r'#include "([^"]+)"', lambda m: expand(file.parent / m[1]), text)
    bsdf = expand(SHADERS / "include/bsdf.glsl").replace("set = 0, ", "")
    bsdf_test = ctx.compute_shader("#version 430\n" + bsdf + r'''
layout(local_size_x = 64) in;
layout(std430, binding = 26) buffer Results { vec4 results[]; };
void main() {
    uint i = gl_GlobalInvocationID.x;
    uint seed = luminaWangHash(i + 1u);
    LuminaSurface m = luminaSurfaceFromPrimary(vec3(.5), vec3(0), 1.0, 1.0);
    vec3 n = vec3(0, 0, 1);
    LuminaBsdfSample s = luminaSampleBsdf(m, n, n, seed);
    results[i * 3u] = vec4(s.f * max(dot(n, s.direction), 0.0) / s.pdf, 0.0);
    m.diffuseWeight = 0.0;
    s = luminaSampleBsdf(m, n, n, seed);
    results[i * 3u + 1u] = vec4(s.pdf, luminaBsdfPdf(m, n, n, n), 0, 0);
    m.specularF0 = vec3(.9); m.linearRoughness = .25;
    s = luminaSampleBsdf(m, n, n, seed);
    vec3 thp = s.pdf > 0.0 ? s.f * max(dot(n, s.direction), 0.0) / s.pdf : vec3(0);
    results[i * 3u + 2u] = vec4(thp, s.pdf > 0.0 ? abs(s.pdf - luminaBsdfPdf(m, n, n, s.direction)) : 0.0);
}
''')
    output = ctx.buffer(reserve=4096*48)
    output.bind_to_storage_buffer(26)
    bsdf_test.run(group_x=64)
    ctx.memory_barrier()
    result = struct.unpack(f"{4096*12}f", output.read())
    for i in range(4096):
        assert all(abs(v - .5) < 1e-5 for v in result[i*12:i*12+3])
        assert result[i*12+4:i*12+6] == (0.0, 0.0) # exhausted diffuse continuation has no MIS competitor
        assert result[i*12+11] < 1e-5
    energy = sum(result[8::12]) / 4096
    assert .6 < energy <= 1.0
    output.release()
    water_connection_gpu_checks(ctx)
    from nee_at_glass import gpu_checks as glass_gpu_checks
    glass_gpu_checks(ctx)
    print(f"Production NEE-AT GPU proxy/feedback/tile/environment and BSDF checks passed on {ctx.info['GL_RENDERER']}")


# Catch unresolved GPU-harness includes even during CPU-only runs.
nee_at_gl43_source()
preparation_scaling_checks()
from nee_at_glass import cpu_checks as glass_cpu_checks
glass_cpu_checks()
guide_and_prefix_checks()
water_boundary_regressions()
planar_optics_checks()
estimator_checks()
if "--gpu" in sys.argv:
    gpu_checks()
