package me.snowmii.lumina.frame

import me.snowmii.lumina.session.RainWetness
import net.minecraft.SharedConstants
import kotlin.test.Test
import kotlin.test.assertEquals

class RainWetnessTest {
    private fun RainWetness.runFor(rainLevel: Float, seconds: Int, startSecond: Int): Float =
        (startSecond..startSecond + seconds).map {
            update(rainLevel, it.toLong() * SharedConstants.TICKS_PER_SECOND, 300f, 600f)
        }.last()

    @Test
    fun reachesFullWetnessWithinWetTimeAndDriesWithinDryTime() {
        val wetness = RainWetness()
        assertEquals(1f, wetness.runFor(1f, 300, 0), 1e-4f)
        assertEquals(0f, wetness.runFor(0f, 600, 300), 1e-4f)
    }

    @Test
    fun pausedGameTimeDoesNotChangeWetness() {
        val wetness = RainWetness()
        repeat(1000) { assertEquals(0f, wetness.update(1f, 100L, 300f, 600f)) }
    }
}
