package me.snowmii.lumina.debug

import com.mojang.blaze3d.systems.RenderSystem
import com.sun.management.OperatingSystemMXBean
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.accel.TerrainAccel
import me.snowmii.lumina.engine.accel.terrain.RequestedSectionMesher
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.GpuMemoryLedger
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import org.slf4j.LoggerFactory
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.management.ObjectName

internal object MemoryLog {
    private val logger = LoggerFactory.getLogger("lumina-memory")
    private val nmtCategory = Regex("""-\s+([A-Za-z ]+?) \(reserved=\d+KB, committed=(\d+)KB""")
    private val nmtTotal = Regex("""Total: reserved=\d+KB, committed=(\d+)KB""")
    private val capture = java.lang.Boolean.getBoolean("lumina.memoryCapture")
    private val worker = Executors.newSingleThreadExecutor { work ->
        Thread.ofPlatform().daemon().name("Lumina memory capture").unstarted(work)
    }
    private val tickPending = AtomicBoolean()
    private var nextGpuSample = 0L

    fun install() {
        if (capture) {
            logger.info("Memory capture pid={}", ProcessHandle.current().pid())
            mark("client.init")
            ClientTickEvents.END_CLIENT_TICK.register {
                val now = System.nanoTime()
                if (now - nextGpuSample >= 0L && tickPending.compareAndSet(false, true)) {
                    nextGpuSample = now + 1_000_000_000L
                    LuminaFrameProfiler.captureCpu(LuminaFrameProfiler.Zone.MEMORY_SNAPSHOT).use {
                        enqueue("tick", tickPending)
                    }
                }
            }
        }
        val seconds = Integer.getInteger("lumina.memoryLog", 0)
        if (seconds <= 0) return
        Thread(
            {
                while (true) {
                    Thread.sleep(seconds * 1000L)
                    runCatching { logger.info(sample() + nmt()) }
                }
            },
            "Lumina memory log",
        ).apply { isDaemon = true }.start()
    }

    @JvmStatic
    fun mark(phase: String) {
        if (capture) enqueue(phase)
    }

    private fun enqueue(phase: String, pending: AtomicBoolean? = null) {
        runCatching {
            val timestamp = Instant.now()
            val renderThread = RenderSystem.isOnRenderThread()
            val heaps = if (renderThread) {
                VulkanContext.getCurrent()?.requireVkDevice()?.let(GpuMemoryLedger::sampleHeaps)
            } else null
            val terrain = if (heaps != null) TerrainAccel.memorySummary() else null
            val textureCapacity = if (heaps != null) HardwarePathTracer.textureCapacity() else 0
            val scratch = if (renderThread) RequestedSectionMesher.retainedScratchBytes() else 0L
            val packets = if (renderThread) Lumina.luminaRenderer.terrainQueuedPacketBytes() else 0L
            worker.execute {
                try {
                    val sampleTime = Instant.now()
                    val gpu = when {
                        heaps != null -> "${GpuMemoryLedger.describe(heaps)}; $terrain; tracer-texture-capacity=$textureCapacity"
                        renderThread -> "no-device"
                        else -> "not-render-thread"
                    }
                    val description = if (renderThread) {
                        "${sample()} terrain-capture-scratch=$scratch B terrain-queued-packets=$packets B"
                    } else sample()
                    logger.info(
                        "phase={} utc={} {} vulkan heaps (usage/budget MiB)={} sample-utc={}",
                        phase, timestamp, description, gpu, sampleTime,
                    )
                } catch (failure: Exception) {
                    logger.warn("Unable to sample memory at {}", phase, failure)
                } finally {
                    pending?.set(false)
                }
            }
        }.onFailure {
            pending?.set(false)
            logger.warn("Unable to sample memory at {}", phase, it)
        }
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
            ManagementFactory.getPlatformMBeanServer().invoke(
                ObjectName("com.sun.management:type=DiagnosticCommand"),
                "vmNativeMemory", arrayOf<Any>(arrayOf("summary")), arrayOf(Array<String>::class.java.name),
            ) as String
        }.getOrNull() ?: return ""
        val total = nmtTotal.find(text)?.groupValues?.get(1)?.toLong() ?: return ""
        val top = nmtCategory.findAll(text).map { it.groupValues[1].trim() to it.groupValues[2].toLong() }
            .sortedByDescending { it.second }.take(5).joinToString(", ") { "${it.first} ${it.second shr 10}" }
        return ", NMT committed ${total shr 10} MiB ($top)"
    }
}
