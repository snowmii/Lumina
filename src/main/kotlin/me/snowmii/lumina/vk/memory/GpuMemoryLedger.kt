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

    private val lumina = ConcurrentHashMap<Long, Entry>()
    private val minecraftTextures = ConcurrentHashMap<Long, Texture>()

    fun record(vma: Long, allocation: Long, bytes: Long, memoryTypeIndex: Int) {
        lumina[allocation] = Entry(
            callerOwner(), bytes,
            MemoryStack.stackPush().use { memoryProperties(vma, it).memoryTypes(memoryTypeIndex).heapIndex() },
        )
    }

    fun release(memory: Long) {
        lumina.remove(memory)
    }

    @JvmStatic
    fun recordMinecraftTexture(vma: Long, allocation: Long, label: String?) {
        if (allocation == 0L) return
        MemoryStack.stackPush().use { stack ->
            val info = VmaAllocationInfo.calloc(stack)
            Vma.vmaGetAllocationInfo(vma, allocation, info)
            minecraftTextures[allocation] = Texture(label ?: "unnamed", info.size())
        }
    }

    @JvmStatic
    fun releaseMinecraftTexture(allocation: Long) {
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

    class Slice(val name: String, val bytes: Long)
    class Group(val name: String, val bytes: Long, val parts: List<Slice>)
    class Breakdown(val usage: Long, val budget: Long, val groups: List<Group>)

    @Volatile
    private var cachedBreakdown: Breakdown? = null
    private var cachedAtNanos = 0L

    fun breakdown(device: VkDevice): Breakdown? {
        val now = System.nanoTime()
        if (now - cachedAtNanos >= BREAKDOWN_REFRESH_NANOS) {
            cachedBreakdown = deviceLocalBreakdown(sampleHeaps(device))
            cachedAtNanos = now
        }
        return cachedBreakdown
    }

    private fun deviceLocalBreakdown(heaps: List<HeapSample>): Breakdown? {
        val heap = heaps.indices.filter { heaps[it].local }.maxByOrNull { heaps[it].budget } ?: return null
        val sample = heaps[heap]
        val owners = lumina.values.filter { it.heap == heap }.groupingBy { it.owner }
            .fold(0L) { total, entry -> total + entry.bytes }
        val textures = minecraftTextures.values.groupingBy(Texture::owner)
            .fold(0L) { total, entry -> total + entry.bytes }
        val luminaBytes = owners.values.sum()
        val textureBytes = textures.values.sum()
        return Breakdown(
            sample.usage, sample.budget,
            listOf(
                Group("Lumina", luminaBytes, topSlices(owners)),
                Group("MC textures", textureBytes, topSlices(textures)),
                Group("MC other", sample.allocationBytes - luminaBytes - textureBytes, emptyList()),
                Group("Outside VMA", sample.usage - sample.blockBytes, emptyList()),
                Group("VMA free", sample.blockBytes - sample.allocationBytes, emptyList()),
            ),
        )
    }

    private fun topSlices(byOwner: Map<String, Long>): List<Slice> =
        byOwner.entries.sortedByDescending { it.value }.take(BREAKDOWN_SLICES_SHOWN).map { Slice(it.key, it.value) }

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

    private fun callerOwner(): String {
        if (!trackOwners) return UNTRACKED_OWNER
        val walker = stackWalker ?: StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
            .also { stackWalker = it }
        return walker.walk { frames ->
            frames.filter { !it.declaringClass.packageName.startsWith(vulkanLayerPackage) }.findFirst()
                .map { frame ->
                    val type = frame.declaringClass.simpleName.ifEmpty { frame.declaringClass.name.substringAfterLast('.') }
                        .substringBefore('$')
                    val lambda = frame.methodName.substringBefore("\$lambda", "")
                    if (lambda.isEmpty()) type else "$type.$lambda"
                }.orElse("unknown")
        }
    }

    private fun mib(bytes: Long) = bytes shr 20

    private val DIGITS = Regex("\\d+")
    @Volatile
    var trackOwners: Boolean = java.lang.Boolean.getBoolean("lumina.debug.memory") ||
        System.getProperty("lumina.profile.directory") != null
    @Volatile
    private var stackWalker: StackWalker? = null
    private const val UNTRACKED_OWNER = "untracked"
    private val vulkanLayerPackage = GpuMemoryLedger::class.java.packageName.substringBeforeLast('.')
    private const val TEXTURE_LABELS_SHOWN = 8
    private const val BREAKDOWN_SLICES_SHOWN = 4
    private const val BREAKDOWN_REFRESH_NANOS = 200_000_000L
}
