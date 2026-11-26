package me.snowmii.lumina.vk

class FrameArena(private val create: (Long) -> DeviceBuffer, private val base: (DeviceBuffer) -> Long) : AutoCloseable {
    class Range(val buffer: DeviceBuffer, val offset: Long, val size: Long, val address: Long)

    private class Block(val buffer: DeviceBuffer, val base: Long) {
        var head = 0L
        var token: GpuCompletionToken? = null
    }

    private val open = ArrayList<Block>()
    private val sealed = ArrayDeque<Block>()
    private val free = ArrayList<Block>()
    private var footprint = 0L

    fun allocate(size: Long, alignment: Long): Range {
        require(size > 0L && alignment > 0L && alignment and (alignment - 1L) == 0L)
        footprint += size
        val block = open.lastOrNull()?.takeIf { fits(it, size, alignment) } ?: take(size + alignment - 1L)
        val address = VulkanMemory.alignUp(block.base + block.head, alignment)
        val offset = address - block.base
        block.head = offset + size
        return Range(block.buffer, offset, size, address)
    }

    fun seal(token: GpuCompletionToken) {
        for (block in open) block.token = token
        sealed.addAll(open)
        open.clear()
        footprint = 0L
    }

    fun reclaim(completed: GpuCompletionToken) {
        while (sealed.firstOrNull()?.token?.let { it <= completed } == true) {
            free += sealed.removeFirst().apply { head = 0L; token = null }
        }
    }

    override fun close() {
        check(open.isEmpty() && sealed.isEmpty()) { "frame arena still has unfinished blocks" }
        free.forEach { it.buffer.close() }
        free.clear()
    }

    private fun fits(block: Block, size: Long, alignment: Long): Boolean =
        VulkanMemory.alignUp(block.base + block.head, alignment) - block.base + size <= block.buffer.size()

    private fun take(need: Long): Block {
        val block = free.filter { it.buffer.size() >= need }.minByOrNull { it.buffer.size() }?.also(free::remove)
            ?: create(nextPowerOfTwo(maxOf(need, footprint))).let { Block(it, base(it)) }
        open += block
        return block
    }

    private fun nextPowerOfTwo(value: Long): Long = if (value <= 1L) 1L else java.lang.Long.highestOneBit(value - 1L) shl 1
}
