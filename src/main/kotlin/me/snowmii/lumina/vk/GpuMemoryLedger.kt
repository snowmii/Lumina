package me.snowmii.lumina.vk

import me.snowmii.lumina.engine.accel.DeviceLocalMemoryBudget
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.util.vma.VmaBudget
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import java.util.concurrent.ConcurrentHashMap

/** Device memory by owner: Lumina's own allocations, Minecraft's textures, and Minecraft's VMA heap totals. */
object GpuMemoryLedger {
    private class Entry(val owner: String, val bytes: Long, val heap: Int)

    private val lumina = ConcurrentHashMap<Long, Entry>()
    private val minecraftTextures = ConcurrentHashMap<Long, Entry>()

    @Volatile
    private var minecraftAllocator = 0L

    @JvmStatic
    fun setMinecraftAllocator(vma: Long) {
        minecraftAllocator = vma
    }

    fun record(memory: Long, bytes: Long, physical: VkPhysicalDevice, memoryTypeIndex: Int) {
        lumina[memory] = Entry(callerOwner(), bytes, heapOf(physical, memoryTypeIndex))
    }

    fun release(memory: Long) {
        lumina.remove(memory)
    }

    @JvmStatic
    fun recordMinecraftTexture(allocation: Long, label: String?) {
        val vma = minecraftAllocator
        if (vma == 0L || allocation == 0L) return
        MemoryStack.stackPush().use { stack ->
            val info = VmaAllocationInfo.calloc(stack)
            Vma.vmaGetAllocationInfo(vma, allocation, info)
            minecraftTextures[allocation] = Entry(label ?: "unnamed", info.size(), -1)
        }
    }

    @JvmStatic
    fun releaseMinecraftTexture(allocation: Long) {
        minecraftTextures.remove(allocation)
    }

    /** One line per device-local heap: driver usage and budget, Minecraft's VMA, Lumina owners, and the untracked rest. */
    fun describe(physical: VkPhysicalDevice): String = MemoryStack.stackPush().use { stack ->
        val properties = VkPhysicalDeviceMemoryProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceMemoryProperties(physical, properties)
        val heaps = properties.memoryHeapCount()
        val driver = DeviceLocalMemoryBudget.create(physical)?.heaps()?.associateBy { it.index }.orEmpty()
        val vma = minecraftAllocator
        val vmaBudgets = if (vma == 0L) null else VmaBudget.calloc(heaps, stack).also { Vma.vmaGetHeapBudgets(vma, it) }
        (0 until heaps).filter { properties.memoryHeaps(it).flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0 }
            .joinToString(" | ") { heap ->
                val luminaOwners = lumina.values.filter { it.heap == heap }.groupingBy { it.owner }
                    .fold(0L) { total, entry -> total + entry.bytes }
                val luminaTotal = luminaOwners.values.sum()
                val vmaBlocks = vmaBudgets?.get(heap)?.statistics()?.blockBytes() ?: 0L
                val vmaUsed = vmaBudgets?.get(heap)?.statistics()?.allocationBytes() ?: 0L
                val usage = driver[heap]?.usage ?: 0L
                val budget = driver[heap]?.budget ?: 0L
                "heap $heap usage ${mib(usage)}/${mib(budget)} MiB; minecraft vma blocks ${mib(vmaBlocks)} used ${mib(vmaUsed)}" +
                    " (textures ${minecraftTextureSummary()}); lumina ${mib(luminaTotal)}" +
                    " (${luminaOwners.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${mib(it.value)}" }})" +
                    "; untracked ${mib(usage - vmaBlocks - luminaTotal)}"
            }
    }

    private fun minecraftTextureSummary(): String {
        val byLabel = minecraftTextures.values.groupingBy { it.owner.replace(DIGITS, "#") }
            .fold(0L) { total, entry -> total + entry.bytes }
        val sorted = byLabel.entries.sortedByDescending { it.value }
        val shown = sorted.take(TEXTURE_LABELS_SHOWN).joinToString(", ") { "${it.key} ${mib(it.value)}" }
        val rest = sorted.drop(TEXTURE_LABELS_SHOWN).sumOf { it.value }
        return "total ${mib(byLabel.values.sum())}: $shown, other ${mib(rest)}"
    }

    private fun heapOf(physical: VkPhysicalDevice, memoryTypeIndex: Int): Int = MemoryStack.stackPush().use { stack ->
        val properties = VkPhysicalDeviceMemoryProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceMemoryProperties(physical, properties)
        properties.memoryTypes(memoryTypeIndex).heapIndex()
    }

    private fun callerOwner(): String = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
        frames.filter { it.declaringClass.packageName != GpuMemoryLedger::class.java.packageName }.findFirst()
            .map { frame ->
                val type = frame.declaringClass.simpleName.ifEmpty { frame.declaringClass.name.substringAfterLast('.') }
                    .substringBefore('$')
                val lambda = frame.methodName.substringBefore("\$lambda", "")
                if (lambda.isEmpty()) type else "$type.$lambda"
            }.orElse("unknown")
    }

    private fun mib(bytes: Long) = bytes shr 20

    private val DIGITS = Regex("\\d+")
    private const val TEXTURE_LABELS_SHOWN = 8
}
