package me.snowmii.lumina.vk

import com.mojang.renderpearl.api.buffers.TransientMemory
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.Struct
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFaultFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkPhysicalDevicePushDescriptorPropertiesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingInvocationReorderFeaturesNV
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelineFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceShaderAtomicFloatFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceShaderClockFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkSemaphoreCreateInfo
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkTimelineSemaphoreSubmitInfo
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import java.util.function.Supplier
import kotlin.collections.ArrayDeque
import kotlin.collections.ArrayList
import kotlin.collections.Set
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.emptySet
import kotlin.collections.fold
import kotlin.collections.forEach
import kotlin.collections.isNotEmpty
import kotlin.collections.listOf
import kotlin.collections.map
import kotlin.collections.mapOf
import kotlin.collections.plusAssign
import kotlin.collections.setOf
import kotlin.collections.toMutableList
import kotlin.collections.toSet

internal inline fun <R> withStack(block: (MemoryStack) -> R): R = MemoryStack.stackPush().use(block)

object DeviceFeatures {
    private fun fs(id: String, exts: Set<String>, s: Class<out Struct<*>>, vararg names: String) =
        VulkanPNextStruct(s).let { p -> FeatureSet(id, exts, names.map { VulkanFeature(p, it) }.toSet()) }

    private val rayPipeline = fs(
        "lumina-ray-pipeline",
        setOf("VK_KHR_ray_tracing_pipeline"),
        VkPhysicalDeviceRayTracingPipelineFeaturesKHR::class.java,
        "rayTracingPipeline",
        "rayTracingPipelineTraceRaysIndirect",
    )
    private val ser = fs(
        "lumina-invocation-reorder",
        setOf("VK_NV_ray_tracing_invocation_reorder"),
        VkPhysicalDeviceRayTracingInvocationReorderFeaturesNV::class.java,
        "rayTracingInvocationReorder",
    )
    private val omm = fs(
        "lumina-opacity-micromap",
        setOf("VK_EXT_opacity_micromap"),
        VkPhysicalDeviceOpacityMicromapFeaturesEXT::class.java,
        "micromap",
    )
    private val required = listOf(
        fs("lumina-int64", emptySet(), VkPhysicalDeviceFeatures2::class.java, "shaderInt64"),
        fs("lumina-int64-atomics", emptySet(), VkPhysicalDeviceVulkan12Features::class.java, "shaderBufferInt64Atomics"),
        fs(
            "lumina-bindless",
            emptySet(),
            VkPhysicalDeviceVulkan12Features::class.java,
            "bufferDeviceAddress",
            "runtimeDescriptorArray",
            "shaderSampledImageArrayNonUniformIndexing",
            "descriptorBindingPartiallyBound",
            "descriptorBindingSampledImageUpdateAfterBind",
            "descriptorBindingVariableDescriptorCount",
        ),
        fs(
            "lumina-acceleration-structure",
            setOf("VK_KHR_acceleration_structure", "VK_KHR_deferred_host_operations"),
            VkPhysicalDeviceAccelerationStructureFeaturesKHR::class.java,
            "accelerationStructure",
        ),
        fs("lumina-ray-query", setOf("VK_KHR_ray_query"), VkPhysicalDeviceRayQueryFeaturesKHR::class.java, "rayQuery"),
        fs(
            "lumina-atomic-float",
            setOf("VK_EXT_shader_atomic_float"),
            VkPhysicalDeviceShaderAtomicFloatFeaturesEXT::class.java,
            "shaderBufferFloat32AtomicAdd",
        ),
        FeatureSet("lumina-memory-budget", setOf("VK_EXT_memory_budget"), emptySet()),
    )
    private val developer = mapOf(
        "lumina.debug.deviceFault" to fs(
            "lumina-device-fault",
            setOf("VK_EXT_device_fault"),
            VkPhysicalDeviceFaultFeaturesEXT::class.java,
            "deviceFault",
        ),
        "lumina.profile.pipelineStats" to fs(
            "lumina-pipeline-stats",
            setOf("VK_KHR_pipeline_executable_properties"),
            VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR::class.java,
            "pipelineExecutableInfo",
        ),
        "lumina.profile.bounceSteps" to fs(
            "lumina-shader-clock",
            setOf("VK_KHR_shader_clock"),
            VkPhysicalDeviceShaderClockFeaturesKHR::class.java,
            "shaderDeviceClock",
        ),
    )

    @JvmStatic
    fun deviceFeatureSet(physicalDevice: VkPhysicalDevice): FeatureSet {
        val wanted = required.toMutableList()
        developer.forEach { (key, set) -> if (java.lang.Boolean.getBoolean(key)) wanted += set }
        if (rayPipeline.isSupported(physicalDevice)) {
            wanted += rayPipeline; if (ser.isSupported(physicalDevice)) wanted += ser
        }
        if (omm.isSupported(physicalDevice)) wanted += omm
        return wanted.fold(FeatureSet("lumina", emptySet(), emptySet()), FeatureSet::composite)
    }
}

@JvmRecord
data class CompletionToken(val contextId: Long, val value: Long) : Comparable<CompletionToken> {
    init {
        require(contextId > 0L && value >= 0L)
    }

    override fun compareTo(other: CompletionToken): Int {
        require(contextId == other.contextId) { "Different Vulkan contexts" }
        return value.compareTo(other.value)
    }
}

class CompletionQueue(val contextId: Long) {
    private val submitted = AtomicLong()
    private val completed = AtomicLong()
    private val retirements = TreeMap<Long, ArrayList<Runnable>>()

    fun issueToken(): CompletionToken = CompletionToken(contextId, submitted.incrementAndGet())
    fun advanceSubmitted(value: Long): CompletionToken =
        CompletionToken(contextId, value).also { submitted.accumulateAndGet(value, ::maxOf) }

    fun lastSubmittedToken(): CompletionToken = CompletionToken(contextId, submitted.get())
    fun completedToken(): CompletionToken = CompletionToken(contextId, completed.get())
    fun isComplete(token: CompletionToken): Boolean = requireOwnToken(token).let { completed.get() >= token.value }
    fun requireOwnToken(token: CompletionToken) =
        require(token.contextId == contextId && token.value <= submitted.get()) { "Invalid token" }

    fun retire(token: CompletionToken, action: Runnable) {
        requireOwnToken(token)
        val runNow = synchronized(retirements) {
            (completed.get() >= token.value).also {
                if (!it) retirements.computeIfAbsent(token.value) { ArrayList() }.add(action)
            }
        }
        if (runNow) action.run()
    }

    fun complete(value: Long) {
        completed.accumulateAndGet(value, ::maxOf)
        val ready = synchronized(retirements) {
            val done = completed.get()
            if (retirements.isEmpty() || retirements.firstKey() > done) return
            retirements.headMap(done, true)
                .let { head -> ArrayList<Runnable>().also { list -> head.values.forEach(list::addAll); head.clear() } }
        }
        var failure: Throwable? = null
        for (a in ready) try {
            a.run()
        } catch (t: Throwable) {
            if (t !is RuntimeException && t !is Error) throw t
            if (failure == null) failure = t else failure.addSuppressed(t)
        }
        if (failure != null) throw failure
    }

    fun completeAll() = complete(submitted.get())
}

class AsyncComputeQueue(
    private val device: VkDevice, queueHandle: Long, queueFamily: Int,
    val tokenContextId: Long = nextContextId.incrementAndGet(),
) : AutoCloseable {
    private class Slot(val cmd: VkCommandBuffer, var value: Long = 0L)

    private val queue = VkQueue(queueHandle, device)
    private val completions = CompletionQueue(tokenContextId)
    val semaphore: Long = withStack { s ->
        val tl = VkSemaphoreTypeCreateInfo.calloc(s).sType(VK12.VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO)
            .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE)
        val info = VkSemaphoreCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO).pNext(tl.address())
        val out = s.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateSemaphore(device, info, null, out), "vkCreateSemaphore")
        out[0]
    }
    private val pool: Long = try {
        withStack { s ->
            val info = VkCommandPoolCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(queueFamily)
            val out = s.mallocLong(1)
            VulkanMemory.checkVk(VK10.vkCreateCommandPool(device, info, null, out), "vkCreateCommandPool")
            out[0]
        }
    } catch (t: Throwable) {
        VK10.vkDestroySemaphore(device, semaphore, null); throw t
    }
    private val inFlight = ArrayDeque<Slot>()
    private val free = ArrayDeque<Slot>()
    private var nextValue = 0L

    fun completedToken(): CompletionToken = completions.completedToken()
    fun isComplete(token: CompletionToken): Boolean = completions.isComplete(token)
    fun retire(token: CompletionToken, action: () -> Unit) = completions.retire(token, action)

    fun pollCompleted(): CompletionToken {
        if (inFlight.isNotEmpty()) recycle(
            withStack { s ->
                s.mallocLong(1).also {
                    VulkanMemory.checkVk(
                        VK12.vkGetSemaphoreCounterValue(device, semaphore, it),
                        "vkGetSemaphoreCounterValue",
                    )
                }[0]
            },
        )
        return completedToken()
    }

    fun submit(record: (VkCommandBuffer) -> Unit): CompletionToken = checkNotNull(submitIfNonEmpty { record(it); true })

    fun submitIfNonEmpty(record: (VkCommandBuffer) -> Boolean): CompletionToken? {
        pollCompleted()
        val slot = free.removeFirstOrNull() ?: withStack { s ->
            val out = s.mallocPointer(1)
            VulkanMemory.checkVk(
                VK10.vkAllocateCommandBuffers(
                    device,
                    VkCommandBufferAllocateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                        .commandPool(pool).level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1),
                    out,
                ),
                "vkAllocateCommandBuffers",
            )
            Slot(VkCommandBuffer(out[0], device))
        }
        VulkanMemory.checkVk(VK10.vkResetCommandBuffer(slot.cmd, 0), "vkResetCommandBuffer")
        withStack { s ->
            VulkanMemory.checkVk(
                VK10.vkBeginCommandBuffer(
                    slot.cmd,
                    VkCommandBufferBeginInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                        .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT),
                ),
                "vkBeginCommandBuffer",
            )
        }
        val value = nextValue + 1L
        try {
            val nonEmpty = record(slot.cmd)
            VulkanMemory.checkVk(VK10.vkEndCommandBuffer(slot.cmd), "vkEndCommandBuffer")
            if (!nonEmpty) {
                free.addLast(slot); return null
            }
            withStack { s ->
                val tl = VkTimelineSemaphoreSubmitInfo.calloc(s).sType(VK12.VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO)
                    .pSignalSemaphoreValues(s.longs(value))
                VulkanMemory.checkVk(
                    VK10.vkQueueSubmit(
                        queue,
                        VkSubmitInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO).pNext(tl.address())
                            .pCommandBuffers(s.pointers(slot.cmd)).pSignalSemaphores(s.longs(semaphore)),
                        VK10.VK_NULL_HANDLE,
                    ),
                    "vkQueueSubmit",
                )
            }
        } catch (t: Throwable) {
            free.addLast(slot); throw t
        }
        nextValue = value; slot.value = value; inFlight.addLast(slot)
        return completions.advanceSubmitted(value)
    }

    fun waitIdle() {
        VulkanMemory.checkVk(VK10.vkQueueWaitIdle(queue), "vkQueueWaitIdle"); recycle(nextValue)
    }

    private fun recycle(done: Long) {
        while (inFlight.firstOrNull()
                ?.let { it.value <= done } == true
        ) free.addLast(inFlight.removeFirst()); completions.complete(done)
    }

    override fun close() {
        waitIdle(); free.clear(); VK10.vkDestroyCommandPool(device, pool, null); VK10.vkDestroySemaphore(
            device,
            semaphore,
            null,
        )
    }

    private companion object {
        val nextContextId = AtomicLong(1_000_000L)
    }
}

@JvmRecord
data class BufferSlice(val buffer: Long, val offset: Long, val size: Long)

class VulkanContext private constructor(
    val vkPhysicalDevice: VkPhysicalDevice, val vkDevice: VkDevice,
    val graphicsQueueHandle: Long, val graphicsQueueFamily: Int, timestampPeriodHint: Double,
    private val commandSource: Supplier<out VkCommandBuffer?>,
    private val commandSink: Consumer<VkCommandBuffer?>,
    private val retirementSink: Consumer<Runnable>?,
    val vulkanDevice: VulkanDevice? = null,
    private val transientMemory: Supplier<TransientMemory>? = null,
    private val transientUploader: ((ByteBuffer, Long, Int) -> BufferSlice)? = null,
    val computeQueueHandle: Long = 0L, val computeQueueFamily: Int = -1,
    private val waitSemaphoreSink: ((Long, Long, Long) -> Unit)? = null,
) {
    init {
        require(graphicsQueueHandle != 0L)
    }

    private val completions = CompletionQueue(nextContextId.incrementAndGet())
    private var asyncQueue: AsyncComputeQueue? = null
    val hasAsyncCompute: Boolean get() = computeQueueHandle != 0L && computeQueueHandle != graphicsQueueHandle && computeQueueFamily >= 0
    val sharedComputeQueueFamilies: IntArray? = if (hasAsyncCompute && computeQueueFamily != graphicsQueueFamily) intArrayOf(
        graphicsQueueFamily,
        computeQueueFamily,
    ) else null
    val rayTracingPipelineEnabled: Boolean = vkDevice.capabilities.VK_KHR_ray_tracing_pipeline
    val invocationReorderEnabled: Boolean =
        rayTracingPipelineEnabled && vkDevice.capabilities.VK_NV_ray_tracing_invocation_reorder
    val shaderStages: Int =
        VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or if (rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
    val minUniformBufferOffsetAlignment: Long
    val maxPushDescriptors: Int
    val maxStorageBufferRange: Long
    val maxComputeWorkGroupCountX: Long
    val scratchAlignment: Long
    val timestampPeriod: Double

    init {
        val limits = withStack { s ->
            val push = VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(s)
                .sType(KHRPushDescriptor.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PUSH_DESCRIPTOR_PROPERTIES_KHR)
            val accel = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(s)
                .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_PROPERTIES_KHR)
                .pNext(push.address())
            val props = VkPhysicalDeviceProperties2.calloc(s).sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                .pNext(accel.address())
            VK11.vkGetPhysicalDeviceProperties2(vkPhysicalDevice, props)
            val l = props.properties().limits()
            longArrayOf(
                l.minUniformBufferOffsetAlignment(), push.maxPushDescriptors().toLong(),
                Integer.toUnsignedLong(l.maxStorageBufferRange()), Integer.toUnsignedLong(l.maxComputeWorkGroupCount(0)),
                maxOf(accel.minAccelerationStructureScratchOffsetAlignment().toLong(), 1L),
                java.lang.Double.doubleToRawLongBits(
                    if (timestampPeriodHint > 0.0) timestampPeriodHint else l.timestampPeriod().toDouble(),
                ),
            )
        }
        minUniformBufferOffsetAlignment = limits[0]
        maxPushDescriptors = limits[1].toInt()
        maxStorageBufferRange = limits[2]
        maxComputeWorkGroupCountX = limits[3]
        scratchAlignment = limits[4]
        timestampPeriod = java.lang.Double.longBitsToDouble(limits[5])
    }

    fun asyncCompute(): AsyncComputeQueue = asyncQueue ?: run {
        check(hasAsyncCompute) { "No separate compute queue" }
        AsyncComputeQueue(vkDevice, computeQueueHandle, computeQueueFamily, nextContextId.incrementAndGet()).also {
            asyncQueue = it
        }
    }

    fun closeAsyncCompute() {
        asyncQueue?.close(); asyncQueue = null
    }

    /** Runs on the compute queue beside the previous frame; this frame's shaders wait for it. Returns the frame's token. */
    fun submitAheadOfFrame(record: (VkCommandBuffer) -> Unit): CompletionToken {
        val queue = asyncCompute()
        val done = queue.submit(record)
        checkNotNull(waitSemaphoreSink)(queue.semaphore, done.value, shaderStages.toLong())
        return issueEngineToken()
    }

    fun uploadTransient(data: ByteBuffer, alignment: Long, usage: Int): BufferSlice =
        transientUploader?.invoke(data, alignment, usage)
            ?: checkNotNull(transientMemory).get().uploadStaging(data, alignment, usage)
                .let { BufferSlice((it.buffer() as VulkanGpuBuffer).vkBuffer(), it.offset(), it.length()) }

    fun allocateRecordingCommandBuffer(): VkCommandBuffer = checkNotNull(commandSource.get())
    fun enqueueOnEngineEncoder(commandBuffer: VkCommandBuffer?): CompletionToken {
        commandSink.accept(commandBuffer)
        return issueEngineToken()
    }

    private fun issueEngineToken(): CompletionToken =
        completions.issueToken().also { t -> retirementSink?.accept { completions.complete(t.value) } }

    fun lastSubmittedToken(): CompletionToken = completions.lastSubmittedToken()
    fun completedToken(): CompletionToken = completions.completedToken()
    fun isComplete(token: CompletionToken): Boolean =
        asyncQueue?.takeIf { token.contextId == it.tokenContextId }?.isComplete(token) ?: completions.isComplete(token)

    fun retire(token: CompletionToken, destroy: Runnable) {
        val async = asyncQueue
        if (async != null && token.contextId == async.tokenContextId) {
            async.retire(token, destroy::run); return
        }
        check(retirementSink != null || completions.isComplete(token)) { "No completion source" }
        completions.retire(token, destroy)
    }

    fun waitForDeviceIdle() = VulkanMemory.checkVk(VK10.vkDeviceWaitIdle(vkDevice), "vkDeviceWaitIdle")
    fun completeAfterDeviceIdle() = completions.completeAll()

    companion object {
        private val nextContextId = AtomicLong()
        private val listeners = ArrayList<Consumer<VulkanContext>>()
        @Volatile
        private var current: VulkanContext? = null
        @JvmStatic
        fun getCurrent(): VulkanContext? = current
        @JvmStatic
        fun register(context: VulkanContext) =
            synchronized(VulkanContext::class.java) { current = context; listeners.forEach { it.accept(context) } }

        @JvmStatic
        fun onRegistered(listener: Consumer<VulkanContext>) =
            synchronized(VulkanContext::class.java) { listeners += listener; current?.let(listener::accept) }

        @JvmStatic
        fun capture(device: VulkanDevice): VulkanContext? {
            val vkDevice = device.vkDevice()
            val phys = vkDevice.physicalDevice
            val qHandle = device.graphicsQueue().vkQueue().address()
            val qFamily = device.graphicsQueue().queueFamilyIndex()
            if (device.instance().vkInstance()
                    .address() == 0L || phys.address() == 0L || vkDevice.address() == 0L || qHandle == 0L || qFamily < 0
            ) return null
            val encoder = device.createCommandEncoder()
            val compute = device.computeQueue()
            val caps = vkDevice.capabilities
            LoggerFactory.getLogger("lumina-vk").info(
                "Features: RT {}, SER {}, OMM {}, async {}",
                caps.VK_KHR_ray_tracing_pipeline,
                caps.VK_NV_ray_tracing_invocation_reorder,
                caps.VK_EXT_opacity_micromap,
                compute.vkQueue().address() != qHandle,
            )
            return VulkanContext(
                phys,
                vkDevice,
                qHandle,
                qFamily,
                device.deviceInfo.timestampPeriod().toDouble(),
                encoder::allocateAndBeginTransientCommandBuffer,
                { cb ->
                    VulkanMemory.checkVk(
                        VK12.vkEndCommandBuffer(requireNotNull(cb)),
                        "vkEndCommandBuffer",
                    ); encoder.execute(cb)
                },
                { d -> encoder.queueForDestroy(d::run) },
                device,
                encoder::transientMemory,
                computeQueueHandle = compute.vkQueue().address(),
                computeQueueFamily = compute.queueFamilyIndex(),
                waitSemaphoreSink = encoder::waitSemaphore,
            )
        }

        @JvmStatic
        @JvmOverloads
        fun fromCapturedDevice(
            vkPhysicalDevice: VkPhysicalDevice, vkDevice: VkDevice, vkQueue: Long, graphicsQueueFamily: Int,
            commandBufferSource: Supplier<VkCommandBuffer>, commandBufferSink: Consumer<VkCommandBuffer>,
            completedSubmitRetirementSink: Consumer<Runnable>,
            transientUploader: ((ByteBuffer, Long, Int) -> BufferSlice)? = null,
            computeQueue: Long = 0L, computeQueueFamily: Int = -1,
        ): VulkanContext = VulkanContext(
            vkPhysicalDevice, vkDevice, vkQueue, graphicsQueueFamily, 0.0,
            commandBufferSource, { commandBufferSink.accept(requireNotNull(it)) }, completedSubmitRetirementSink,
            transientUploader = transientUploader, computeQueueHandle = computeQueue, computeQueueFamily = computeQueueFamily,
        )
    }
}
