package me.snowmii.lumina.frame

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TonemapOperatorTest {

    @Test
    fun testOperatorOrdinalsMatchShaderSwitch() {
        assertEquals(0, TonemapOperator.ACES.ordinal)
        assertEquals(1, TonemapOperator.REINHARD.ordinal)
        assertEquals(2, TonemapOperator.REINHARD_MODIFIED.ordinal)
        assertEquals(3, TonemapOperator.HABLE_UC2.ordinal)
        assertEquals(4, TonemapOperator.HEJI_HABLE_ALU.ordinal)
        assertEquals(5, TonemapOperator.KHRONOS_PBR_NEUTRAL.ordinal)
        assertEquals(6, TonemapOperator.AGX.ordinal)
        assertEquals(7, TonemapOperator.LINEAR.ordinal)
    }

    @Test
    fun testLookupById() {
        assertEquals(TonemapOperator.ACES, TonemapOperator.byId("aces"))
        assertEquals(TonemapOperator.ACES, TonemapOperator.byId("ACES"))
        assertEquals(TonemapOperator.REINHARD, TonemapOperator.byId("reinhard"))
        assertEquals(TonemapOperator.REINHARD_MODIFIED, TonemapOperator.byId("reinhard_modified"))
        assertEquals(TonemapOperator.HABLE_UC2, TonemapOperator.byId("hable_uc2"))
        assertEquals(TonemapOperator.HEJI_HABLE_ALU, TonemapOperator.byId("heji_hable_alu"))
        assertEquals(TonemapOperator.KHRONOS_PBR_NEUTRAL, TonemapOperator.byId("khronos_neutral"))
        assertEquals(TonemapOperator.AGX, TonemapOperator.byId("agx"))
        assertEquals(TonemapOperator.LINEAR, TonemapOperator.byId("linear"))
        assertEquals(TonemapOperator.ACES, TonemapOperator.byId("unknown"))
        assertEquals(TonemapOperator.ACES, TonemapOperator.byId(null))
    }

    @Test
    fun testReinhardInversionRoundTrip() {
        val testValues = floatArrayOf(0.01f, 0.1f, 0.25f, 0.5f, 0.8f, 0.95f)
        for (y in testValues) {
            val x = (y / (1f - y)) / 1.3f
            val scaledX = 1.3f * x
            val yPrime = scaledX / (1f + scaledX)
            assertEquals(y, yPrime, 1e-5f, "Reinhard round-trip failed for y=$y")
        }
    }

    @Test
    fun testReinhardModifiedInversionRoundTrip() {
        val w = 3.5f
        val invW2 = 1.0f / (w * w)
        val testValues = floatArrayOf(0.01f, 0.1f, 0.25f, 0.5f, 0.8f, 0.95f)
        for (y in testValues) {
            val b = 1.0f - y
            val discr = b * b + 4.0f * invW2 * y
            val scaledX = (-b + sqrt(discr)) / (2.0f * invW2)
            val x = scaledX / 1.3f
            assertTrue(x >= 0f)
            val sx = 1.3f * x
            val yPrime = (sx * (1.0f + sx * invW2)) / (1.0f + sx)
            assertEquals(y, yPrime, 1e-4f, "Extended Reinhard round-trip failed for y=$y")
        }
    }

    @Test
    fun testKhronosNeutralInversionRoundTrip() {
        val startCompression = 0.76f
        val d = 0.24f
        val testValues = floatArrayOf(0.1f, 0.5f, 0.75f, 0.85f, 0.95f, 0.99f)
        for (y in testValues) {
            val x = if (y < startCompression) y else (d * d) / (1f - y) - d + startCompression
            val yPrime = if (x < startCompression) x else 1f - (d * d) / (x + d - startCompression)
            assertEquals(y, yPrime, 1e-5f, "Khronos Neutral round-trip failed for y=$y")
        }
    }

    @Test
    fun testLinearInversionRoundTrip() {
        val testValues = floatArrayOf(0.0f, 0.18f, 0.5f, 1.0f)
        for (y in testValues) {
            val x = y
            val yPrime = x.coerceIn(0.0f, 1.0f)
            assertEquals(y, yPrime, 1e-6f)
        }
    }
}
