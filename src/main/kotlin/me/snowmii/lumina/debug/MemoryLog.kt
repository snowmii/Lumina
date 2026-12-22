package me.snowmii.lumina.debug

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.GpuMemoryLedger
import net.minecraft.util.Util
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicBoolean

object MemoryLog {
    private val logger = LoggerFactory.getLogger("lumina-memory")
    private val enabled = java.lang.Boolean.getBoolean("lumina.debug.memoryLog")
    private val tickPending = AtomicBoolean()
    var extraInfo: () -> String = { "" }

    fun install() {
        if (!enabled) return
        GpuMemoryLedger.trackOwners = true
        mark("installed")
    }

    @JvmStatic
    fun mark(phase: String) {
        if (!enabled) return
        enqueue(phase, null)
    }

    fun tick() {
        if (!enabled || !tickPending.compareAndSet(false, true)) return
        enqueue("tick", tickPending)
    }

    private fun enqueue(phase: String, pending: AtomicBoolean?) {
        Util.backgroundExecutor().execute {
            try {
                logger.info("[{}] {}", phase, sample())
            } finally {
                pending?.set(false)
            }
        }
    }

    private fun sample(): String {
        val rt = Runtime.getRuntime()
        val heapMb = (rt.totalMemory() - rt.freeMemory()) shr 20
        val nonHeapMb = ManagementFactory.getMemoryMXBean().nonHeapMemoryUsage.used shr 20
        val heaps = VulkanContext.getCurrent()?.let { GpuMemoryLedger.sampleHeaps(it.vkDevice) }.orEmpty()
        val extra = extraInfo()
        val ledger = if (heaps.isNotEmpty()) GpuMemoryLedger.describe(heaps) else ""
        return buildString {
            append("heap=").append(heapMb).append("M nonHeap=").append(nonHeapMb).append('M')
            if (extra.isNotEmpty()) append(' ').append(extra)
            if (ledger.isNotEmpty()) append(" | ").append(ledger)
        }
    }
}
