package me.snowmii.lumina.vk.debug

import com.mojang.renderpearl.backend.vulkan.VulkanDebug
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.withStack
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTDeviceFault
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDebugUtilsLabelEXT
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceFaultAddressInfoEXT
import org.lwjgl.vulkan.VkDeviceFaultCountsEXT
import org.lwjgl.vulkan.VkDeviceFaultInfoEXT
import org.lwjgl.vulkan.VkQueryPoolCreateInfo
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.slf4j.LoggerFactory
import java.nio.ByteOrder
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Profiler private constructor(private val context: VulkanContext, config: Config) : AutoCloseable {
    @JvmRecord
    data class ProfileLabel(val id: Int, val name: String) { init {
        require(id >= 0 && name.isNotBlank())
    }
    }

    @JvmRecord
    data class ProfileSpan(
        val id: Long, val frame: Long, val label: ProfileLabel, val domain: Domain,
        val lane: Long, val parent: Long, val startTick: Long, val durationNanos: Long,
    ) {
        enum class Domain { CPU, GPU }
    }

    data class ProfileSnapshot(
        @get:JvmName("sequence") val sequence: Long, @get:JvmName("gpuNanosPerTick") val gpuNanosPerTick: Double,
        @get:JvmName("spans") val spans: List<ProfileSpan>, @get:JvmName("pendingGpuSpans") val pendingGpuSpans: Int,
        @get:JvmName("droppedGpuSpans") val droppedGpuSpans: Long,
    )

    @JvmRecord
    data class Config(val gpuSpanCapacity: Int) { init {
        require(gpuSpanCapacity >= 1)
    }
    }

    fun interface Scope : AutoCloseable {
        override fun close()
    }

    fun interface GpuSpan {
        fun end(commandBuffer: VkCommandBuffer)
    }

    private inner class CpuState(
        val id: Long,
        val frame: Long,
        val label: ProfileLabel,
        val parent: Long,
        val lane: Long,
        val start: Long,
        val stack: ArrayDeque<CpuState>,
    ) : Scope {
        private var ended = false
        override fun close() {
            if (ended) return
            check(stack.peekLast() === this) { "CPU scopes must close LIFO" }
            ended = true; stack.removeLast()
            completedCpu.add(
                ProfileSpan(
                    id,
                    frame,
                    label,
                    ProfileSpan.Domain.CPU,
                    lane,
                    parent,
                    start,
                    System.nanoTime() - start,
                ),
            )
        }
    }

    private inner class GpuState(
        val id: Long,
        val frame: Long,
        val label: ProfileLabel,
        val parent: Long,
        val slot: Int,
        val stack: ArrayDeque<GpuState>,
    ) : GpuSpan {
        private var ended = false
        override fun end(commandBuffer: VkCommandBuffer) {
            synchronized(this@Profiler) {
                if (ended) return
                check(!closed) { "profiler is closed" }
                check(stack.peekLast() === this) { "GPU scopes must close LIFO" }
                ended = true; stack.removeLast()
                VK10.vkCmdWriteTimestamp(commandBuffer, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, slot * 2 + 1)
                queryState[slot] = QUERY_ENDED
            }
        }
    }

    private class GpuFrameState(
        val spans: ArrayList<ProfileSpan> = ArrayList(),
        var pending: Int = 0,
        var dropped: Boolean = false,
    )

    private val queryState = ByteArray(config.gpuSpanCapacity)
    private val gpuStates = arrayOfNulls<GpuState>(config.gpuSpanCapacity)
    private val gpuFrames = LinkedHashMap<Long, GpuFrameState>()
    private val labels = ConcurrentHashMap<String, ProfileLabel>()
    private val nextLabel = AtomicInteger()
    private val nextSpan = AtomicLong(1L)
    private val completedCpu = ConcurrentLinkedQueue<ProfileSpan>()
    private val cpuStack = ThreadLocal.withInitial { ArrayDeque<CpuState>() }
    private val gpuStack = ThreadLocal.withInitial { ArrayDeque<GpuState>() }
    private val timestampPeriod = context.timestampPeriod
    private val timestampMask: Long = withStack { s ->
        val counts = s.callocInt(1).also { VK10.vkGetPhysicalDeviceQueueFamilyProperties(context.vkPhysicalDevice, it, null) }
        val families = VkQueueFamilyProperties.calloc(counts[0], s)
            .also { VK10.vkGetPhysicalDeviceQueueFamilyProperties(context.vkPhysicalDevice, counts, it) }
        val bits = families[context.graphicsQueueFamily].timestampValidBits().also { check(it != 0) { "no timestamp support" } }
        if (bits == Long.SIZE_BITS) -1L else (1L shl bits) - 1L
    }
    private val queryPool: Long = withStack { s ->
        val info = VkQueryPoolCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
            .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP).queryCount(config.gpuSpanCapacity * 2)
        s.mallocLong(1)
            .also { VulkanMemory.checkVk(VK10.vkCreateQueryPool(context.vkDevice, info, null, it), "vkCreateQueryPool") }[0]
    }
    @Volatile
    private var frame = 0L
    private var sequence = 0L
    private var droppedGpuSpans = 0L

    @Volatile
    private var closed = false

    fun label(name: String?): ProfileLabel = requireNotNull(name).let {
        require(it.isNotBlank()); labels.computeIfAbsent(it) { n ->
        ProfileLabel(
            nextLabel.getAndIncrement(),
            n,
        )
    }
    }

    fun advanceFrame(frame: Long) {
        check(!closed); this.frame = frame
    }

    fun gpuElapsedNanos(beginTick: Long, endTick: Long): Long =
        (((endTick - beginTick) and timestampMask) * timestampPeriod).toLong()

    fun cpu(label: ProfileLabel): Scope {
        check(!closed)
        return cpuStack.get().let { s ->
            CpuState(
                nextSpan.getAndIncrement(),
                frame,
                label,
                s.peekLast()?.id ?: 0L,
                Thread.currentThread().threadId(),
                System.nanoTime(),
                s,
            ).also(s::addLast)
        }
    }

    fun gpu(commandBuffer: VkCommandBuffer, label: ProfileLabel): Scope =
        gpuBegin(commandBuffer, label).let { if (it === droppedGpuSpan) droppedScope else Scope { it.end(commandBuffer) } }

    @Synchronized
    fun gpuBegin(commandBuffer: VkCommandBuffer, label: ProfileLabel): GpuSpan {
        check(!closed)
        val slot = queryState.indexOf(QUERY_FREE)
        if (slot < 0) {
            droppedGpuSpans++; gpuFrames.getOrPut(frame, ::GpuFrameState).dropped = true; return droppedGpuSpan
        }
        val stack = gpuStack.get()
        val state = GpuState(nextSpan.getAndIncrement(), frame, label, stack.peekLast()?.id ?: 0L, slot, stack)
        gpuStates[slot] = state; gpuFrames.getOrPut(frame, ::GpuFrameState).pending++; queryState[slot] =
            QUERY_OPEN; stack.addLast(state)
        VK12.vkResetQueryPool(context.vkDevice, queryPool, slot * 2, 2)
        VK10.vkCmdWriteTimestamp(commandBuffer, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, slot * 2)
        return state
    }

    @Synchronized
    fun collect(): ProfileSnapshot {
        check(!closed)
        val out = ArrayList<ProfileSpan>()
        while (true) out += completedCpu.poll() ?: break
        pollGpu()
        val iter = gpuFrames.entries.iterator()
        while (iter.hasNext()) {
            val (id, f) = iter.next(); if (id == frame || f.pending != 0) continue; if (!f.dropped) out.addAll(f.spans); iter.remove()
        }
        return ProfileSnapshot(
            ++sequence,
            timestampPeriod,
            out.toList(),
            queryState.count { it != QUERY_FREE },
            droppedGpuSpans,
        )
    }

    private fun pollGpu() = withStack { s ->
        val results = s.malloc(32 * 32).order(ByteOrder.nativeOrder())
        var slot = 0
        while (slot < queryState.size) {
            if (queryState[slot] != QUERY_ENDED) {
                slot++; continue
            }
            val first = slot++
            while (slot < queryState.size && queryState[slot] == QUERY_ENDED && slot - first < 32) slot++
            results.clear().limit((slot - first) * 32)
            val rc = VK10.vkGetQueryPoolResults(
                context.vkDevice,
                queryPool,
                first * 2,
                (slot - first) * 2,
                results,
                16L,
                VK10.VK_QUERY_RESULT_64_BIT or VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT,
            )
            if (rc != VK10.VK_SUCCESS && rc != VK10.VK_NOT_READY) continue
            for (q in first..<slot) {
                val off = (q - first) * 32
                if (results.getLong(off + 8) == 0L || results.getLong(off + 24) == 0L) continue
                val start = results.getLong(off)
                val end = results.getLong(off + 16)
                val st = checkNotNull(gpuStates[q])
                gpuFrames.getValue(st.frame).apply {
                    spans += ProfileSpan(
                        st.id,
                        st.frame,
                        st.label,
                        ProfileSpan.Domain.GPU,
                        context.graphicsQueueHandle,
                        st.parent,
                        start,
                        gpuElapsedNanos(start, end),
                    ); pending--
                }
                gpuStates[q] = null; queryState[q] = QUERY_FREE
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true; context.waitForDeviceIdle(); VK10.vkDestroyQueryPool(context.vkDevice, queryPool, null)
        }
    }

    companion object {
        private val droppedScope = Scope {}
        private val droppedGpuSpan = GpuSpan {}
        private const val QUERY_FREE: Byte = 0
        private const val QUERY_OPEN: Byte = 1
        private const val QUERY_ENDED: Byte = 2
        @JvmStatic
        fun create(context: VulkanContext, config: Config): Profiler = Profiler(context, config)
    }
}

object GpuBreadcrumbs {
    private val logger = LoggerFactory.getLogger("lumina-breadcrumbs")
    internal val enabled =
        java.lang.Boolean.getBoolean("lumina.debug.gpuMarkers") || java.lang.Boolean.getBoolean("lumina.debug.deviceFault")
    @Volatile
    private var device: VkDevice? = null

    @Volatile
    private var debug: VulkanDebug? = null

    @Volatile
    private var checkpoints: CheckpointExtension.CheckpointStorage? = null

    @JvmStatic
    fun install(vulkanDevice: VulkanDevice, storage: CheckpointExtension.CheckpointStorage) {
        if (enabled) {
            device = vulkanDevice.vkDevice(); debug = vulkanDevice.instance().debug(); checkpoints = storage
        }
    }

    fun begin(cb: VkCommandBuffer, label: String) {
        checkpoints?.recordCheckpoint(cb, CheckpointExtension.CheckpointType.BEGIN_RENDER_PASS) { label }
        val dbg = debug
        if (dbg != null && dbg.enabled()) dbg.beginDebugGroup(cb) { label }
        else if (cb.capabilitiesInstance.vkCmdBeginDebugUtilsLabelEXT != 0L) withStack { s ->
            EXTDebugUtils.vkCmdBeginDebugUtilsLabelEXT(
                cb,
                VkDebugUtilsLabelEXT.calloc(s).sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT)
                    .pLabelName(s.UTF8(label)),
            )
        }
    }

    fun end(cb: VkCommandBuffer, label: String) {
        checkpoints?.recordCheckpoint(cb, CheckpointExtension.CheckpointType.END_RENDER_PASS) { label }
        val dbg = debug
        if (dbg != null && dbg.enabled()) dbg.endDebugGroup(cb)
        else if (cb.capabilitiesInstance.vkCmdEndDebugUtilsLabelEXT != 0L) EXTDebugUtils.vkCmdEndDebugUtilsLabelEXT(cb)
    }

    @JvmStatic
    fun report() {
        val active = device ?: return
        if (active.capabilities.vkGetDeviceFaultInfoEXT == 0L) return
        withStack { s ->
            val counts = VkDeviceFaultCountsEXT.calloc(s).`sType$Default`()
            EXTDeviceFault.vkGetDeviceFaultInfoEXT(active, counts, null)
            val addresses = VkDeviceFaultAddressInfoEXT.calloc(counts.addressInfoCount(), s)
            val info = VkDeviceFaultInfoEXT.calloc(s).`sType$Default`().pAddressInfos(addresses)
            counts.vendorInfoCount(0).vendorBinarySize(0L)
            logger.error(
                "Device fault ({}): {}",
                EXTDeviceFault.vkGetDeviceFaultInfoEXT(active, counts, info),
                info.descriptionString(),
            )
            for (a in addresses) logger.error(
                "  fault type {} at 0x{} (prec {}): {}",
                a.addressType(),
                java.lang.Long.toHexString(a.reportedAddress()),
                a.addressPrecision(),
                DeviceBuffer.describeAddress(a.reportedAddress()),
            )
        }
    }
}
