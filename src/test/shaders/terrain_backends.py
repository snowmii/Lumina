"""Compile the actual terrain adapters, including vanilla separate/indirect and alpha variants.

Usage: python terrain_backends.py --minecraft <client.jar> --sodium <sodium.jar> --glslc <glslc>
"""
import argparse
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--minecraft", type=Path)
parser.add_argument("--sodium", type=Path)
parser.add_argument("--glslc")
parser.add_argument("--check-only", action="store_true", help="check skylight wiring without compiling variants")
args = parser.parse_args()
root = Path(__file__).resolve().parents[3]
assets = root / "src/main/resources/assets"

vanilla_vertex = (assets / "lumina/shaders/core/vanilla_terrain.vsh").read_text(encoding="utf-8")
sodium_vertex = (assets / "lumina/shaders/core/sodium_terrain.vsh").read_text(encoding="utf-8")
vanilla_fragment = (assets / "lumina/shaders/core/vanilla_terrain.fsh").read_text(encoding="utf-8")
sodium_fragment = (assets / "lumina/shaders/core/sodium_terrain.fsh").read_text(encoding="utf-8")
terrain_surface = (assets / "lumina/shaders/include/terrain_surface.glsl").read_text(encoding="utf-8")
block_vertex = (assets / "minecraft/shaders/core/block.vsh").read_text(encoding="utf-8")
block_fragment = (assets / "minecraft/shaders/core/block.fsh").read_text(encoding="utf-8")
assert "(UV2.y >> 4) & 15" in vanilla_vertex
assert "(UV2.y >> 4) & 15" in block_vertex
assert "(a_LightAndData.y >> 4u) & 15u" in sodium_vertex
assert all("location = 11" in source and "luminaSkyExposure" in source for source in (
    vanilla_vertex, sodium_vertex, vanilla_fragment, sodium_fragment
))
assert "location = 11" in block_vertex and "luminaSkyExposure" in block_vertex
assert "location = 11" in block_fragment and "luminaSkyExposure" in block_fragment
assert "layerMarker + 0.25 * clamp(skyExposure, 0.0, 1.0)" in terrain_surface
assert "uv, vanillaEmissionLevel, 0.5" in terrain_surface
assert "luminaVanillaEmission, luminaSkyExposure" in block_fragment
terrain_fragment = (assets / "lumina/shaders/include/terrain_fragment.glsl").read_text(encoding="utf-8")
for source in (vanilla_vertex, sodium_vertex, vanilla_fragment, sodium_fragment):
    assert "location = 13" in source and "luminaThinSheet" in source and "luminaUniformGlow" not in source
assert "uniformGlow" not in terrain_fragment and "uniformGlow" not in terrain_surface
assert "_material_params >> 7u" in sodium_vertex and "UV2.y & 1" in vanilla_vertex
if args.check_only:
    print("Skylight transport wiring checks passed")
    raise SystemExit(0)
if not args.minecraft or not args.sodium or not args.glslc:
    parser.error("--minecraft, --sodium and --glslc required unless --check-only is set")

with zipfile.ZipFile(args.minecraft) as minecraft, zipfile.ZipFile(args.sodium) as sodium:
    def resource(namespace, name):
        path = f"assets/{namespace}/shaders/include/{name}"
        local = root / "src/main/resources" / path
        if local.exists():
            return local.read_text(encoding="utf-8")
        archive = sodium if namespace == "sodium" else minecraft
        return archive.read(path).decode()

    def expand(source):
        def include(match):
            namespace, name = match.group(1).split(":", 1)
            return expand(resource(namespace, name))
        return re.sub(r"^\s*#include\s+<([^>]+)>\s*$", include, source, flags=re.M)

    variants = [
        ("vanilla_terrain", []),
        ("vanilla_terrain", ["MULTIDRAW_TERRAIN"]),
        ("vanilla_terrain", ["MULTIDRAW_TERRAIN", "ALPHA_CUTOUT=0.5"]),
        ("vanilla_terrain", ["LUMINA_TRANSLUCENT_LAYER", "ALPHA_CUTOUT=0.1"]),
        ("vanilla_terrain", ["MULTIDRAW_TERRAIN", "LUMINA_TRANSLUCENT_LAYER", "ALPHA_CUTOUT=0.1"]),
        ("sodium_terrain", []),
        ("sodium_terrain", ["ALPHA_CUTOUT=0.5"]),
        ("sodium_terrain", ["LUMINA_TRANSLUCENT_LAYER", "ALPHA_CUTOUT=0.1"]),
    ]
    test_directory = root / "build/terrain-shader-tests"
    test_directory.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="terrain-shaders-", dir=test_directory) as directory:
        scratch = Path(directory)
        for index, (backend, defines) in enumerate(variants):
            for extension, stage in [("vsh", "vertex"), ("fsh", "fragment")]:
                source = (assets / f"lumina/shaders/core/{backend}.{extension}").read_text(encoding="utf-8")
                source = expand(source).replace("#version 330", "#version 450", 1)
                expanded = scratch / f"{index}.{extension}"
                expanded.write_text(source, encoding="utf-8")
                subprocess.run([
                    args.glslc, "--target-env=opengl", "-fauto-map-locations", "-fauto-bind-uniforms",
                    f"-fshader-stage={stage}", "-DLUMINA_NORMALS",
                    *(["-DUSE_VERTEX_COMPRESSION"] if backend == "sodium_terrain" else []),
                    *[f"-D{define}" for define in defines], str(expanded),
                    "-o", str(scratch / f"{index}-{extension}.spv"),
                ], check=True)
        print(f"Compiled {len(variants) * 2} terrain shader variants")
        for backend in ("block", "entity", "item"):
            for alpha_only in (False, True):
                source = (assets / f"minecraft/shaders/core/{backend}.fsh").read_text(encoding="utf-8")
                expanded = scratch / f"{backend}-{alpha_only}.fsh"
                expanded.write_text(expand(source).replace("#version 330", "#version 450", 1), encoding="utf-8")
                subprocess.run([
                    args.glslc, "--target-env=opengl", "-fauto-map-locations", "-fauto-bind-uniforms",
                    "-fshader-stage=fragment", "-DLUMINA_NORMALS", "-DALPHA_CUTOUT=0.1",
                    *(["-DOIT_ALPHA_ONLY"] if alpha_only else []), str(expanded),
                    "-o", str(scratch / f"{backend}-{alpha_only}.spv"),
                ], check=True)
        print("Compiled 6 dynamic raster guide/alpha-only shader variants")
