package me.snowmii.lumina.vk

import com.mojang.renderpearl.api.buffers.TransientMemory
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanConst
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import me.snowmii.lumina.vk.commands.AsyncComputeQueue
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkPhysicalDevicePushDescriptorPropertiesKHR
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.*
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import java.util.function.Supplier

@JvmRecord
data class CompletionToken(val contextId: Long, val value: Long) : Comparable<CompletionToken> {
    init {
        require(contextId > 0L) { "contextId must be positive" }
        require(value >= 0L) { "value must not be negative" }
    }

    override fun compareTo(other: CompletionToken): Int {
        require(contextId == other.contextId) { "Cannot compare completion tokens from different Vulkan contexts" }
        return value.compareTo(other.value)
    }
}

internal class CompletionQueue(val contextId: Long) {
    private val submittedToken = AtomicLong()
    private val completedToken = AtomicLong()
    private val retirements = TreeMap<Long, ArrayList<Runnable>>()

    fun issueToken(): CompletionToken = CompletionToken(contextId, submittedToken.incrementAndGet())

    fun advanceSubmitted(value: Long): CompletionToken {
        submittedToken.accumulateAndGet(value, ::maxOf)
        return CompletionToken(contextId, value)
    }

    fun lastSubmittedToken(): CompletionToken = CompletionToken(contextId, submittedToken.get())

    fun completedToken(): CompletionToken = CompletionToken(contextId, completedToken.get())

    fun isComplete(token: CompletionToken): Boolean {
        requireOwnToken(token)
        return completedToken.get() >= token.value
    }

    fun requireOwnToken(token: CompletionToken) {
        require(token.contextId == contextId) { "Completion token belongs to another Vulkan context" }
        require(token.value <= submittedToken.get()) { "Completion token has not been submitted" }
    }

    fun retire(token: CompletionToken, destroy: Runnable) {
        requireOwnToken(token)
        val runNow = synchronized(retirements) {
            val complete = completedToken.get() >= token.value
            if (!complete) retirements.computeIfAbsent(token.value) { ArrayList() }.add(destroy)
            complete
        }
        if (runNow) destroy.run()
    }

    fun complete(value: Long) {
        completedToken.accumulateAndGet(value, ::maxOf)
        val ready = synchronized(retirements) {
            val token = completedToken.get()
            if (retirements.isEmpty() || retirements.firstKey() > token) return
            val completed = retirements.headMap(token, true)
            ArrayList<Runnable>().also { actions ->
                for (batch in completed.values) actions.addAll(batch)
                completed.clear()
            }
        }
        var failure: Throwable? = null
        for (retirement in ready) {
            try {
                retirement.run()
            } catch (thrown: Throwable) {
                if (thrown !is RuntimeException && thrown !is Error) throw thrown
                if (failure == null) failure = thrown else failure.addSuppressed(thrown)
            }
        }
        if (failure != null) throw failure
    }

    fun completeAll() {
        complete(submittedToken.get())
    }
}

@JvmRecord
data class BufferSlice(val buffer: Long, val offset: Long, val size: Long)

@JvmRecord
data class ImageBinding(
    val view: Long,
    val image: Long,
    val format: Int,
    /** Sampled with the pipeline's own sampler when null. */
    val sampler: Long = VK10.VK_NULL_HANDLE,
)

fun imageBindingOf(view: GpuTextureView?): ImageBinding? {
    val vulkan = view as? VulkanGpuTextureView ?: return null
    return ImageBinding(vulkan.vkImageView(), vulkan.texture().vkImage(), VulkanConst.toVk(vulkan.texture().format))
}

class VulkanContext private constructor(
    val vkPhysicalDevice: VkPhysicalDevice,
    val vkDevice: VkDevice,
    val graphicsQueueHandle: Long,
    val graphicsQueueFamily: Int,
    timestampPeriodHint: Double,
    private val recordingCommandBufferSource: Supplier<out VkCommandBuffer?>,
    private val submittedCommandBufferSink: Consumer<VkCommandBuffer?>,
    private val completedSubmitRetirementSink: Consumer<Runnable>?,
    val vulkanDevice: VulkanDevice? = null,
    private val transientMemory: Supplier<TransientMemory>? = null,
    private val transientUploader: ((ByteBuffer, Long, Int) -> BufferSlice)? = null,
    val computeQueueHandle: Long = 0L,
    val computeQueueFamily: Int = -1,
    private val waitSemaphoreSink: ((Long, Long, Long) -> Unit)? = null,
) {
    init {
        require(graphicsQueueHandle != 0L) { "Vulkan graphics queue handle must be non-zero" }
    }

    val hasAsyncCompute: Boolean
        get() = computeQueueHandle != 0L && computeQueueHandle != graphicsQueueHandle && computeQueueFamily >= 0

    fun waitOnEngineEncoder(semaphore: Long, value: Long, stageMask: Long) {
        checkNotNull(waitSemaphoreSink) { "VulkanContext has no engine semaphore wait sink" }(semaphore, value, stageMask)
    }

    val sharedComputeQueueFamilies: IntArray? =
        if (hasAsyncCompute && computeQueueFamily != graphicsQueueFamily) intArrayOf(graphicsQueueFamily, computeQueueFamily)
        else null

    private val completions = CompletionQueue(nextContextId.incrementAndGet())
    private var asyncComputeQueue: AsyncComputeQueue? = null

    internal fun asyncCompute(): AsyncComputeQueue {
        check(hasAsyncCompute) { "Lumina needs a compute queue separate from the graphics queue; this device has none" }
        return asyncComputeQueue ?: AsyncComputeQueue(
            vkDevice, computeQueueHandle, computeQueueFamily, nextContextId.incrementAndGet(),
        ).also { asyncComputeQueue = it }
    }

    fun closeAsyncCompute() {
        asyncComputeQueue?.close()
        asyncComputeQueue = null
    }


    val rayTracingPipelineEnabled: Boolean = vkDevice.capabilities.VK_KHR_ray_tracing_pipeline

    val invocationReorderEnabled: Boolean =
        rayTracingPipelineEnabled && vkDevice.capabilities.VK_NV_ray_tracing_invocation_reorder

    val shaderStages: Int =
        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0

    private val deviceLimits: DeviceLimits = MemoryStack.stackPush().use { stack ->
        val push = VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(stack)
            .sType(KHRPushDescriptor.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PUSH_DESCRIPTOR_PROPERTIES_KHR)
        val acceleration = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack)
            .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_PROPERTIES_KHR)
            .pNext(push.address())
        val properties = VkPhysicalDeviceProperties2.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
            .pNext(acceleration.address())
        VK11.vkGetPhysicalDeviceProperties2(vkPhysicalDevice, properties)
        val limits = properties.properties().limits()
        DeviceLimits(
            minUniformBufferOffsetAlignment = limits.minUniformBufferOffsetAlignment(),
            maxPushDescriptors = push.maxPushDescriptors(),
            maxStorageBufferRange = Integer.toUnsignedLong(limits.maxStorageBufferRange()),
            maxComputeWorkGroupCountX = Integer.toUnsignedLong(limits.maxComputeWorkGroupCount(0)),
            scratchAlignment = maxOf(acceleration.minAccelerationStructureScratchOffsetAlignment().toLong(), 1L),
            timestampPeriod = if (timestampPeriodHint > 0.0) timestampPeriodHint else limits.timestampPeriod().toDouble(),
        )
    }

    val minUniformBufferOffsetAlignment: Long get() = deviceLimits.minUniformBufferOffsetAlignment
    val maxPushDescriptors: Int get() = deviceLimits.maxPushDescriptors
    val maxStorageBufferRange: Long get() = deviceLimits.maxStorageBufferRange
    val maxComputeWorkGroupCountX: Long get() = deviceLimits.maxComputeWorkGroupCountX
    val scratchAlignment: Long get() = deviceLimits.scratchAlignment
    val timestampPeriod: Double get() = deviceLimits.timestampPeriod

    private data class DeviceLimits(
        val minUniformBufferOffsetAlignment: Long,
        val maxPushDescriptors: Int,
        val maxStorageBufferRange: Long,
        val maxComputeWorkGroupCountX: Long,
        val scratchAlignment: Long,
        val timestampPeriod: Double,
    )

    fun uploadTransient(data: ByteBuffer, alignment: Long, usage: Int): BufferSlice {
        transientUploader?.let { return it(data, alignment, usage) }
        val memory = checkNotNull(transientMemory) { "VulkanContext has no engine transient memory" }.get()
        val slice = memory.uploadStaging(data, alignment, usage)
        return BufferSlice((slice.buffer() as VulkanGpuBuffer).vkBuffer(), slice.offset(), slice.length())
    }

    fun allocateRecordingCommandBuffer(): VkCommandBuffer =
        checkNotNull(recordingCommandBufferSource.get()) { "VulkanContext did not supply a command buffer" }

    fun enqueueOnEngineEncoder(commandBuffer: VkCommandBuffer?): CompletionToken {
        submittedCommandBufferSink.accept(commandBuffer)
        val token = completions.issueToken()
        completedSubmitRetirementSink?.accept { completions.complete(token.value) }
        return token
    }

    fun lastSubmittedToken(): CompletionToken = completions.lastSubmittedToken()

    fun completedToken(): CompletionToken = completions.completedToken()

    fun isComplete(token: CompletionToken): Boolean {
        val async = asyncComputeQueue
        return if (async != null && token.contextId == async.tokenContextId) async.isComplete(token)
        else completions.isComplete(token)
    }

    fun retire(token: CompletionToken, destroy: Runnable) {
        val async = asyncComputeQueue
        if (async != null && token.contextId == async.tokenContextId) {
            async.retire(token, destroy::run)
            return
        }
        check(completedSubmitRetirementSink != null || completions.isComplete(token)) {
            "VulkanContext has no engine completion source"
        }
        completions.retire(token, destroy)
    }

    fun waitForDeviceIdle() {
        VulkanMemory.checkVk(VK10.vkDeviceWaitIdle(vkDevice), "vkDeviceWaitIdle")
    }

    fun completeAfterDeviceIdle() {
        completions.completeAll()
    }

    companion object {
        private val nextContextId = AtomicLong()
        private val listeners = ArrayList<Consumer<VulkanContext>>()

        @Volatile
        private var currentContext: VulkanContext? = null

        @JvmStatic
        fun getCurrent(): VulkanContext? = currentContext

        @JvmStatic
        fun register(context: VulkanContext) {
            synchronized(VulkanContext::class.java) {
                currentContext = context
                for (listener in listeners) listener.accept(context)
            }
        }

        @JvmStatic
        fun onRegistered(listener: Consumer<VulkanContext>) {
            synchronized(VulkanContext::class.java) {
                listeners.add(listener)
                currentContext?.let(listener::accept)
            }
        }

        @JvmStatic
        fun capture(device: VulkanDevice): VulkanContext? {
            val vkDevice = device.vkDevice()
            val physicalDevice = vkDevice.physicalDevice
            val queueHandle = device.graphicsQueue().vkQueue().address()
            val queueFamily = device.graphicsQueue().queueFamilyIndex()
            if (device.instance().vkInstance().address() == 0L || physicalDevice.address() == 0L ||
                vkDevice.address() == 0L || queueHandle == 0L || queueFamily < 0
            ) return null

            val encoder = device.createCommandEncoder()
            val computeQueue = device.computeQueue()
            val capabilities = vkDevice.capabilities
            LoggerFactory.getLogger("lumina-vk").info(
                "Optional GPU features: ray tracing pipeline {}, invocation reorder {}, opacity micromaps {}, separate compute queue {}",
                capabilities.VK_KHR_ray_tracing_pipeline, capabilities.VK_NV_ray_tracing_invocation_reorder,
                capabilities.VK_EXT_opacity_micromap, computeQueue.vkQueue().address() != queueHandle,
            )
            return VulkanContext(
                physicalDevice, vkDevice, queueHandle, queueFamily, device.deviceInfo.timestampPeriod().toDouble(),
                encoder::allocateAndBeginTransientCommandBuffer,
                { commandBuffer ->
                    requireNotNull(commandBuffer)
                    VulkanMemory.checkVk(VK12.vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer")
                    encoder.execute(commandBuffer)
                },
                { destroy -> encoder.queueForDestroy(destroy::run) },
                vulkanDevice = device,
                transientMemory = encoder::transientMemory,
                computeQueueHandle = computeQueue.vkQueue().address(),
                computeQueueFamily = computeQueue.queueFamilyIndex(),
                waitSemaphoreSink = encoder::waitSemaphore,
            )
        }

        @JvmStatic
        @JvmOverloads
        fun fromCapturedDevice(
            vkPhysicalDevice: VkPhysicalDevice,
            vkDevice: VkDevice,
            vkQueue: Long,
            graphicsQueueFamily: Int,
            commandBufferSource: Supplier<VkCommandBuffer>,
            commandBufferSink: Consumer<VkCommandBuffer>,
            completedSubmitRetirementSink: Consumer<Runnable>,
            transientUploader: ((ByteBuffer, Long, Int) -> BufferSlice)? = null,
            computeQueue: Long = 0L,
            computeQueueFamily: Int = -1,
        ): VulkanContext = VulkanContext(
            vkPhysicalDevice, vkDevice, vkQueue, graphicsQueueFamily, 0.0,
            commandBufferSource, { commandBuffer -> commandBufferSink.accept(requireNotNull(commandBuffer)) },
            completedSubmitRetirementSink, transientUploader = transientUploader,
            computeQueueHandle = computeQueue, computeQueueFamily = computeQueueFamily,
        )
    }
}
