package me.snowmii.lumina

import com.sun.management.OperatingSystemMXBean
import org.slf4j.LoggerFactory
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import javax.management.ObjectName

/**
 * Periodic process memory breakdown (-Dlumina.memoryLog=<seconds>). Process commit on Windows is
 * the private bytes Task Manager's commit column shows; the gap to heap + NMT is native memory the
 * JVM cannot see (driver, LWJGL malloc, DLSS). NMT needs -XX:NativeMemoryTracking=summary.
 */
internal object MemoryLog {
    private val logger = LoggerFactory.getLogger("lumina-memory")
    private val nmtCategory = Regex("""-\s+([A-Za-z ]+?) \(reserved=\d+KB, committed=(\d+)KB""")
    private val nmtTotal = Regex("""Total: reserved=\d+KB, committed=(\d+)KB""")

    fun install() {
        val seconds = Integer.getInteger("lumina.memoryLog", 0)
        if (seconds <= 0) return
        Thread({
            while (true) {
                Thread.sleep(seconds * 1000L)
                runCatching { logger.info(sample()) }
            }
        }, "Lumina memory log").apply { isDaemon = true }.start()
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
            " nio $pools MiB${nmt()}"
    }

    /** NMT committed total and its five largest categories, or nothing when tracking is off. */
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
