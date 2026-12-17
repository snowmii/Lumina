package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.engine.material.opacity.OpacityLayout
import me.snowmii.lumina.engine.material.opacity.opacityExtension
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.maxOpacityMicromapLevel
import me.snowmii.lumina.vk.accel.triangleBlasSizes
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.GrowableStack
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice

internal const val AS_STORAGE_ALIGNMENT = 256L

internal enum class BlasKind(val flags: Int) {
    TERRAIN(
        AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
            AS.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR,
    ),
    STATIC_FEATURE(AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR),
    DYNAMIC_FEATURE(AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR),
}

internal data class BlasSizing(val scratchBytes: Long, val storageBytes: Long) {
    companion object { val EMPTY = BlasSizing(0L, 0L) }
}

internal object BlasSizer {
    @Volatile private var device: VkDevice? = null
    val micromapsEnabled: Boolean get() = device?.capabilities?.VK_EXT_opacity_micromap == true
    @Volatile var maxMicromapLevel = 0
        private set

    fun setContext(device: VkDevice) {
        maxMicromapLevel = if (device.capabilities.VK_EXT_opacity_micromap) maxOpacityMicromapLevel(device) else 0
        this.device = device
    }

    fun clear() {
        device = null
        maxMicromapLevel = 0
    }

    fun createStaging(bytes: Long): DeviceBuffer = DeviceBuffer.createStaging(requireDevice(), bytes)
    private fun requireDevice(): VkDevice = checkNotNull(device) { "BLAS sizing requires a Vulkan device" }

    fun querySizing(
        geometries: List<BlasGeometry>,
        kind: BlasKind = BlasKind.TERRAIN,
        opacity: OpacityLayout = OpacityLayout.EMPTY,
        micromapHandle: Long = 0L,
        stack: MemoryStack = MemoryStack.stackGet(),
    ): BlasSizing {
        if (geometries.isEmpty()) return BlasSizing.EMPTY
        require(opacity.isEmpty || micromapHandle != 0L) {
            "BLAS sizing with opacity requires a live VkMicromapEXT handle"
        }
        val dev = requireDevice()
        val sizes = triangleBlasSizes(dev, stack, geometries, TerrainLayout.VERTEX_BYTES, kind.flags,
            opacityExtension(opacity, micromapHandle, 0L))
        return BlasSizing(maxOf(sizes.buildScratch, sizes.updateScratch), sizes.structure)
    }
}

internal inline fun <T> closingOnFailure(build: (owned: MutableList<AutoCloseable>) -> T): T {
    val owned = ArrayList<AutoCloseable>()
    try {
        return build(owned)
    } catch (failure: Throwable) {
        owned.asReversed().forEach(AutoCloseable::close)
        throw failure
    }
}

internal open class PooledBlas(
    private val acceleration: AccelerationStructure,
    val storage: GpuBufferPool.Slice,
    val records: GpuBufferPool.Slice,
    val geometries: List<BlasGeometry>,
    private val onClose: (PooledBlas) -> Unit,
) : AutoCloseable {
    val handle: Long get() = acceleration.handle()
    val address: Long get() = acceleration.deviceAddress()
    val storageBytes: Long get() = storage.size
    val triangleCount: Int = geometries.sumOf(BlasGeometry::triangleCount)
    val recordsAddress: Long
        get() = records.deviceAddress().also {
            check(it % TriangleRecord.DEVICE_ALIGNMENT == 0L) { "Misaligned triangle record address: $it" }
        }
    protected var closed = false
        private set

    override fun close() {
        if (closed) return
        closed = true
        acceleration.close()
        storage.close()
        releaseGeometry()
        onClose(this)
    }

    protected open fun releaseGeometry() = records.close()
}

internal class BlasBatch {
    private val builds = ArrayList<TriangleBlasBuild>()
    val isEmpty: Boolean get() = builds.isEmpty()

    operator fun plusAssign(build: TriangleBlasBuild) { builds += build }

    fun record(commandBuffer: VkCommandBuffer, buildStack: GrowableStack) {
        commandBuffer.barrierAfterTransfer()
        commandBuffer.buildTriangleBlases(builds, TerrainLayout.VERTEX_BYTES, buildStack)
        commandBuffer.barrierAfterAccelerationStructureBuild()
    }
}
