package me.snowmii.lumina.frame

private const val MAX_STEP_SECONDS = 1f

class RainWetness {
    var value = 0f
        private set
    private var lastNanos = Long.MIN_VALUE

    fun update(rainLevel: Float, nowNanos: Long, wettingSeconds: Float, dryingSeconds: Float): Float {
        val target = rainLevel.coerceIn(0f, 1f)
        val seconds = if (lastNanos == Long.MIN_VALUE) 0f else ((nowNanos - lastNanos) / 1e9f).coerceIn(0f, MAX_STEP_SECONDS)
        lastNanos = nowNanos
        value = if (target > value) {
            minOf(target, value + seconds / wettingSeconds)
        } else {
            maxOf(target, value - seconds / dryingSeconds)
        }
        return value
    }
}
