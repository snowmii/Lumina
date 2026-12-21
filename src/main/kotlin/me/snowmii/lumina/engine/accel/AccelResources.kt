package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.debug.MemoryLog
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.FrameArena
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTOpacityMicromap
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer

private val logger = LoggerFactory.getLogger("lumina-hwrt")
private const val RECORDS_BLOCK_BYTES = 32L shl 20
private const val BLAS_BLOCK_BYTES = 32L shl 20
private const val UNCOMPACTED_BLOCK_BYTES = 16L shl 20

internal class FrameCounters {
    var terrainBlases = 0
    var featureBlases = 0
    var stagedBytes = 0L
    var grownBytes = 0L
    var tlasMetadataBytes = 0L
    val blases: Int get() = terrainBlases + featureBlases

    fun reset() {
        terrainBlases = 0; featureBlases = 0; stagedBytes = 0L; grownBytes = 0L; tlasMetadataBytes = 0L
    }
}

internal class UploadArenas(
    private val frame: FrameCounters, val transient: FrameArena, val staging: FrameArena,
) : AutoCloseable {
    fun upload(commandBuffer: VkCommandBuffer, destination: Long, offset: Long, size: Long, fill: (ByteBuffer) -> Unit) {
        val source = staging.allocate(size, Int.SIZE_BYTES.toLong())
        frame.stagedBytes += size
        fill(source.mapped())
        commandBuffer.copyBuffer(source.buffer.handle(), destination, size, source.offset, offset)
    }

    fun uploadTransient(commandBuffer: VkCommandBuffer, size: Long, alignment: Long, fill: (ByteBuffer) -> Unit): Long {
        val destination = transient.allocate(size, alignment)
        upload(commandBuffer, destination.buffer.handle(), destination.offset, size, fill)
        return destination.address
    }

    fun reclaim(completed: CompletionToken) {
        transient.reclaim(completed)
        staging.reclaim(completed)
    }

    fun seal(token: CompletionToken) {
        transient.seal(token)
        staging.seal(token)
    }

    override fun close() {
        transient.close()
        staging.close()
    }
}

internal class NewBlas(val storage: GpuBufferPool.Slice, val acceleration: AccelerationStructure)

internal class AccelResources(val context: VulkanContext) : AutoCloseable {
    val device = context.vkDevice
    val scratchAlignment = context.scratchAlignment
    val sharedQueueFamilies = context.sharedComputeQueueFamilies
    init { BlasSizer.setContext(device) }

    val frame = FrameCounters()
    private var reusableStack: MemoryStack? = null
    fun buildStackOfAtLeast(bytes: Int): MemoryStack =
        reusableStack?.takeIf { it.size >= bytes } ?: MemoryStack.create(bytes).also { reusableStack = it }
    val blases = HashSet<PooledBlas>()
    val recordUsage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
        VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
    val blasUsage = AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or
        VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT
    val transientUsage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
        VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
        if (!device.capabilities.VK_EXT_opacity_micromap) 0 else EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
    val records = GpuBufferPool(device, recordUsage, TriangleRecord.DEVICE_ALIGNMENT, "lumina-terrain-records", RECORDS_BLOCK_BYTES, sharedQueueFamilies)
    val blasStorage = GpuBufferPool(device, blasUsage, AS_STORAGE_ALIGNMENT, "lumina-terrain-blas", BLAS_BLOCK_BYTES, sharedQueueFamilies)
    val uncompactedStorage = GpuBufferPool(device, blasUsage, AS_STORAGE_ALIGNMENT, "lumina-terrain-uncompacted", UNCOMPACTED_BLOCK_BYTES, sharedQueueFamilies)
    val arenas = createArenas()
    val asyncArenas = createArenas()
    private val copiedPackets = ArrayList<AutoCloseable>()
    private var pressured = false

    private fun timedGrowth(arena: String, create: (Long) -> DeviceBuffer): (Long) -> DeviceBuffer = { bytes ->
        FrameInstrumentation.cpu(FrameInstrumentation.Zone.ACCEL_GROW).use { create(bytes) }.also {
            frame.grownBytes += bytes
            MemoryLog.mark("terrain.$arena.grew")
        }
    }

    private fun createArenas() = UploadArenas(
        frame,
        FrameArena(timedGrowth("transient") { DeviceBuffer.createDeviceLocal(device, it, transientUsage, true) }) { it.deviceAddress(device) },
        FrameArena(timedGrowth("staging") { DeviceBuffer.createStaging(device, it) }, { 0L }),
    )

    fun reclaimCompleted() = arenas.reclaim(context.completedToken())

    fun seal(token: CompletionToken) {
        arenas.seal(token)
        for (packet in copiedPackets) context.retire(token) { packet.close() }
        copiedPackets.clear()
    }

    fun closeAfterCopy(packet: AutoCloseable) { copiedPackets += packet }

    fun createBlas(pool: GpuBufferPool, bytes: Long, owned: MutableList<AutoCloseable>): NewBlas {
        val storage = pool.allocate(bytes, AS_STORAGE_ALIGNMENT).also(owned::add)
        val acceleration = AccelerationStructure.create(device, storage.buffer,
            AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).also(owned::add)
        return NewBlas(storage, acceleration)
    }

    fun reportPressure(failure: Throwable) {
        if (!pressured) logger.warn("Acceleration memory exhausted: {}", failure.message)
        pressured = true
    }

    fun relievePressure() {
        if (pressured) logger.info("Acceleration memory pressure cleared")
        pressured = false
    }

    fun poolSummary(): String =
        "terrain records ${records.memorySummary()}, blas ${blasStorage.memorySummary()}, " +
            "uncompacted ${uncompactedStorage.memorySummary()}, blases ${blases.size}"

    override fun close() {
        copiedPackets.forEach(AutoCloseable::close)
        copiedPackets.clear()
        blases.toList().forEach(PooledBlas::close)
        val asyncCompleted = context.asyncCompute().completedToken()
        asyncArenas.seal(asyncCompleted)
        asyncArenas.reclaim(asyncCompleted)
        asyncArenas.close()
        reclaimCompleted()
        arenas.close()
        records.close()
        blasStorage.close()
        uncompactedStorage.close()
        BlasSizer.clear()
    }
}
