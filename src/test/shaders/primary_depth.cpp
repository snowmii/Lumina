// From an MSVC developer prompt:
// cl /nologo /EHsc /Febuild/primary_depth.exe /Fobuild/primary_depth.obj src/test/shaders/primary_depth.cpp
// build/primary_depth.exe
#include <algorithm>
#include <cassert>
#include <cmath>
#include <limits>
using std::abs;
using std::max;

// Execute the production scalar GLSL predicate directly, without a translated copy.
#include "../../main/resources/assets/lumina/shaders/include/primary_depth.glsl"

int main() {
    for (float depth : {1.0f, 0.5f, 0.01f, 0.00001f}) {
        assert(luminaPrimaryDepthMatches(depth, depth));
        assert(luminaPrimaryDepthMatches(depth, std::nextafter(depth, 0.0f)));
        // Reject both foreground-over-terrain and glass-over-opaque depth disagreement.
        assert(!luminaPrimaryDepthMatches(depth, depth * 0.99f));
        assert(!luminaPrimaryDepthMatches(depth * 0.99f, depth));
        assert(!luminaPrimaryDepthMatches(0.0f, depth));
        assert(!luminaPrimaryDepthMatches(depth, 0.0f));
    }
    for (float invalid : {0.0f, -1.0f, 1.1f, std::numeric_limits<float>::infinity(),
                          std::numeric_limits<float>::quiet_NaN()}) {
        assert(!luminaPrimaryDepthMatches(invalid, invalid));
        assert(!luminaPrimaryDepthMatches(0.5f, invalid));
        assert(!luminaPrimaryDepthMatches(invalid, 0.5f));
    }
}
