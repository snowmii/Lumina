package me.snowmii.lumina.frame

import net.minecraft.SharedConstants

class RainWetness {
    private var value = 0f
    private var lastGameTick = Long.MIN_VALUE

    fun reset() {
        value = 0f
        lastGameTick = Long.MIN_VALUE
    }

    fun update(rainLevel: Float, gameTick: Long, wettingSeconds: Float, dryingSeconds: Float): Float {
        val target = rainLevel.coerceIn(0f, 1f)
        val ticks = if (lastGameTick == Long.MIN_VALUE) 0L else (gameTick - lastGameTick).coerceAtLeast(0L)
        lastGameTick = gameTick
        val seconds = ticks.toFloat() / SharedConstants.TICKS_PER_SECOND
        value = if (target > value) {
            minOf(target, value + seconds / wettingSeconds)
        } else {
            maxOf(target, value - seconds / dryingSeconds)
        }
        return value
    }
}
