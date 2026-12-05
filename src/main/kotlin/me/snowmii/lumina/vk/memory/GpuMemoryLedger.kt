package me.snowmii.lumina.vk.memory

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
    private class Texture(private val label: String, val bytes: Long) {
        private var normalized: String? = null

        fun owner(): String = normalized ?: label.replace(DIGITS, "#").also { normalized = it }
    }

    internal data class HeapSample(
        val local: Boolean, val usage: Long, val budget: Long, val blockBytes: Long,
        val allocationBytes: Long, val blockCount: Int, val allocationCount: Int,
    )

    private val enabled = java.lang.Boolean.getBoolean("lumina.memoryCapture")
    private val lumina = ConcurrentHashMap<Long, Entry>()
    private val minecraftTextures = ConcurrentHashMap<Long, Texture>()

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
            minecraftTextures[allocation] = Texture(label ?: "unnamed", info.size())
        }
    }

    @JvmStatic
    fun releaseMinecraftTexture(allocation: Long) {
        if (!enabled) return
        minecraftTextures.remove(allocation)
    }

    internal fun sampleHeaps(device: VkDevice): List<HeapSample> = MemoryStack.stackPush().use { stack ->
        val vma = VulkanMemory.allocatorOf(device)
        val properties = memoryProperties(vma, stack)
        val heaps = properties.memoryHeapCount()
        val budgets = VmaBudget.calloc(heaps, stack).also { Vma.vmaGetHeapBudgets(vma, it) }
        List(heaps) { index ->
            val budget = budgets[index]
            val stats = budget.statistics()
            HeapSample(
                properties.memoryHeaps(index).flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0,
                budget.usage(), budget.budget(), stats.blockBytes(), stats.allocationBytes(), stats.blockCount(),
                stats.allocationCount(),
            )
        }
    }

    internal fun describe(heaps: List<HeapSample>): String {
        val usage = heaps.indices.joinToString(" ") {
            val heap = heaps[it]
            "$it:${if (heap.local) "local" else "nonlocal"}:${mib(heap.usage)}/${mib(heap.budget)}"
        }
        val textures = minecraftTextures.values.groupingBy(Texture::owner)
            .fold(0L) { total, entry -> total + entry.bytes }
        val textureBytes = textures.values.sum()
        val textureSummary = minecraftTextureSummary(textures, textureBytes)
        val breakdown = heaps.indices.filter { heaps[it].local }.joinToString(" | ") { heap ->
            val luminaOwners = lumina.values.filter { it.heap == heap }.groupingBy { it.owner }
                .fold(0L) { total, entry -> total + entry.bytes }
            val luminaTotal = luminaOwners.values.sum()
            val budget = heaps[heap]
            val vmaBlocks = budget.blockBytes
            val vmaUsed = budget.allocationBytes
            "heap $heap usage ${mib(budget.usage)}/${mib(budget.budget)} MiB; " +
                "vma ${budget.blockCount} blocks ${mib(vmaBlocks)} used ${mib(vmaUsed)} (${budget.allocationCount} allocs): " +
                "lumina ${mib(luminaTotal)} (${
                    luminaOwners.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${mib(it.value)}" }
                }), " +
                "minecraft textures $textureSummary, minecraft other ${mib(vmaUsed - luminaTotal - textureBytes)}" +
                "; outside vma ${mib(budget.usage - vmaBlocks)}"
        }
        return "$usage; breakdown MiB: $breakdown"
    }

    private fun minecraftTextureSummary(byLabel: Map<String, Long>, total: Long): String {
        val sorted = byLabel.entries.sortedByDescending { it.value }
        val shown = sorted.take(TEXTURE_LABELS_SHOWN).joinToString(", ") { "${it.key} ${mib(it.value)}" }
        val rest = sorted.drop(TEXTURE_LABELS_SHOWN).sumOf { it.value }
        return "total ${mib(total)}: $shown, other ${mib(rest)}"
    }

    private fun memoryProperties(vma: Long, stack: MemoryStack): VkPhysicalDeviceMemoryProperties {
        val pointer = stack.mallocPointer(1)
        Vma.vmaGetMemoryProperties(vma, pointer)
        return VkPhysicalDeviceMemoryProperties.create(pointer[0])
    }

    private fun callerOwner(): String = stackWalker.walk { frames ->
        frames.filter { !it.declaringClass.packageName.startsWith(vulkanLayerPackage) }.findFirst()
            .map { frame ->
                val type = frame.declaringClass.simpleName.ifEmpty { frame.declaringClass.name.substringAfterLast('.') }
                    .substringBefore('$')
                val lambda = frame.methodName.substringBefore("\$lambda", "")
                if (lambda.isEmpty()) type else "$type.$lambda"
            }.orElse("unknown")
    }

    private fun mib(bytes: Long) = bytes shr 20

    private val DIGITS = Regex("\\d+")
    private val stackWalker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
    private val vulkanLayerPackage = GpuMemoryLedger::class.java.packageName.substringBeforeLast('.')
    private const val TEXTURE_LABELS_SHOWN = 8
}
