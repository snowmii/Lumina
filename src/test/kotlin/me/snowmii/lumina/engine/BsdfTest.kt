package me.snowmii.lumina.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BsdfTest {
    private val normal = Bsdf.Vec3(0f, 1f, 0f)
    private val outgoing = Bsdf.Vec3(0f, 1f, 0f).normalized()

    private fun diffuseOnly(albedo: Float = 0.8f) = Bsdf.Surface(
        diffuseAlbedo = Bsdf.Vec3(albedo, albedo, albedo),
        specularF0 = Bsdf.Vec3(0f, 0f, 0f),
        linearRoughness = 1f,
        diffuseWeight = 1f,
    )

    @Test
    fun translucentColorUsesTextureAlphaWithoutWashingOut() {
        val color = Bsdf.Vec3(0.2f, 0.6f, 1f)

        assertEquals(Bsdf.Vec3(1f, 1f, 1f), Bsdf.translucentTransmittance(color, 0f))
        assertEquals(Bsdf.Vec3(0.6f, 0.8f, 1f), Bsdf.translucentTransmittance(color, 0.25f))
        assertEquals(color, Bsdf.translucentTransmittance(color, 1f))
    }

    @Test
    fun f0ZeroReducesToLambert() {
        val material = diffuseOnly()
        val incoming = Bsdf.Vec3(0.3f, 0.8f, 0.2f).normalized()
        val f = Bsdf.evaluate(material, normal, outgoing, incoming)
        val expected = material.diffuseAlbedo * (1f / Math.PI.toFloat())
        assertEquals(expected.x, f.x, 1e-5f)
        assertEquals(expected.y, f.y, 1e-5f)
        assertEquals(expected.z, f.z, 1e-5f)
    }

    @Test
    fun diffuseOnlyThroughputMatchesAlbedo() {
        val material = diffuseOnly(0.65f)
        val seed = uintArrayOf(0xA17u)
        var matched = 0
        repeat(64) {
            val sample = Bsdf.sample(material, normal, outgoing, seed)
            if (sample.pdf <= 0f) return@repeat
            val weight = Bsdf.throughputWeight(sample, normal)
            assertTrue(weight.isFinite())
            assertEquals(material.diffuseAlbedo.x, weight.x, 1e-4f)
            assertEquals(material.diffuseAlbedo.y, weight.y, 1e-4f)
            assertEquals(material.diffuseAlbedo.z, weight.z, 1e-4f)
            matched++
        }
        assertTrue(matched > 32)
    }

    @Test
    fun zeroRoughnessMirrorIsDeterministic() {
        val material = Bsdf.Surface(
            diffuseAlbedo = Bsdf.Vec3(0f, 0f, 0f),
            specularF0 = Bsdf.Vec3(1f, 1f, 1f),
            linearRoughness = 0f,
            // Primary G-buffer already applies metallic diffuse weight to albedo.
            diffuseWeight = 1f,
        )
        val view = Bsdf.Vec3(0.4f, 0.8f, 0.2f).normalized()
        val expected = Bsdf.Vec3(-view.x, view.y, -view.z)
        val seed = uintArrayOf(7u)
        repeat(32) {
            val sample = Bsdf.sample(material, normal, view, seed)
            assertEquals(expected.x, sample.direction.x, 1e-6f)
            assertEquals(expected.y, sample.direction.y, 1e-6f)
            assertEquals(expected.z, sample.direction.z, 1e-6f)
            val weight = Bsdf.throughputWeight(sample, normal)
            assertEquals(1f, weight.x, 1e-6f)
            assertEquals(1f, weight.y, 1e-6f)
            assertEquals(1f, weight.z, 1e-6f)
        }
    }

    @Test
    fun acceptedSamplesHavePositivePdfAndFiniteF() {
        val material = Bsdf.Surface(
            diffuseAlbedo = Bsdf.Vec3(0.4f, 0.3f, 0.2f),
            specularF0 = Bsdf.Vec3(0.8f, 0.8f, 0.8f),
            linearRoughness = 0.2f,
            diffuseWeight = 1f,
        )
        val seed = uintArrayOf(1u)
        var accepted = 0
        repeat(128) {
            val sample = Bsdf.sample(material, normal, outgoing, seed)
            if (sample.pdf <= 0f) return@repeat
            assertTrue(sample.f.isFinite())
            assertTrue(sample.pdf > 0f)
            assertTrue(sample.direction.dot(normal) > 0f)
            accepted++
        }
        assertTrue(accepted > 64)
    }

    @Test
    fun roughnessLimitsStayFinite() {
        val incoming = Bsdf.Vec3(0.2f, 0.9f, 0.1f).normalized()
        for (roughness in floatArrayOf(0f, 0.045f, 0.5f, 1f, 2f)) {
            val material = Bsdf.Surface(
                diffuseAlbedo = Bsdf.Vec3(0.5f, 0.5f, 0.5f),
                specularF0 = Bsdf.Vec3(0.9f, 0.9f, 0.9f),
                linearRoughness = roughness,
                diffuseWeight = 1f,
            )
            val f = Bsdf.evaluate(material, normal, outgoing, incoming)
            assertTrue(f.isFinite(), "roughness=$roughness")
        }
    }

    @Test
    fun rougherLobeBroadensSpecularResponse() {
        val view = Bsdf.Vec3(0.4f, 0.8f, 0f).normalized()
        val mirror = Bsdf.Vec3(-0.4f, 0.8f, 0f).normalized()
        val offMirror = Bsdf.Vec3(0.1f, 0.8f, 0.4f).normalized()
        fun ratio(roughness: Float): Float {
            val material = Bsdf.Surface(
                diffuseAlbedo = Bsdf.Vec3(0f, 0f, 0f),
                specularF0 = Bsdf.Vec3(1f, 1f, 1f),
                linearRoughness = roughness,
                diffuseWeight = 0f,
            )
            val peak = Bsdf.evaluate(material, normal, view, mirror).luminance()
            val side = Bsdf.evaluate(material, normal, view, offMirror).luminance()
            return side / max(peak, 1e-8f)
        }
        assertTrue(ratio(0.05f) < ratio(0.6f))
    }

    @Test
    fun approximateWhiteFurnaceEnergyUnderBound() {
        val material = Bsdf.Surface(
            diffuseAlbedo = Bsdf.Vec3(1f, 1f, 1f),
            specularF0 = Bsdf.Vec3(1f, 1f, 1f),
            linearRoughness = 0.35f,
            diffuseWeight = 1f,
        )
        val seed = uintArrayOf(42u)
        var sum = 0f
        var count = 0
        repeat(512) {
            val sample = Bsdf.sample(material, normal, outgoing, seed)
            if (sample.pdf <= 0f) return@repeat
            val cosTheta = max(normal.dot(sample.direction), 0f)
            sum += sample.f.luminance() * cosTheta / sample.pdf
            count++
        }
        assertTrue(count > 256)
        val mean = sum / count
        // Loose white-furnace bound: mixture should not explode above ~2 on average.
        assertTrue(mean in 0.25f..2.5f, "mean=$mean")
        assertTrue(abs(mean - 1f) < 1.5f)
    }

    @Test
    fun captureRevisionUsesCurrentAttributeStride() {
        val stride = SceneAcceleration.NON_OPAQUE_ATTR_FLOATS
        val attrs = FloatArray(stride * 2) { it.toFloat() }
        stampTriangleRevisions(attrs, 42)
        assertEquals(42f, attrs[18])
        assertEquals(42f, attrs[stride + 18])
        assertEquals(15f, attrs[15])
        assertEquals((stride + 15).toFloat(), attrs[stride + 15])
    }

    @Test
    fun triangleAttrsPackNormalAndTangent() {
        val attrs = FloatArray(SceneAcceleration.NON_OPAQUE_ATTR_FLOATS)
        writeTriangleAttrs(
            attrs, 0,
            translucent = 0f,
            emissionLevel = 7f,
            u0 = 0f, v0 = 0f,
            u1 = 1f, v1 = 0f,
            u2 = 0f, v2 = 1f,
            p0x = 0f, p0y = 0f, p0z = 0f,
            p1x = 1f, p1y = 0f, p1z = 0f,
            p2x = 0f, p2y = 0f, p2z = 1f,
            tintR = 0.2f, tintG = 0.7f, tintB = 0.1f,
        )
        assertEquals(7f, attrs[1])
        assertEquals(0f, attrs[8], 1e-5f)
        assertEquals(-1f, attrs[9], 1e-5f)
        assertEquals(0f, attrs[10], 1e-5f)
        val tLen = sqrt(attrs[11] * attrs[11] + attrs[12] * attrs[12] + attrs[13] * attrs[13])
        assertEquals(1f, tLen, 1e-4f)
        assertTrue(abs(attrs[14]) == 1f)
        assertEquals(0.2f, attrs[15])
        assertEquals(0.7f, attrs[16])
        assertEquals(0.1f, attrs[17])
    }
}
