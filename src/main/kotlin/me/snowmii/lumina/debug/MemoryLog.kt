package me.snowmii.lumina.debug

import com.mojang.blaze3d.systems.RenderSystem
import com.sun.management.OperatingSystemMXBean
import me.snowmii.lumina.engine.accel.DeviceLocalMemoryBudget
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.vk.GpuMemoryLedger
import me.snowmii.lumina.vk.VulkanContext
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import org.lwjgl.vulkan.VkPhysicalDevice
import org.slf4j.LoggerFactory
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import javax.management.ObjectName

internal object MemoryLog {
    private val logger = LoggerFactory.getLogger("lumina-memory")
    private val nmtCategory = Regex("""-\s+([A-Za-z ]+?) \(reserved=\d+KB, committed=(\d+)KB""")
    private val nmtTotal = Regex("""Total: reserved=\d+KB, committed=(\d+)KB""")
    private val capture = java.lang.Boolean.getBoolean("lumina.memoryCapture")
    private var nextGpuSample = 0L
    private var physical: VkPhysicalDevice? = null
    private var gpuBudget: DeviceLocalMemoryBudget? = null

    fun install() {
        if (capture) {
            logger.info("Memory capture pid={}", ProcessHandle.current().pid())
            mark("client.init")
            ClientTickEvents.END_CLIENT_TICK.register {
                val now = System.nanoTime()
                if (now - nextGpuSample >= 0L) {
                    nextGpuSample = now + 1_000_000_000L
                    mark("tick")
                }
            }
        }
        val seconds = Integer.getInteger("lumina.memoryLog", 0)
        if (seconds <= 0) return
        Thread({
            while (true) {
                Thread.sleep(seconds * 1000L)
                runCatching { logger.info(sample() + nmt()) }
            }
        }, "Lumina memory log").apply { isDaemon = true }.start()
    }

    @JvmStatic
    fun mark(phase: String) = mark(phase) { "" }

    fun mark(phase: String, details: () -> String) {
        if (!capture) return
        runCatching {
            val timestamp = java.time.Instant.now()
            val gpu = if (RenderSystem.isOnRenderThread()) vulkanUsage() else "not-render-thread"
            val detail = details()
            val description = if (detail.isEmpty()) sample() else sample() + " " + detail
            logger.info("phase={} utc={} {} vulkan heaps (usage/budget MiB)={}", phase, timestamp, description, gpu)
        }.onFailure { logger.warn("Unable to sample memory at {}", phase, it) }
    }

    private fun vulkanUsage(): String {
        val device = VulkanContext.getCurrent()?.vkPhysicalDevice ?: return "no-device"
        if (physical !== device) {
            gpuBudget = DeviceLocalMemoryBudget.create(device)
            physical = device
        }
        val heaps = gpuBudget?.heaps()?.joinToString(" ") {
            val kind = if (it.deviceLocal) "local" else "nonlocal"
            "${it.index}:$kind:${mib(it.usage)}/${mib(it.budget)}"
        } ?: "unsupported"
        return "$heaps; breakdown MiB: ${GpuMemoryLedger.describe(device)}; ${TerrainAccel.memorySummary()}"
    }

    private fun mib(bytes: Long) = bytes shr 20

    private fun sample(): String {
        val os = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
        val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
        val nonHeap = ManagementFactory.getMemoryMXBean().nonHeapMemoryUsage
        val pools = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java)
            .joinToString(" ") { "${it.name}=${mib(it.memoryUsed)}" }
        return "process commit ${mib(os.committedVirtualMemorySize)} MiB, heap used ${mib(heap.used)}" +
            " committed ${mib(heap.committed)} max ${mib(heap.max)}, non-heap ${mib(nonHeap.committed)}," +
            " nio $pools MiB"
    }

    private fun nmt(): String {
        val text = runCatching {
            ManagementFactory.getPlatformMBeanServer().invoke(ObjectName("com.sun.management:type=DiagnosticCommand"),
                "vmNativeMemory", arrayOf<Any>(arrayOf("summary")), arrayOf(Array<String>::class.java.name)) as String
        }.getOrNull() ?: return ""
        val total = nmtTotal.find(text)?.groupValues?.get(1)?.toLong() ?: return ""
        val top = nmtCategory.findAll(text).map { it.groupValues[1].trim() to it.groupValues[2].toLong() }
            .sortedByDescending { it.second }.take(5).joinToString(", ") { "${it.first} ${it.second shr 10}" }
        return ", NMT committed ${total shr 10} MiB ($top)"
    }
}
