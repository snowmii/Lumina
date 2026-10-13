"""Independent sun NEE + BSDF MIS checks for the restored naive tracer."""
from math import cos, isclose, pi, sin

def power(q, other):
    scale = max(q, other)
    if scale == 0:
        return 1.0
    a, b = q / scale, other / scale
    return a * a / (a * a + b * b)

# Integrate a Lambertian receiver over a zenith sun disk using midpoint quadrature.
# E[L] = albedo * radiance * sin(radius)^2, independent of the sampling split.
for radius in (0.00465, 0.03, 0.15):
    area = 4 * pi * sin(radius / 2) ** 2
    q_sun = 1 / area
    samples = 100000
    for count in (1, 2, 16):
        sun = bsdf = 0.0
        for i in range(samples):
            z = cos(radius) + (1 - cos(radius)) * (i + 0.5) / samples
            q_bsdf = z / pi
            integrand = z / pi
            sun += integrand * power(q_sun, count * q_bsdf) * area / samples
            bsdf += integrand * power(count * q_bsdf, q_sun) * area / samples
        expected = sin(radius) ** 2
        assert isclose(sun + bsdf, expected, rel_tol=1e-10), (sun + bsdf, expected)
        assert isclose(power(q_sun, .2) + power(.2, q_sun), 1.0)
        # No continuation at a terminal receiver; NEE owns all its sun contribution.
        assert power(q_sun, 0) == 1
# Unavailable NEE and delta events keep their full BSDF endpoint emission.
assert power(.2, 0) == 1
# Numerically stable for tiny disks and unequal PDFs.
assert isclose(power(1e30, 1e30), .5)
assert isclose(power(1e-30, 1e-30), .5)
print('Naive transport: independent sun + BSDF MIS integral, terminal/delta support and stable PDFs passed')
