package me.snowmii.lumina.vk

class GpuRingArena(private val context: VulkanContext, capacity: Long, usage: Int) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val buffer = DeviceBuffer.createDeviceLocal(device, context.requireVkPhysicalDevice(), capacity, usage, true)
    private val ring = TokenRingAllocator(buffer.size())
    private val baseAddress = buffer.deviceAddress(device)

    fun allocate(size: Long, alignment: Long): BufferRange {
        ring.reclaim(context.completedToken())
        val range = ring.allocate(size, alignment)
        return BufferRange(buffer, range.offset, range.size)
    }

    fun deviceAddress(range: BufferRange): Long = baseAddress + range.offset

    fun seal(token: GpuCompletionToken) {
        if (ring.hasPending()) ring.seal(token)
    }

    fun abortPending() = ring.abortPending()

    fun reclaim(completed: GpuCompletionToken) = ring.reclaim(completed)

    fun liveBytes(): Long = ring.liveBytes()

    override fun close() {
        ring.reclaim(context.completedToken())
        check(ring.isEmpty()) { "Ring arena still has in-flight ranges" }
        buffer.destroy(device)
    }
}
