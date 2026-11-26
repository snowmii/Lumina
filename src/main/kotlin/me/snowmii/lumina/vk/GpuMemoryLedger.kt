package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.util.vma.VmaBudget
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import java.util.concurrent.ConcurrentHashMap

object GpuMemoryLedger {
    private class Entry(val owner: String, val bytes: Long, val heap: Int)

    private val enabled = java.lang.Boolean.getBoolean("lumina.memoryCapture")
    private val lumina = ConcurrentHashMap<Long, Entry>()
    private val minecraftTextures = ConcurrentHashMap<Long, Entry>()

    fun record(vma: Long, allocation: Long, bytes: Long, memoryTypeIndex: Int) {
        if (!enabled) return
        lumina[allocation] = Entry(
            callerOwner(), bytes,
            MemoryStack.stackPush().use { memoryProperties(vma, it).memoryTypes(memoryTypeIndex).heapIndex() },
        )
    }

    fun release(memory: Long) {
        if (!enabled) return
        lumina.remove(memory)
    }

    @JvmStatic
    fun recordMinecraftTexture(vma: Long, allocation: Long, label: String?) {
        if (!enabled || allocation == 0L) return
        MemoryStack.stackPush().use { stack ->
            val info = VmaAllocationInfo.calloc(stack)
            Vma.vmaGetAllocationInfo(vma, allocation, info)
            minecraftTextures[allocation] = Entry(label ?: "unnamed", info.size(), -1)
        }
    }

    @JvmStatic
    fun releaseMinecraftTexture(allocation: Long) {
        if (!enabled) return
        minecraftTextures.remove(allocation)
    }

    fun describe(device: VkDevice): String = MemoryStack.stackPush().use { stack ->
        val vma = VulkanMemory.allocatorOf(device)
        val properties = memoryProperties(vma, stack)
        val heaps = properties.memoryHeapCount()
        val budgets = VmaBudget.calloc(heaps, stack).also { Vma.vmaGetHeapBudgets(vma, it) }
        val local = (0 until heaps).filter { properties.memoryHeaps(it).flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0 }
        val usage = (0 until heaps).joinToString(" ") {
            "$it:${if (it in local) "local" else "nonlocal"}:${mib(budgets[it].usage())}/${mib(budgets[it].budget())}"
        }
        val textures = minecraftTextures.values.sumOf { it.bytes }
        val breakdown = local.joinToString(" | ") { heap ->
            val luminaOwners = lumina.values.filter { it.heap == heap }.groupingBy { it.owner }
                .fold(0L) { total, entry -> total + entry.bytes }
            val luminaTotal = luminaOwners.values.sum()
            val budget = budgets[heap]
            val stats = budget.statistics()
            val vmaBlocks = stats.blockBytes()
            val vmaUsed = stats.allocationBytes()
            "heap $heap usage ${mib(budget.usage())}/${mib(budget.budget())} MiB; " +
                "vma ${stats.blockCount()} blocks ${mib(vmaBlocks)} used ${mib(vmaUsed)} (${stats.allocationCount()} allocs): " +
                "lumina ${mib(luminaTotal)} (${luminaOwners.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${mib(it.value)}" }}), " +
                "minecraft textures ${minecraftTextureSummary()}, minecraft other ${mib(vmaUsed - luminaTotal - textures)}" +
                "; outside vma ${mib(budget.usage() - vmaBlocks)}"
        }
        "$usage; breakdown MiB: $breakdown"
    }

    private fun minecraftTextureSummary(): String {
        val byLabel = minecraftTextures.values.groupingBy { it.owner.replace(DIGITS, "#") }
            .fold(0L) { total, entry -> total + entry.bytes }
        val sorted = byLabel.entries.sortedByDescending { it.value }
        val shown = sorted.take(TEXTURE_LABELS_SHOWN).joinToString(", ") { "${it.key} ${mib(it.value)}" }
        val rest = sorted.drop(TEXTURE_LABELS_SHOWN).sumOf { it.value }
        return "total ${mib(byLabel.values.sum())}: $shown, other ${mib(rest)}"
    }

    private fun memoryProperties(vma: Long, stack: MemoryStack): VkPhysicalDeviceMemoryProperties {
        val pointer = stack.mallocPointer(1)
        Vma.vmaGetMemoryProperties(vma, pointer)
        return VkPhysicalDeviceMemoryProperties.create(pointer[0])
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
