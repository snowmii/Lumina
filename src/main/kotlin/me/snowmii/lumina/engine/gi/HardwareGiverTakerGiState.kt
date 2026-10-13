package me.snowmii.lumina.engine.gi

import me.snowmii.vklib.api.VulkanContext

/** Shared reconstruction scratch, cached sky and RR history rejection. */
class HardwareGiverTakerGiState(context: VulkanContext) : AutoCloseable {
    internal val takerBuffers = TakerWavefrontBuffers(context)
    internal val skyCache = GpuSkyCache(context)
    internal val rrDisocclusion = RrDisocclusion(context)

    fun invalidate() {
        skyCache.invalidate()
        rrDisocclusion.invalidate()
    }

    override fun close() {
        rrDisocclusion.close()
        skyCache.close()
        takerBuffers.close()
    }
}
