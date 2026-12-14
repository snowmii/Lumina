package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.features.GpuPoseDispatch
import me.snowmii.lumina.engine.accel.features.GpuPoseExpander
import me.snowmii.lumina.engine.accel.terrain.BlasGeometry
import me.snowmii.lumina.engine.material.opacity.OpacityLayout
import me.snowmii.lumina.engine.material.opacity.opacityExtension
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.buildOpacityMicromaps
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.maxOpacityMicromapLevel
import me.snowmii.lumina.vk.accel.queryMicromapSizing
import me.snowmii.lumina.vk.accel.triangleBlasSizes
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.GrowableStack
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice

/** Sizing and building take their flags from the same kind; compaction needs ALLOW_COMPACTION at build time. */
internal const val AS_STORAGE_ALIGNMENT = 256L

internal enum class BlasKind(val flags: Int, val zone: LuminaFrameProfiler.Zone) {
    TERRAIN(
        KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
            KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR,
        LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS_TERRAIN,
    ),
    STATIC_FEATURE(
        KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR,
        LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS_STATIC,
    ),
    DYNAMIC_FEATURE(
        KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR or
            KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR,
        LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS_DYNAMIC,
    ),
}

internal data class BlasSizing(val scratchBytes: Long, val storageBytes: Long) {
    companion object {
        val EMPTY = BlasSizing(0L, 0L)
    }
}

/** The device as mesher workers see it: the micromap level they bake at and the staging their packets live in. */
internal object BlasSizer {
    @Volatile
    private var device: VkDevice? = null

    val micromapsEnabled: Boolean get() = device?.capabilities?.VK_EXT_opacity_micromap == true

    @Volatile
    var maxMicromapLevel = 0
        private set

    fun setContext(device: VkDevice) {
        maxMicromapLevel = if (device.capabilities.VK_EXT_opacity_micromap) maxOpacityMicromapLevel(device) else 0
        this.device = device
    }

    fun clear() {
        device = null
        maxMicromapLevel = 0
    }

    /** Host-visible, write-combined memory the render thread copies from; VMA locks internally, so any thread may call. */
    fun createStaging(bytes: Long): DeviceBuffer = DeviceBuffer.createStaging(requireDevice(), bytes)

    fun createMicromap(opacity: OpacityLayout): OpacityMicromap = OpacityMicromap.create(requireDevice(), opacity.levelUsage)

    private fun requireDevice(): VkDevice = checkNotNull(device) { "section packets require a Vulkan device" }

    fun querySizing(
        geometries: List<BlasGeometry>,
        kind: BlasKind = BlasKind.TERRAIN,
        opacity: OpacityLayout = OpacityLayout.EMPTY,
        micromapHandle: Long = 0L,
        stack: MemoryStack = MemoryStack.stackGet(),
    ): BlasSizing {
        if (geometries.isEmpty()) return BlasSizing.EMPTY
        val dev = checkNotNull(device) { "BLAS sizing requires a Vulkan device" }
        val sizes = triangleBlasSizes(
            dev, stack, geometries, TerrainLayout.VERTEX_BYTES, kind.flags,
            opacityExtension(opacity, micromapHandle, 0L),
        )
        val micromap = queryMicromapSizing(dev, opacity.levelUsage)
        return BlasSizing(maxOf(sizes.buildScratch, sizes.updateScratch, micromap.scratchBytes), sizes.structure)
    }
}

/** Runs [build] with a list that collects what it creates; on failure everything collected is closed in reverse. */
internal inline fun <T> closingOnFailure(build: (owned: MutableList<AutoCloseable>) -> T): T {
    val owned = ArrayList<AutoCloseable>()
    try {
        return build(owned)
    } catch (failure: Throwable) {
        owned.asReversed().forEach(AutoCloseable::close)
        throw failure
    }
}

/** A BLAS whose structure and triangle records live in pooled slices. */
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
    val triangleCount: Int = geometries.sumOf { it.triangleCount }
    val recordsAddress: Long
        get() {
            val address = records.deviceAddress()
            check(address % TriangleRecord.DEVICE_ALIGNMENT == 0L) { "Misaligned triangle record address: $address" }
            return address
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

internal class BlasBuild(
    val kind: BlasKind,
    val input: TriangleBlasBuild,
    val opacity: OpacityMicromap.Build? = null,
    val pose: GpuPoseDispatch? = null,
)

/** Every BLAS build of one frame, recorded together once all their inputs are uploaded. */
internal class BlasBatch {
    private val builds = ArrayList<BlasBuild>()
    var poseExpander: GpuPoseExpander? = null

    val isEmpty: Boolean get() = builds.isEmpty()

    operator fun plusAssign(build: BlasBuild) {
        builds += build
    }

    fun record(commandBuffer: VkCommandBuffer, buildStack: GrowableStack) {
        commandBuffer.barrierAfterTransfer()
        LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS).use {
            val dispatches = builds.mapNotNull(BlasBuild::pose)
            if (dispatches.isNotEmpty()) LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_POSE).use {
                val expander = requireNotNull(poseExpander)
                dispatches.forEach { expander.record(commandBuffer, it) }
                expander.afterDispatches(commandBuffer)
            }
            val micromaps = builds.mapNotNull(BlasBuild::opacity)
            if (micromaps.isNotEmpty()) LuminaFrameProfiler.gpu(commandBuffer, LuminaFrameProfiler.Zone.GPU_ACCEL_MICROMAP).use {
                commandBuffer.buildOpacityMicromaps(micromaps)
            }
            for ((kind, group) in builds.groupBy(BlasBuild::kind)) {
                LuminaFrameProfiler.gpu(commandBuffer, kind.zone).use {
                    commandBuffer.buildTriangleBlases(group.map(BlasBuild::input), TerrainLayout.VERTEX_BYTES, buildStack)
                }
            }
        }
        commandBuffer.barrierAfterAccelerationStructureBuild()
    }
}
