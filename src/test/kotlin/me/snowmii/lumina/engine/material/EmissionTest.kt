package me.snowmii.lumina.engine.material

import me.snowmii.lumina.engine.material.labpbr.EMISSION_AUTHORED_MAX
import me.snowmii.lumina.engine.material.labpbr.EMISSION_UNMAPPED
import net.minecraft.util.LightCoordsUtil
import kotlin.test.Test
import kotlin.test.assertEquals

class EmissionTest {
    @Test
    fun vertexLightPackAndUnpackRoundTripLowFourBitsAndPreserveRest() {
        val base = 0x00F0_00A0
        for (level in 0..Emission.MAX_BLOCK_LIGHT) {
            val packed = Emission.packVertexLight(base, level)
            assertEquals(base and Emission.VERTEX_LIGHT_MASK.inv(), packed and Emission.VERTEX_LIGHT_MASK.inv())
            assertEquals(level, Emission.unpackVertexLight(packed.toShort()))
        }
        assertEquals(Emission.MAX_BLOCK_LIGHT, Emission.unpackVertexLight(Emission.packVertexLight(base, 99).toShort()))
        assertEquals(0, Emission.unpackVertexLight(Emission.packVertexLight(base, -5).toShort()))
    }

    @Test
    fun lightNormalizationMapsBlockAndSmoothRangesToUnitInterval() {
        assertEquals(0f, Emission.normalizeBlockLight(0))
        assertEquals(1f, Emission.normalizeBlockLight(Emission.MAX_BLOCK_LIGHT))
        assertEquals(0f, Emission.normalizeSmoothBlockLight(LightCoordsUtil.pack(0, 15)))
        assertEquals(1f, Emission.normalizeSmoothBlockLight(LightCoordsUtil.FULL_BRIGHT))
        assertEquals(0.5f, Emission.normalizeSmoothBlockLight(120))
    }

    @Test
    fun shaderAtlasByteContractMatchesKotlin() {
        val glsl = checkNotNull(javaClass.getResource("/assets/lumina/shaders/include/emission.glsl")).readText()
        fun constant(name: String) = Regex("const float $name = ([0-9.]+);").find(glsl)!!.groupValues[1].toFloat()
        assertEquals(EMISSION_AUTHORED_MAX.toFloat(), constant("LUMINA_EMISSION_AUTHORED_MAX"))
        assertEquals(EMISSION_UNMAPPED.toFloat(), constant("LUMINA_EMISSION_UNMAPPED"))
    }
}
