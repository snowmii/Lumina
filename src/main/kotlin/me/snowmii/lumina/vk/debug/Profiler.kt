package me.snowmii.lumina.vk.debug

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkQueryPoolCreateInfo
import org.lwjgl.vulkan.VkQueueFamilyProperties
import java.nio.ByteOrder
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Profiler private constructor(private val context: VulkanContext, config: Config) : AutoCloseable {
    @JvmRecord
    data class ProfileLabel(val id: Int, val name: String) {
        init {
            require(id >= 0) { "id must be >= 0" }
            require(name.isNotBlank()) { "name must not be blank" }
        }
    }

    @JvmRecord
    data class ProfileSpan(
        val id: Long,
        val frame: Long,
        val label: ProfileLabel,
        val domain: Domain,
        val lane: Long,
        val parent: Long,
        val startTick: Long,
        val durationNanos: Long,
    ) {
        enum class Domain { CPU, GPU }
    }

    class ProfileSnapshot(
        @get:JvmName("sequence") val sequence: Long,
        @get:JvmName("gpuNanosPerTick") val gpuNanosPerTick: Double,
        spans: List<ProfileSpan>,
        @get:JvmName("pendingGpuSpans") val pendingGpuSpans: Int,
        @get:JvmName("droppedGpuSpans") val droppedGpuSpans: Long,
    ) {
        @get:JvmName("spans")
        val spans: List<ProfileSpan> = spans.toList()

        override fun equals(other: Any?): Boolean =
            other is ProfileSnapshot && sequence == other.sequence &&
                gpuNanosPerTick.compareTo(other.gpuNanosPerTick) == 0 && spans == other.spans &&
                pendingGpuSpans == other.pendingGpuSpans && droppedGpuSpans == other.droppedGpuSpans

        override fun hashCode(): Int {
            var hash = sequence.hashCode()
            hash = 31 * hash + gpuNanosPerTick.hashCode()
            hash = 31 * hash + spans.hashCode()
            hash = 31 * hash + pendingGpuSpans
            return 31 * hash + droppedGpuSpans.hashCode()
        }

        override fun toString(): String = "ProfileSnapshot[sequence=$sequence, gpuNanosPerTick=$gpuNanosPerTick, " +
            "spans=$spans, pendingGpuSpans=$pendingGpuSpans, droppedGpuSpans=$droppedGpuSpans]"
    }

    @JvmRecord
    data class Config(val gpuSpanCapacity: Int) {
        init {
            require(gpuSpanCapacity >= 1) { "gpuSpanCapacity must be >= 1" }
        }

        companion object {
            @JvmField
            val DEFAULT = Config(1024)
        }
    }

    fun interface Scope : AutoCloseable {
        override fun close()
    }

    fun interface GpuSpan {
        fun end(commandBuffer: VkCommandBuffer)
    }

    private val queryState = ByteArray(config.gpuSpanCapacity)
    private val gpuStates = arrayOfNulls<GpuState>(config.gpuSpanCapacity)
    private val gpuFrames = LinkedHashMap<Long, GpuFrameState>()
    private val labels = ConcurrentHashMap<String, ProfileLabel>()
    private val nextLabel = AtomicInteger()
    private val nextSpan = AtomicLong(1L)
    private val completedCpu = ConcurrentLinkedQueue<ProfileSpan>()
    private val cpuStack = ThreadLocal.withInitial { ArrayDeque<CpuState>() }
    private val gpuStack = ThreadLocal.withInitial { ArrayDeque<GpuState>() }
    private val timestampPeriod = if (context.timestampPeriod > 0.0) {
        context.timestampPeriod
    } else {
        MemoryStack.stackPush().use { stack ->
            val properties = VkPhysicalDeviceProperties.calloc(stack)
            VK10.vkGetPhysicalDeviceProperties(context.requireVkPhysicalDevice(), properties)
            properties.limits().timestampPeriod().toDouble()
        }
    }
    private val timestampMask = MemoryStack.stackPush().use { stack ->
        val count = stack.callocInt(1)
        val physicalDevice = context.requireVkPhysicalDevice()
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, count, null)
        val families = VkQueueFamilyProperties.calloc(count[0], stack)
        VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, count, families)
        val validBits = families[context.graphicsQueueFamily].timestampValidBits()
        check(validBits != 0) { "graphics queue does not support timestamps" }
        if (validBits == Long.SIZE_BITS) -1L else (1L shl validBits) - 1L
    }
    private val queryPool = createQueryPool(config.gpuSpanCapacity)

    @Volatile
    private var snapshot = ProfileSnapshot(0L, timestampPeriod, emptyList(), 0, 0L)

    @Volatile
    private var frame = 0L
    private var sequence = 0L
    private var droppedGpuSpans = 0L

    @Volatile
    private var closed = false

    private fun createQueryPool(gpuSpanCapacity: Int): Long = MemoryStack.stackPush().use { stack ->
        val info = VkQueryPoolCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
            .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
            .queryCount(gpuSpanCapacity * 2)
        val output = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateQueryPool(context.requireVkDevice(), info, null, output), "vkCreateQueryPool")
        output[0]
    }

    fun label(name: String?): ProfileLabel {
        require(!name.isNullOrBlank()) { "name must not be blank" }
        return labels.computeIfAbsent(name) { ProfileLabel(nextLabel.getAndIncrement(), it) }
    }

    @Synchronized
    fun beginFrame(frame: Long) {
        checkOpen()
        this.frame = frame
        collect()
    }

    internal fun advanceFrame(frame: Long) {
        checkOpen()
        this.frame = frame
    }

    @Synchronized
    internal fun collect(): ProfileSnapshot {
        checkOpen()
        val completed = ArrayList<ProfileSpan>()
        while (true) completed.add(completedCpu.poll() ?: break)
        pollGpu()
        val frames = gpuFrames.entries.iterator()
        while (frames.hasNext()) {
            val (frameId, gpuFrame) = frames.next()
            if (frameId == frame || gpuFrame.pending != 0) continue
            if (!gpuFrame.dropped) completed.addAll(gpuFrame.spans)
            frames.remove()
        }
        val pending = queryState.count { it != QUERY_FREE }
        return ProfileSnapshot(++sequence, timestampPeriod, completed, pending, droppedGpuSpans).also { snapshot = it }
    }

    fun cpu(label: ProfileLabel): Scope {
        checkOpen()
        val stack = cpuStack.get()
        val state = CpuState(
            nextSpan.getAndIncrement(), frame, label, stack.peekLast()?.id ?: 0L,
            Thread.currentThread().threadId(), System.nanoTime(), stack,
        )
        stack.addLast(state)
        return state
    }

    fun gpu(commandBuffer: VkCommandBuffer, label: ProfileLabel): Scope {
        val span = gpuBegin(commandBuffer, label)
        return if (span === droppedGpuSpan) droppedScope else Scope { span.end(commandBuffer) }
    }

    @Synchronized
    fun gpuBegin(commandBuffer: VkCommandBuffer, label: ProfileLabel): GpuSpan {
        checkOpen()
        val slot = queryState.indexOf(QUERY_FREE)
        if (slot < 0) {
            droppedGpuSpans++
            gpuFrames.getOrPut(frame, ::GpuFrameState).dropped = true
            return droppedGpuSpan
        }
        val stack = gpuStack.get()
        val state = GpuState(nextSpan.getAndIncrement(), frame, label, stack.peekLast()?.id ?: 0L, slot, stack)
        gpuStates[slot] = state
        gpuFrames.getOrPut(frame, ::GpuFrameState).pending++
        queryState[slot] = QUERY_OPEN
        stack.addLast(state)
        val firstQuery = slot * 2
        VK12.vkResetQueryPool(context.requireVkDevice(), queryPool, firstQuery, 2)
        VK10.vkCmdWriteTimestamp(commandBuffer, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, firstQuery)
        return state
    }

    fun snapshot(): ProfileSnapshot = snapshot

    fun gpuElapsedNanos(beginTick: Long, endTick: Long): Long =
        (((endTick - beginTick) and timestampMask) * timestampPeriod).toLong()

    private fun pollGpu() {
        MemoryStack.stackPush().use { stack ->
            val results = stack.malloc(GPU_POLL_BATCH_SIZE * GPU_RESULT_BYTES).order(ByteOrder.nativeOrder())
            var slot = 0
            while (slot < queryState.size) {
                if (queryState[slot] != QUERY_ENDED) {
                    slot++
                    continue
                }
                val first = slot++
                while (slot < queryState.size && queryState[slot] == QUERY_ENDED && slot - first < GPU_POLL_BATCH_SIZE) {
                    slot++
                }
                results.clear().limit((slot - first) * GPU_RESULT_BYTES)
                val result = VK10.vkGetQueryPoolResults(
                    context.requireVkDevice(), queryPool, first * 2, (slot - first) * 2, results,
                    2L * Long.SIZE_BYTES,
                    VK10.VK_QUERY_RESULT_64_BIT or VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT,
                )
                if (result != VK10.VK_SUCCESS && result != VK10.VK_NOT_READY) continue
                for (readySlot in first until slot) {
                    val offset = (readySlot - first) * GPU_RESULT_BYTES
                    if (results.getLong(offset + 8) == 0L || results.getLong(offset + 24) == 0L) continue
                    val start = results.getLong(offset)
                    val end = results.getLong(offset + 16)
                    val state = checkNotNull(gpuStates[readySlot])
                    val gpuFrame = gpuFrames.getValue(state.frame)
                    gpuFrame.spans.add(
                        ProfileSpan(
                            state.id, state.frame, state.label, ProfileSpan.Domain.GPU,
                            context.graphicsQueueHandle, state.parent, start, gpuElapsedNanos(start, end),
                        ),
                    )
                    gpuFrame.pending--
                    gpuStates[readySlot] = null
                    queryState[readySlot] = QUERY_FREE
                }
            }
        }
    }

    private fun checkOpen() {
        check(!closed) { "profiler is closed" }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        context.waitForDeviceIdle()
        VK10.vkDestroyQueryPool(context.requireVkDevice(), queryPool, null)
    }

    private inner class CpuState(
        val id: Long,
        private val frame: Long,
        private val label: ProfileLabel,
        private val parent: Long,
        private val lane: Long,
        private val start: Long,
        private val stack: ArrayDeque<CpuState>,
    ) : Scope {
        private var ended = false

        override fun close() {
            if (ended) return
            check(stack.peekLast() === this) { "CPU profile scopes must close in LIFO order" }
            ended = true
            stack.removeLast()
            completedCpu.add(
                ProfileSpan(
                    id, frame, label, ProfileSpan.Domain.CPU, lane, parent, start, System.nanoTime() - start,
                ),
            )
        }
    }

    private inner class GpuState(
        val id: Long,
        val frame: Long,
        val label: ProfileLabel,
        val parent: Long,
        private val slot: Int,
        private val stack: ArrayDeque<GpuState>,
    ) : GpuSpan {
        private var ended = false

        override fun end(commandBuffer: VkCommandBuffer) {
            synchronized(this@Profiler) {
                if (ended) return
                checkOpen()
                check(stack.peekLast() === this) { "GPU profile scopes must close in LIFO order" }
                ended = true
                stack.removeLast()
                VK10.vkCmdWriteTimestamp(commandBuffer, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, slot * 2 + 1)
                queryState[slot] = QUERY_ENDED
            }
        }
    }

    private class GpuFrameState {
        val spans = ArrayList<ProfileSpan>()
        var pending = 0
        var dropped = false
    }

    companion object {
        private val droppedScope = Scope {}
        private val droppedGpuSpan = GpuSpan {}
        private const val QUERY_FREE: Byte = 0
        private const val QUERY_OPEN: Byte = 1
        private const val QUERY_ENDED: Byte = 2
        private const val GPU_POLL_BATCH_SIZE = 32
        private const val GPU_RESULT_BYTES = 4 * Long.SIZE_BYTES

        @JvmStatic
        fun create(context: VulkanContext, config: Config): Profiler = Profiler(context, config)
    }
}
