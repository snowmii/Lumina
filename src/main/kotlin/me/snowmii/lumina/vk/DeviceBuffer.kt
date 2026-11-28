package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.util.vma.VmaDefragmentationInfo
import org.lwjgl.util.vma.VmaDefragmentationPassMoveInfo
import org.lwjgl.util.vma.VmaDefragmentationStats
import org.lwjgl.util.vma.VmaPoolCreateInfo
import org.lwjgl.util.vma.VmaStatistics
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryRequirements
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

class DeviceBuffer private constructor(
    private val vma: Long,
    private var buffer: Long,
    private var allocation: Long,
    private val size: Long,
    private val deviceAddress: Boolean,
    private var mappedAddress: Long,
) : AutoCloseable {
    fun handle(): Long = buffer

    fun size(): Long = size

    internal fun allocationHandle(): Long = allocation

    internal fun replaceBufferHandle(newBuffer: Long): Long {
        val previous = buffer
        buffer = newBuffer
        if (previous != 0L && trackAddresses) {
            liveAddresses.remove(previous)?.let { range ->
                destroyedAddresses.addFirst(range)
                while (destroyedAddresses.size > ADDRESS_HISTORY_LIMIT) destroyedAddresses.pollLast()
            }
        }
        return previous
    }

    fun mappedAddress(): Long {
        check(mappedAddress != 0L) { "Buffer is not host-mapped" }
        return mappedAddress
    }

    fun deviceAddress(device: VkDevice): Long {
        check(deviceAddress) { "Buffer was not created with shader device address" }
        return MemoryStack.stackPush().use { stack ->
            val info = VkBufferDeviceAddressInfo.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO)
                .buffer(buffer)
            val address = VK12.vkGetBufferDeviceAddress(device, info)
            if (trackAddresses) liveAddresses[buffer] = AddressRange(address, size)
            address
        }
    }

    fun write(data: ByteBuffer, offset: Long = 0L) {
        val bytes = data.remaining().toLong()
        require(offset >= 0L && offset <= size - bytes) { "Upload exceeds buffer range" }
        MemoryUtil.memCopy(MemoryUtil.memAddress(data), mappedAddress() + offset, bytes)
    }

    fun read(destination: ByteBuffer) {
        val bytes = destination.remaining().toLong()
        require(bytes <= size) { "Read exceeds buffer range" }
        MemoryUtil.memCopy(mappedAddress(), MemoryUtil.memAddress(destination), bytes)
    }

    override fun close() {
        val bufferToDestroy = buffer
        val allocationToFree = allocation
        buffer = 0L
        allocation = 0L
        mappedAddress = 0L
        if (bufferToDestroy != 0L && trackAddresses) {
            liveAddresses.remove(bufferToDestroy)?.let { range ->
                destroyedAddresses.addFirst(range)
                while (destroyedAddresses.size > ADDRESS_HISTORY_LIMIT) destroyedAddresses.pollLast()
            }
        }
        if (allocationToFree != 0L) GpuMemoryLedger.release(allocationToFree)
        if (bufferToDestroy != 0L || allocationToFree != 0L) Vma.vmaDestroyBuffer(vma, bufferToDestroy, allocationToFree)
    }

    private class AddressRange(val address: Long, val size: Long)

    companion object {
        private const val ADDRESS_HISTORY_LIMIT = 256
        private val trackAddresses = java.lang.Boolean.getBoolean("lumina.debug.deviceFault")
        private val liveAddresses = ConcurrentHashMap<Long, AddressRange>()
        private val destroyedAddresses = ConcurrentLinkedDeque<AddressRange>()

        @JvmStatic
        fun describeAddress(address: Long): String {
            if (!trackAddresses) return "address tracking off"
            var below: AddressRange? = null
            for (range in liveAddresses.values) {
                if (java.lang.Long.compareUnsigned(range.address, address) > 0) continue
                if (java.lang.Long.compareUnsigned(address - range.address, range.size) < 0) {
                    return "inside live buffer 0x${java.lang.Long.toHexString(range.address)} size ${range.size}"
                }
                if (below == null || java.lang.Long.compareUnsigned(range.address, below.address) > 0) below = range
            }
            for (range in destroyedAddresses) {
                if (java.lang.Long.compareUnsigned(address - range.address, range.size) < 0) {
                    return "inside DESTROYED buffer 0x${java.lang.Long.toHexString(range.address)} size ${range.size}"
                }
            }
            val outside = "outside ${liveAddresses.size} live buffers"
            if (below == null) return outside
            val distance = address - below.address - below.size
            return "$outside; nearest below 0x${java.lang.Long.toHexString(below.address)} size ${below.size}, " +
                "past its end by 0x${java.lang.Long.toHexString(distance)}"
        }

        @JvmStatic
        fun createStaging(device: VkDevice, size: Long): DeviceBuffer =
            createHostVisible(device, size, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)

        internal fun createDevicePreferredStaging(device: VkDevice, size: Long): DeviceBuffer = try {
            create(
                device, size, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, deviceAddress = false,
                Placement(
                    usage = Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE,
                    flags = Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT or
                        Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT or
                        Vma.VMA_ALLOCATION_CREATE_WITHIN_BUDGET_BIT,
                    required = VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                    preferred = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                ),
            )
        } catch (_: GpuMemoryExhaustedException) {
            createStaging(device, size)
        }

        @JvmStatic
        fun createHostVisible(
            device: VkDevice,
            size: Long,
            usage: Int,
            preferCached: Boolean = false,
            deviceAddress: Boolean = false,
        ): DeviceBuffer = create(
            device, size,
            usage or if (deviceAddress) VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT else 0,
            deviceAddress,
            Placement(
                usage = Vma.VMA_MEMORY_USAGE_AUTO_PREFER_HOST,
                flags = Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT or
                    if (preferCached) Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT
                    else Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT,
                required = VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                preferred = if (preferCached) VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT else 0,
            ),
        )

        @JvmStatic
        fun createDeviceLocal(
            device: VkDevice,
            size: Long,
            usage: Int,
            deviceAddress: Boolean,
        ): DeviceBuffer = create(
            device, size, deviceLocalUsage(usage, deviceAddress), deviceAddress,
            Placement(
                usage = Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE,
                required = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            ),
        )

        internal fun createInPool(
            device: VkDevice,
            size: Long,
            usage: Int,
            pool: Long,
            withinBudget: Boolean,
        ): DeviceBuffer = create(
            device, size, deviceLocalUsage(usage, true), deviceAddress = true,
            Placement(flags = if (withinBudget) Vma.VMA_ALLOCATION_CREATE_WITHIN_BUDGET_BIT else 0, pool = pool),
        )

        internal fun deviceLocalUsage(usage: Int, deviceAddress: Boolean): Int =
            usage or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
                if (deviceAddress) VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT else 0

        private class Placement(
            val usage: Int = Vma.VMA_MEMORY_USAGE_UNKNOWN,
            val flags: Int = 0,
            val required: Int = 0,
            val preferred: Int = 0,
            val pool: Long = 0L,
        )

        private fun create(
            device: VkDevice,
            size: Long,
            usage: Int,
            deviceAddress: Boolean,
            placement: Placement,
        ): DeviceBuffer = MemoryStack.stackPush().use { stack ->
            require(size > 0L) { "Buffer size must be positive" }
            val vma = VulkanMemory.allocatorOf(device)
            val bufferInfo = VkBufferCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(size).usage(usage).sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            val allocationInfo = VmaAllocationCreateInfo.calloc(stack).usage(placement.usage).flags(placement.flags)
                .requiredFlags(placement.required).preferredFlags(placement.preferred).pool(placement.pool)
            val buffer = stack.mallocLong(1)
            val allocation = stack.mallocPointer(1)
            val info = VmaAllocationInfo.calloc(stack)
            VulkanMemory.checkVk(
                Vma.vmaCreateBuffer(vma, bufferInfo, allocationInfo, buffer, allocation, info),
                "vmaCreateBuffer",
            )
            GpuMemoryLedger.record(vma, allocation[0], info.size(), info.memoryType())
            DeviceBuffer(vma, buffer[0], allocation[0], size, deviceAddress, info.pMappedData())
        }
    }
}

class GpuBufferPool(
    private val device: VkDevice,
    private val usage: Int,
    private val minAlignment: Long,
    name: String,
    blockSize: Long = 0L,
) : AutoCloseable {
    private val vma = VulkanMemory.allocatorOf(device)
    private val bufferUsage = DeviceBuffer.deviceLocalUsage(usage, true)
    private val pool: Long = MemoryStack.stackPush().use { stack ->
        val probe = VkBufferCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
            .size(minAlignment).usage(bufferUsage).sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
        val placement = VmaAllocationCreateInfo.calloc(stack)
            .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
            .requiredFlags(VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
        val type = stack.mallocInt(1)
        VulkanMemory.checkVk(
            Vma.vmaFindMemoryTypeIndexForBufferInfo(vma, probe, placement, type),
            "vmaFindMemoryTypeIndexForBufferInfo",
        )
        val info = VmaPoolCreateInfo.calloc(stack)
            .memoryTypeIndex(type[0])
            .minAllocationAlignment(minAlignment)
            .blockSize(blockSize)
        val pointer = stack.mallocPointer(1)
        VulkanMemory.checkVk(Vma.vmaCreatePool(vma, info, pointer), "vmaCreatePool")
        pointer[0].also { Vma.vmaSetPoolName(vma, it, name) }
    }
    private val slicesByAllocation = HashMap<Long, Slice>()
    private var defragContext = 0L
    private var pendingPass: PendingDefragPass? = null
    private var freedSinceDefrag = 0L
    var defragBytesMoved = 0L
        private set
    var defragBlocksFreed = 0L
        private set

    fun allocate(size: Long, alignment: Long = 1L): Slice {
        require(size > 0L) { "size must be positive" }
        require(alignment <= minAlignment) { "alignment $alignment exceeds the pool's $minAlignment" }
        val slice = Slice(DeviceBuffer.createInPool(device, size, usage, pool, withinBudget = true))
        slicesByAllocation[slice.allocation] = slice
        return slice
    }

    fun liveBytes(): Long = statistics { it.allocationBytes() }
    fun reservedBytes(): Long = statistics { it.blockBytes() }
    fun blockCount(): Int = statistics { it.blockCount() }
    fun allocationCount(): Int = statistics { it.allocationCount() }

    internal fun memorySummary(): String = statistics {
        "${it.allocationBytes() shr 20}/${it.blockBytes() shr 20} MiB (${it.blockCount()} blocks)"
    }

    /** True when the pool has an active defragmentation cycle or at least one whole block of newly freed reclaimable space. */
    fun canStepDefrag(): Boolean {
        if (pendingPass != null) return false
        if (defragContext != 0L) return true
        return statistics { stats ->
            val blocks = stats.blockCount()
            if (blocks <= 1) return@statistics false
            val avgBlock = stats.blockBytes() / blocks
            freedSinceDefrag >= avgBlock && stats.blockBytes() - stats.allocationBytes() >= avgBlock
        }
    }

    /**
     * Runs one VMA defragmentation pass. For each suggested move, [relocate] receives the slice, old VkBuffer handle,
     * and newly bound destination VkBuffer handle, records the GPU copy, and returns an optional old resource to
     * destroy once the GPU finishes the pass (or returns null to ignore the move). [maxAllocationsPerPass] 0 lets VMA
     * size the pass.
     */
    fun recordDefragPass(
        maxAllocationsPerPass: Int = 0,
        relocate: (slice: Slice, oldBuffer: Long, newBuffer: Long) -> DefragOutcome?,
    ): Int {
        if (pendingPass != null) return 0
        if (defragContext == 0L) {
            if (!canStepDefrag()) return 0
            freedSinceDefrag = 0L
            MemoryStack.stackPush().use { stack ->
                val info = VmaDefragmentationInfo.calloc(stack)
                    .flags(Vma.VMA_DEFRAGMENTATION_FLAG_ALGORITHM_FAST_BIT)
                    .pool(pool)
                    .maxAllocationsPerPass(maxAllocationsPerPass)
                val out = stack.mallocPointer(1)
                VulkanMemory.checkVk(Vma.vmaBeginDefragmentation(vma, info, out), "vmaBeginDefragmentation")
                defragContext = out[0]
            }
        }
        val passInfo = VmaDefragmentationPassMoveInfo.calloc()
        val result = Vma.vmaBeginDefragmentationPass(vma, defragContext, passInfo)
        if (result == VK10.VK_SUCCESS) {
            passInfo.free()
            endDefragContext()
            return 0
        }
        check(result == VK10.VK_INCOMPLETE) { "vmaBeginDefragmentationPass failed with VkResult $result" }

        val moved = ArrayList<MovedSlice>()
        val moves = passInfo.pMoves()
        val count = passInfo.moveCount()
        if (moves != null) {
            for (i in 0 until count) {
                val move = moves[i]
                val slice = slicesByAllocation[move.srcAllocation()]
                if (slice == null || !slice.isLive) {
                    move.operation(Vma.VMA_DEFRAGMENTATION_MOVE_OPERATION_IGNORE)
                    continue
                }
                val newBuffer = createBoundBuffer(slice.size, move.dstTmpAllocation())
                if (newBuffer == 0L) {
                    move.operation(Vma.VMA_DEFRAGMENTATION_MOVE_OPERATION_IGNORE)
                    continue
                }
                val oldBuffer = slice.handle
                val outcome = try {
                    relocate(slice, oldBuffer, newBuffer)
                } catch (failure: Throwable) {
                    VK10.vkDestroyBuffer(device, newBuffer, null)
                    throw failure
                }
                if (outcome == null) {
                    VK10.vkDestroyBuffer(device, newBuffer, null)
                    move.operation(Vma.VMA_DEFRAGMENTATION_MOVE_OPERATION_IGNORE)
                    continue
                }
                slice.applyRelocation(newBuffer)
                slice.inDefragPass = true
                moved += MovedSlice(slice, oldBuffer, outcome.retireOld)
            }
        }

        if (moved.isEmpty()) {
            val endResult = Vma.vmaEndDefragmentationPass(vma, defragContext, passInfo)
            passInfo.free()
            if (endResult == VK10.VK_SUCCESS) endDefragContext()
            return 0
        }
        pendingPass = PendingDefragPass(passInfo, moved)
        return moved.size
    }

    fun markDefragSubmitted(token: GpuCompletionToken) {
        val pass = pendingPass ?: return
        if (pass.token == null) pass.token = token
    }

    fun finishCompletedDefragPass(completed: GpuCompletionToken): Boolean {
        val pass = pendingPass ?: return false
        val token = pass.token ?: return false
        if (token > completed) return false
        completePass(pass)
        return true
    }

    private fun completePass(pass: PendingDefragPass) {
        pendingPass = null
        // Vulkan requires destroying old acceleration structures and VkBuffers before VMA frees their backing memory.
        for (entry in pass.moved) {
            entry.retireOld?.run()
            VK10.vkDestroyBuffer(device, entry.oldBuffer, null)
        }
        val endResult = Vma.vmaEndDefragmentationPass(vma, defragContext, pass.info)
        pass.info.free()
        for (entry in pass.moved) {
            entry.slice.inDefragPass = false
            if (entry.slice.closeAfterDefrag) entry.slice.finishClose()
        }
        if (endResult == VK10.VK_SUCCESS) endDefragContext()
    }

    private fun endDefragContext() {
        val ctx = defragContext
        if (ctx == 0L) return
        defragContext = 0L
        MemoryStack.stackPush().use { stack ->
            val stats = VmaDefragmentationStats.calloc(stack)
            Vma.vmaEndDefragmentation(vma, ctx, stats)
            defragBytesMoved += stats.bytesMoved()
            defragBlocksFreed += stats.deviceMemoryBlocksFreed()
        }
    }

    private fun createBoundBuffer(size: Long, dstAllocation: Long): Long = MemoryStack.stackPush().use { stack ->
        val info = VkBufferCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
            .size(size)
            .usage(bufferUsage)
            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
        val out = stack.mallocLong(1)
        if (VK10.vkCreateBuffer(device, info, null, out) != VK10.VK_SUCCESS) return 0L
        val handle = out[0]
        VK10.vkGetBufferMemoryRequirements(device, handle, VkMemoryRequirements.calloc(stack))
        if (Vma.vmaBindBufferMemory(vma, dstAllocation, handle) != VK10.VK_SUCCESS) {
            VK10.vkDestroyBuffer(device, handle, null)
            return 0L
        }
        handle
    }

    private inline fun <T> statistics(read: (VmaStatistics) -> T): T = MemoryStack.stackPush().use { stack ->
        val statistics = VmaStatistics.calloc(stack)
        Vma.vmaGetPoolStatistics(vma, pool, statistics)
        read(statistics)
    }

    override fun close() {
        pendingPass?.let(::completePass)
        endDefragContext()
        check(slicesByAllocation.isEmpty()) { "GPU buffer pool still has ${slicesByAllocation.size} live buffers" }
        Vma.vmaDestroyPool(vma, pool)
    }

    class DefragOutcome(val retireOld: Runnable? = null)

    private class MovedSlice(val slice: Slice, val oldBuffer: Long, val retireOld: Runnable?)

    private class PendingDefragPass(val info: VmaDefragmentationPassMoveInfo, val moved: List<MovedSlice>) {
        var token: GpuCompletionToken? = null
    }

    inner class Slice internal constructor(val buffer: DeviceBuffer) : AutoCloseable {
        internal val allocation = buffer.allocationHandle()
        internal var isLive = true
            private set
        internal var inDefragPass = false
        internal var closeAfterDefrag = false
        private var address = buffer.deviceAddress(device)

        val size: Long get() = buffer.size()
        val handle: Long get() = buffer.handle()

        fun deviceAddress(): Long {
            check(isLive) { "GPU buffer pool slice is closed" }
            return address
        }

        internal fun applyRelocation(newBuffer: Long) {
            buffer.replaceBufferHandle(newBuffer)
            address = buffer.deviceAddress(device)
        }

        override fun close() {
            if (!isLive) return
            isLive = false
            if (inDefragPass) {
                closeAfterDefrag = true
                return
            }
            finishClose()
        }

        internal fun finishClose() {
            closeAfterDefrag = false
            slicesByAllocation.remove(allocation)
            freedSinceDefrag += size
            buffer.close()
        }
    }
}
