package me.snowmii.lumina.frame

import net.minecraft.SharedConstants
import kotlin.test.Test
import kotlin.test.assertEquals

class RainWetnessTest {
    private fun RainWetness.runFor(rainLevel: Float, seconds: Int, startSecond: Int): Float {
        var result = value
        for (second in startSecond..startSecond + seconds) {
            result = update(rainLevel, second.toLong() * SharedConstants.TICKS_PER_SECOND, 300f, 600f)
        }
        return result
    }

    @Test
    fun wetsInFiveMinutesAndDriesInTenMinutes() {
        val wetness = RainWetness()
        assertEquals(0.5f, wetness.runFor(1f, 150, 0), 1e-4f)
        assertEquals(1f, wetness.runFor(1f, 150, 150), 1e-4f)
        assertEquals(0.5f, wetness.runFor(0f, 300, 300), 1e-4f)
        assertEquals(0f, wetness.runFor(0f, 300, 600), 1e-4f)
    }

    @Test
    fun pausedGameTimeDoesNotChangeWetness() {
        val wetness = RainWetness()
        wetness.update(1f, 100L, 300f, 600f)
        repeat(1000) { wetness.update(1f, 100L, 300f, 600f) }
        assertEquals(0f, wetness.value)
    }
}
