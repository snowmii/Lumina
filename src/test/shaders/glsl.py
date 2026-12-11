"""Production GLSL ported to the GL 4.3 context the shader tests run on.

Tests bind the bindless texture table as `uniform sampler2D textures[N]`.
"""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[3]
SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
INCLUDE = SHADERS / "include"

try:
    import moderngl
except ImportError:
    sys.path[:0] = [str(ROOT / "build/nee-at-test-python"), str(ROOT / "build/sky-test-python")]
    import moderngl

BINDLESS = r"sampler2D\(textures\[nonuniformEXT\((\w+)\)\], tracerTextureSampler\)"
GL_PORT = (
    (r"set\s*=\s*\d+,\s*", ""),
    (r"layout\(binding = (\d+)\) uniform (\w+) \{", r"layout(std140, binding = \1) uniform \2 {"),
    (r"#version 4\d0", "#version 430"),
    (r"#extension GL_EXT_ray_query : require\n", ""),
    (r"\b0ul\b", "0u"),
    (r"nonuniformEXT\(" + BINDLESS + r"\)", r"textures[\1]"),
    (BINDLESS, r"textures[\1]"),
)


def port(source):
    for pattern, replacement in GL_PORT:
        source = re.sub(pattern, replacement, source)
    return source


def expand(path, seen=None):
    seen = set() if seen is None else seen
    if path in seen:
        return ""
    seen.add(path)

    def include(match):
        local = path.parent / match[1]
        return expand(local if local.exists() else INCLUDE / match[1], seen)

    return re.sub(r'#include "([^"]+)"', include, path.read_text(encoding="utf-8"))


def load(name, root=SHADERS, includes=True):
    path = root / name
    return port(expand(path) if includes else path.read_text(encoding="utf-8"))


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end + 1]
