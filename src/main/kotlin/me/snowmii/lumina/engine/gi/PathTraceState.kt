package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.water.WaterWaves
import me.snowmii.lumina.frame.SkylightFrame
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.clearColorImage
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.pipeline.createSampler
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageViewCreateInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PathTraceState(private val context: VulkanContext) : AutoCloseable {
    private val device = context.vkDevice
    internal val unusedStorage = DeviceBuffer.createDeviceLocal(
        device, 16L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
    )
    internal val skyCache = DeviceBuffer.createDeviceLocal(
        device, PathTraceLayout.SKY_CACHE_BYTES, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
    )
    private var waterWaves: WaterWaves? = null
    private var dummyWaterImage: GpuImage? = null
    private var dummyWaterArrayView = VK10.VK_NULL_HANDLE
    private var dummyWaterSampler = VK10.VK_NULL_HANDLE
    private var dummyWaterInitialized = false
    internal val worldGrid = WorldGrid(context)
    internal val bounceSteps = if (BounceStepTiming.enabled) BounceStepTiming(context) else null
    internal var skylight: SkylightFrame? = null
    private var neeAtLights: NeeAtLights? = null
    internal val reference = ReferenceAccumulation(context)
    private var primaryHits: DeviceBuffer? = null
    private var primaryHitPixels = 0L
    private var queueArgsOffset = 0L
    private var queueArgsAddress = 0L
    private var hasResizePose = false
    private var resizeSecX = 0
    private var resizeSecY = 0
    private var resizeSecZ = 0
    private var resizeEyeX = 0f
    private var resizeEyeY = 0f
    private var resizeEyeZ = 0f
    private var resizeWidth = 0
    private var resizeHeight = 0
    private var resizeProjM11 = 0f

    internal fun needsWorldGridResize(frame: PathTraceFrame): Boolean {
        val eyeX = frame.cameraOffset.x + frame.viewEyeOffset.x
        val eyeY = frame.cameraOffset.y + frame.viewEyeOffset.y
        val eyeZ = frame.cameraOffset.z + frame.viewEyeOffset.z
        val projM11 = frame.projection.m11()
        val dx = eyeX - resizeEyeX
        val dy = eyeY - resizeEyeY
        val dz = eyeZ - resizeEyeZ
        val moved = !hasResizePose ||
            frame.currentSectionX != resizeSecX ||
            frame.currentSectionY != resizeSecY ||
            frame.currentSectionZ != resizeSecZ ||
            frame.width != resizeWidth ||
            frame.height != resizeHeight ||
            projM11 != resizeProjM11 ||
            dx * dx + dy * dy + dz * dz > RESIZE_MOVE_EPSILON_SQ
        if (moved) {
            hasResizePose = true
            resizeSecX = frame.currentSectionX
            resizeSecY = frame.currentSectionY
            resizeSecZ = frame.currentSectionZ
            resizeEyeX = eyeX
            resizeEyeY = eyeY
            resizeEyeZ = eyeZ
            resizeWidth = frame.width
            resizeHeight = frame.height
            resizeProjM11 = projM11
        }
        return moved
    }

    internal fun primaryHits(width: Int, height: Int): Long {
        val pixels = paddedPixels(width, height)
        val current = primaryHits
        if (current != null && primaryHitPixels == pixels) return current.handle()
        val argsOffset = Math.multiplyExact(pixels, PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL)
        val bytes = Math.addExact(argsOffset, QUEUE_ARGS_BYTES)
        val device = context.vkDevice
        val replacement = DeviceBuffer.createDeviceLocal(
            device, bytes,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT or
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
            deviceAddress = true,
        )
        current?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        primaryHits = replacement
        primaryHitPixels = pixels
        queueArgsOffset = argsOffset
        queueArgsAddress = replacement.deviceAddress(device) + argsOffset
        return replacement.handle()
    }

    internal fun recordQueueReset(commandBuffer: VkCommandBuffer) {
        val buffer = primaryHits ?: return
        QUEUE_RESET_PAYLOAD.clear()
        commandBuffer.transferBetweenShaders(context.shaderStages) {
            VK10.vkCmdUpdateBuffer(commandBuffer, buffer.handle(), queueArgsOffset, QUEUE_RESET_PAYLOAD)
        }
    }

    internal fun hopTraceArgsAddress(hop: Int): Long {
        require(hop in 1..MAX_BOUNCE_HOPS) { "Invalid bounce hop: $hop" }
        return queueArgsAddress + (hop - 1).toLong() * INDIRECT_SLOT_BYTES
    }

    internal fun shadowDispatchArgsBuffer(): Long = checkNotNull(primaryHits) { "primaryHits buffer not initialized" }.handle()

    internal fun primaryShadowArgsOffset(): Long = queueArgsOffset + BOUNCE_ARGS_SLOTS.toLong() * INDIRECT_SLOT_BYTES

    internal companion object {
        internal const val MAX_BOUNCE_HOPS = 16
        private const val BOUNCE_ARGS_SLOTS = MAX_BOUNCE_HOPS + 1
        private const val QUEUE_ARGS_SLOTS = BOUNCE_ARGS_SLOTS + 1
        private const val INDIRECT_SLOT_BYTES = 16L
        private const val QUEUE_ARGS_BYTES = QUEUE_ARGS_SLOTS.toLong() * INDIRECT_SLOT_BYTES
        private const val RESIZE_MOVE_EPSILON_SQ = 0.02f * 0.02f
        private val QUEUE_RESET_PAYLOAD = ByteBuffer.allocateDirect(QUEUE_ARGS_BYTES.toInt())
            .order(ByteOrder.nativeOrder()).asIntBuffer().apply {
                repeat(QUEUE_ARGS_SLOTS) { put(0).put(1).put(1).put(0) }
                flip()
            }

        fun fitsPrimaryHits(width: Int, height: Int, storageRange: Long): Boolean =
            paddedPixels(width, height) <= (storageRange - QUEUE_ARGS_BYTES) / PathTraceLayout.PRIMARY_HIT_BYTES_PER_PIXEL

        private fun paddedPixels(width: Int, height: Int): Long {
            val tilesX = (width + 7L) / 8L
            val tilesY = (height + 7L) / 8L
            return tilesX * tilesY * 64L
        }
    }

    internal fun lightsForFrame(enabled: Boolean): NeeAtLights? {
        if (enabled) return neeAtLights ?: NeeAtLights(context).also { neeAtLights = it }
        val previous = neeAtLights ?: return null
        neeAtLights = null
        context.retire(context.lastSubmittedToken(), previous::close)
        return null
    }

    fun invalidate() {
        skylight = null
        hasResizePose = false
        reference.invalidate()
        worldGrid.invalidate()
        neeAtLights?.invalidate()
    }

    internal fun recordWaterTexture(command: VkCommandBuffer, enabled: Boolean, waveTicks: Float): ImageBinding {
        if (enabled) {
            val waves = waterWaves ?: WaterWaves(context).also { waterWaves = it }
            waves.record(command, waveTicks)
            return waves.texture
        }
        waterWaves?.let { stale ->
            waterWaves = null
            context.retire(context.lastSubmittedToken(), stale::close)
        }
        val dummy = dummyWaterImage ?: GpuImage.create2D(
            device, 1, 1, VK10.VK_FORMAT_R16G16_SFLOAT,
            VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
            VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, 1, 1,
        ).also { dummyWaterImage = it }
        if (dummyWaterArrayView == VK10.VK_NULL_HANDLE) {
            dummyWaterArrayView = MemoryStack.stackPush().use { stack ->
                val info = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(dummy.image)
                    .format(VK10.VK_FORMAT_R16G16_SFLOAT)
                    .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY)
                info.subresourceRange()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1)
                val out = stack.mallocLong(1)
                VulkanMemory.checkVk(VK10.vkCreateImageView(device, info, null, out), "vkCreateImageView")
                out[0]
            }
        }
        if (dummyWaterSampler == VK10.VK_NULL_HANDLE) {
            dummyWaterSampler = context.createSampler(VK10.VK_FILTER_LINEAR)
        }
        if (!dummyWaterInitialized) {
            command.transitionToGeneral(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, dummy.image)
            command.clearColorImage(dummy.image, 0f)
            command.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                context.shaderStages,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_SHADER_READ_BIT,
            )
            dummyWaterInitialized = true
        }
        return ImageBinding(dummyWaterArrayView, dummy.image, VK10.VK_FORMAT_R16G16_SFLOAT, dummyWaterSampler)
    }

    override fun close() {
        reference.close()
        neeAtLights?.close()
        neeAtLights = null
        skyCache.close()
        waterWaves?.close()
        waterWaves = null
        if (dummyWaterSampler != VK10.VK_NULL_HANDLE) {
            VK10.vkDestroySampler(device, dummyWaterSampler, null)
            dummyWaterSampler = VK10.VK_NULL_HANDLE
        }
        if (dummyWaterArrayView != VK10.VK_NULL_HANDLE) {
            VK10.vkDestroyImageView(device, dummyWaterArrayView, null)
            dummyWaterArrayView = VK10.VK_NULL_HANDLE
        }
        dummyWaterImage?.close()
        dummyWaterImage = null
        dummyWaterInitialized = false
        worldGrid.close()
        bounceSteps?.close()
        primaryHits?.close()
        primaryHits = null
        unusedStorage.close()
    }
}
