package me.snowmii.lumina.vk.memory

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.withStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.util.vma.VmaAllocatorCreateInfo
import org.lwjgl.util.vma.VmaBudget
import org.lwjgl.util.vma.VmaPoolCreateInfo
import org.lwjgl.util.vma.VmaVulkanFunctions
import org.lwjgl.vulkan.EXTOpacityMicromap
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

class GpuMemoryExhaustedException(message: String) : IllegalStateException(message)

object VulkanMemory {
    private val allocators = ConcurrentHashMap<Long, Long>()
    @JvmStatic
    fun requiredAllocatorFlags(device: VkDevice): Int =
        Vma.VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT or if (device.capabilities.VK_EXT_memory_budget) Vma.VMA_ALLOCATOR_CREATE_EXT_MEMORY_BUDGET_BIT else 0

    @JvmStatic
    fun registerAllocator(device: VkDevice, vma: Long) {
        allocators[device.address()] = vma
    }

    fun allocatorOf(device: VkDevice): Long = checkNotNull(allocators[device.address()]) { "No VMA allocator registered" }
    fun createAllocator(device: VkDevice): Long = withStack { s ->
        val inst = device.physicalDevice.instance
        val info = VmaAllocatorCreateInfo.calloc(s).flags(requiredAllocatorFlags(device)).instance(inst)
            .vulkanApiVersion(VK12.VK_API_VERSION_1_2)
            .device(device).physicalDevice(device.physicalDevice)
            .pVulkanFunctions(VmaVulkanFunctions.calloc(s).set(inst, device))
        val out = s.mallocPointer(1)
        checkVk(Vma.vmaCreateAllocator(info, out), "vmaCreateAllocator")
        out[0].also { registerAllocator(device, it) }
    }

    fun destroyAllocator(device: VkDevice) {
        allocators.remove(device.address())?.let(Vma::vmaDestroyAllocator)
    }

    @JvmStatic
    fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) and -alignment
    @JvmStatic
    fun nextPowerOfTwo(value: Long): Long = if (value <= 1L) 1L else java.lang.Long.highestOneBit(value - 1L) shl 1
    @JvmStatic
    fun checkVk(result: Int, label: String) {
        if (result == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY) throw GpuMemoryExhaustedException("$label failed: $result")
        check(result == VK10.VK_SUCCESS) { "$label failed: $result" }
    }
}

class DeviceBuffer private constructor(
    private val vma: Long, private var buffer: Long, private var allocation: Long,
    private val size: Long, private val deviceAddress: Boolean, private var mapped: ByteBuffer?,
) : AutoCloseable {
    fun handle(): Long = buffer
    fun size(): Long = size
    fun mapped(offset: Long = 0L, length: Long = size - offset): ByteBuffer =
        checkNotNull(mapped) { "Buffer is not mapped" }.slice(Math.toIntExact(offset), Math.toIntExact(length))
            .order(ByteOrder.LITTLE_ENDIAN)

    fun deviceAddress(device: VkDevice): Long {
        check(deviceAddress) { "Buffer lacks device address" }
        return withStack { s ->
            VK12.vkGetBufferDeviceAddress(
                device,
                VkBufferDeviceAddressInfo.calloc(s).sType(VK12.VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO).buffer(buffer),
            )
                .also { if (trackAddresses) liveAddresses[buffer] = AddressRange(it, size) }
        }
    }

    fun write(data: ByteBuffer, offset: Long = 0L) {
        val bytes = data.remaining().toLong()
        require(offset >= 0L && offset <= size - bytes) { "Upload exceeds buffer" }
        mapped(offset, bytes).put(data.duplicate())
    }

    fun read(dst: ByteBuffer) {
        require(dst.remaining().toLong() <= size); dst.duplicate().put(mapped(0L, dst.remaining().toLong()))
    }

    override fun close() {
        val buf = buffer
        val alloc = allocation; buffer = 0L; allocation = 0L; mapped = null
        if (buf != 0L && trackAddresses) liveAddresses.remove(buf)
            ?.let { destroyedAddresses.addFirst(it); while (destroyedAddresses.size > 256) destroyedAddresses.pollLast() }
        if (alloc != 0L) GpuMemoryLedger.release(alloc)
        if (buf != 0L || alloc != 0L) Vma.vmaDestroyBuffer(vma, buf, alloc)
    }

    private class AddressRange(val address: Long, val size: Long)
    companion object {
        private val trackAddresses = java.lang.Boolean.getBoolean("lumina.debug.deviceFault")
        private val liveAddresses = ConcurrentHashMap<Long, AddressRange>()
        private val destroyedAddresses = ConcurrentLinkedDeque<AddressRange>()
        @JvmStatic
        fun describeAddress(address: Long): String {
            if (!trackAddresses) return "address tracking off"
            var below: AddressRange? = null
            for (r in liveAddresses.values) {
                if (java.lang.Long.compareUnsigned(r.address, address) > 0) continue
                if (java.lang.Long.compareUnsigned(
                        address - r.address,
                        r.size,
                    ) < 0
                ) return "live 0x${java.lang.Long.toHexString(r.address)} size ${r.size}"
                if (below == null || java.lang.Long.compareUnsigned(r.address, below.address) > 0) below = r
            }
            for (r in destroyedAddresses) if (java.lang.Long.compareUnsigned(
                    address - r.address,
                    r.size,
                ) < 0
            ) return "DESTROYED 0x${java.lang.Long.toHexString(r.address)} size ${r.size}"
            return "outside ${liveAddresses.size} live" + (below?.let {
                "; nearest below 0x${java.lang.Long.toHexString(it.address)} +0x${
                    java.lang.Long.toHexString(
                        address - it.address - it.size,
                    )
                }"
            } ?: "")
        }

        @JvmStatic
        fun createStaging(device: VkDevice, size: Long): DeviceBuffer =
            createHostVisible(device, size, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)

        @JvmStatic
        fun createHostVisible(
            device: VkDevice,
            size: Long,
            usage: Int,
            preferCached: Boolean = false,
            deviceAddress: Boolean = false,
        ): DeviceBuffer = create(
            device, size, usage or if (deviceAddress) VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT else 0, deviceAddress,
            Vma.VMA_MEMORY_USAGE_AUTO_PREFER_HOST,
            Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT or if (preferCached) Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT else Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT,
            VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
            if (preferCached) VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT else 0,
        )

        @JvmStatic
        @JvmOverloads
        fun createDeviceLocal(
            device: VkDevice,
            size: Long,
            usage: Int,
            deviceAddress: Boolean,
            sharedQueueFamilies: IntArray? = null,
        ): DeviceBuffer = create(
            device,
            size,
            deviceLocalUsage(usage, deviceAddress),
            deviceAddress,
            Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE,
            required = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            shared = sharedQueueFamilies,
        )

        internal fun createInPool(
            device: VkDevice,
            size: Long,
            usage: Int,
            pool: Long,
            withinBudget: Boolean,
            shared: IntArray? = null,
        ): DeviceBuffer = create(
            device,
            size,
            deviceLocalUsage(usage, true),
            true,
            flags = if (withinBudget) Vma.VMA_ALLOCATION_CREATE_WITHIN_BUDGET_BIT else 0,
            pool = pool,
            shared = shared,
        )

        internal fun deviceLocalUsage(usage: Int, deviceAddress: Boolean): Int =
            usage or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or if (deviceAddress) VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT else 0

        private fun create(
            device: VkDevice,
            size: Long,
            usage: Int,
            deviceAddress: Boolean,
            vmaUsage: Int = Vma.VMA_MEMORY_USAGE_UNKNOWN,
            flags: Int = 0,
            required: Int = 0,
            preferred: Int = 0,
            pool: Long = 0L,
            shared: IntArray? = null,
        ): DeviceBuffer = withStack { s ->
            require(size > 0L)
            val vma = VulkanMemory.allocatorOf(device)
            val bufInfo = VkBufferCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO).size(size).usage(usage)
            if (shared != null && shared.size >= 2) bufInfo.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                .pQueueFamilyIndices(s.ints(*shared)) else bufInfo.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            val allocInfo =
                VmaAllocationCreateInfo.calloc(s).usage(vmaUsage).flags(flags).requiredFlags(required).preferredFlags(preferred)
                    .pool(pool)
            val buf = s.mallocLong(1)
            val alloc = s.mallocPointer(1)
            val info = VmaAllocationInfo.calloc(s)
            VulkanMemory.checkVk(Vma.vmaCreateBuffer(vma, bufInfo, allocInfo, buf, alloc, info), "vmaCreateBuffer")
            GpuMemoryLedger.record(vma, alloc[0], info.size(), info.memoryType())
            val mapped = if (info.pMappedData() != 0L && size <= Int.MAX_VALUE) s.pointers(info.pMappedData())
                .getByteBuffer(Math.toIntExact(size)) else null
            DeviceBuffer(vma, buf[0], alloc[0], size, deviceAddress, mapped)
        }
    }
}

class FrameArena(private val create: (Long) -> DeviceBuffer, private val base: (DeviceBuffer) -> Long) : AutoCloseable {
    class Range(val buffer: DeviceBuffer, val offset: Long, val size: Long, val address: Long) {
        fun mapped(): ByteBuffer = buffer.mapped(offset, size)
    }

    private class Block(val buffer: DeviceBuffer, val base: Long, var head: Long = 0L, var token: CompletionToken? = null)

    private val open = ArrayList<Block>()
    private val sealed = ArrayDeque<Block>()
    private val free = ArrayList<Block>()
    private var footprint = 0L

    fun allocate(size: Long, alignment: Long): Range {
        require(size > 0L && alignment > 0L && alignment and (alignment - 1L) == 0L)
        footprint += size
        val block = open.lastOrNull()
            ?.takeIf { VulkanMemory.alignUp(it.base + it.head, alignment) - it.base + size <= it.buffer.size() }
            ?: (size + alignment - 1L).let { need ->
                (free.filter { it.buffer.size() >= need }.minByOrNull { it.buffer.size() }?.also(free::remove)
                    ?: create(VulkanMemory.nextPowerOfTwo(maxOf(need, footprint))).let { Block(it, base(it)) }).also(open::add)
            }
        val address = VulkanMemory.alignUp(block.base + block.head, alignment)
        val offset = address - block.base
        block.head = offset + size
        return Range(block.buffer, offset, size, address)
    }

    fun seal(token: CompletionToken) {
        open.forEach { it.token = token }; sealed.addAll(open); open.clear(); footprint = 0L
    }

    fun reclaim(completed: CompletionToken) {
        while (sealed.firstOrNull()?.token?.let { it <= completed } == true) free += sealed.removeFirst()
            .apply { head = 0L; token = null }
    }

    override fun close() {
        check(open.isEmpty() && sealed.isEmpty()) { "frame arena busy" }; free.forEach { it.buffer.close() }; free.clear()
    }
}

class UploadArenas(device: VkDevice, sharedQueueFamilies: IntArray? = null) : AutoCloseable {
    val staging = FrameArena({ DeviceBuffer.createStaging(device, it) }, { 0L })
    val scratch = FrameArena(
        { DeviceBuffer.createDeviceLocal(device, it, SCRATCH_USAGE, true, sharedQueueFamilies) },
        { it.deviceAddress(device) },
    )
    fun seal(token: CompletionToken) {
        staging.seal(token); scratch.seal(token)
    }

    fun reclaim(completed: CompletionToken) {
        staging.reclaim(completed); scratch.reclaim(completed)
    }

    override fun close() {
        staging.close(); scratch.close()
    }

    private companion object {
        const val SCRATCH_USAGE =
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
                EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
    }
}

class GpuBufferPool(
    private val device: VkDevice, private val usage: Int, private val minAlignment: Long,
    name: String, blockSize: Long = 0L, private val sharedQueueFamilies: IntArray? = null,
) : AutoCloseable {
    private val vma = VulkanMemory.allocatorOf(device)
    private val pool: Long = withStack { s ->
        val probe = VkBufferCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO).size(minAlignment)
            .usage(DeviceBuffer.deviceLocalUsage(usage, true))
        if (sharedQueueFamilies != null && sharedQueueFamilies.size >= 2) probe.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
            .pQueueFamilyIndices(s.ints(*sharedQueueFamilies)) else probe.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
        val placement = VmaAllocationCreateInfo.calloc(s).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
            .requiredFlags(VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
        val type = s.mallocInt(1)
        val out = s.mallocPointer(1)
        VulkanMemory.checkVk(
            Vma.vmaFindMemoryTypeIndexForBufferInfo(vma, probe, placement, type),
            "vmaFindMemoryTypeIndexForBufferInfo",
        )
        VulkanMemory.checkVk(
            Vma.vmaCreatePool(
                vma,
                VmaPoolCreateInfo.calloc(s).memoryTypeIndex(type[0]).minAllocationAlignment(minAlignment).blockSize(blockSize),
                out,
            ),
            "vmaCreatePool",
        )
        out[0].also { Vma.vmaSetPoolName(vma, it, name) }
    }
    private var liveSlices = 0
    fun allocate(size: Long, alignment: Long = 1L): Slice {
        require(size > 0L && alignment <= minAlignment)
        return Slice(DeviceBuffer.createInPool(device, size, usage, pool, true, sharedQueueFamilies)).also { liveSlices++ }
    }

    override fun close() {
        check(liveSlices == 0) { "pool has $liveSlices live" }; Vma.vmaDestroyPool(vma, pool)
    }

    inner class Slice internal constructor(val buffer: DeviceBuffer) : AutoCloseable {
        private var live = true
        private val address = buffer.deviceAddress(device)
        val size: Long get() = buffer.size()
        val handle: Long get() = buffer.handle()
        fun deviceAddress(): Long = address.also { check(live) }
        override fun close() {
            if (live) {
                live = false; liveSlices--; buffer.close()
            }
        }
    }
}

object GpuMemoryLedger {
    private class Entry(val owner: String, val bytes: Long, val heap: Int)
    private class Texture(private val label: String, val bytes: Long) {
        private var norm: String? = null
        fun owner(): String = norm ?: label.replace(DIGITS, "#").also { norm = it }
    }

    data class HeapSample(
        val local: Boolean,
        val usage: Long,
        val budget: Long,
        val blockBytes: Long,
        val allocationBytes: Long,
        val blockCount: Int,
        val allocationCount: Int,
    )

    class Slice(val name: String, val bytes: Long)
    class Group(val name: String, val bytes: Long, val parts: List<Slice>)
    class Breakdown(val usage: Long, val budget: Long, val groups: List<Group>)

    private val lumina = ConcurrentHashMap<Long, Entry>()
    private val textures = ConcurrentHashMap<Long, Texture>()
    private val DIGITS = Regex("\\d+")
    private val vkPkg = GpuMemoryLedger::class.java.packageName.substringBeforeLast('.')
    @Volatile
    var trackOwners: Boolean = false
    @Volatile
    private var walker: StackWalker? = null
    @Volatile
    private var cached: Breakdown? = null
    private var cachedAt = 0L

    fun record(vma: Long, alloc: Long, bytes: Long, memType: Int) {
        lumina[alloc] = Entry(callerOwner(), bytes, withStack { memProps(vma, it).memoryTypes(memType).heapIndex() })
    }

    fun release(alloc: Long) {
        lumina.remove(alloc)
    }

    @JvmStatic
    fun recordMinecraftTexture(vma: Long, alloc: Long, label: String?) {
        if (alloc != 0L) withStack { s ->
            VmaAllocationInfo.calloc(s).also { Vma.vmaGetAllocationInfo(vma, alloc, it) }
                .let { textures[alloc] = Texture(label ?: "unnamed", it.size()) }
        }
    }

    @JvmStatic
    fun releaseMinecraftTexture(alloc: Long) {
        textures.remove(alloc)
    }

    fun sampleHeaps(device: VkDevice): List<HeapSample> = withStack { s ->
        val vma = VulkanMemory.allocatorOf(device)
        val props = memProps(vma, s)
        val budgets = VmaBudget.calloc(props.memoryHeapCount(), s).also { Vma.vmaGetHeapBudgets(vma, it) }
        List(props.memoryHeapCount()) { i ->
            budgets[i].let { b ->
                b.statistics().let { st ->
                    HeapSample(
                        props.memoryHeaps(i).flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0,
                        b.usage(),
                        b.budget(),
                        st.blockBytes(),
                        st.allocationBytes(),
                        st.blockCount(),
                        st.allocationCount(),
                    )
                }
            }
        }
    }

    fun breakdown(device: VkDevice): Breakdown? {
        val now = System.nanoTime()
        if (now - cachedAt >= 200_000_000L) {
            cached = localBreakdown(sampleHeaps(device)); cachedAt = now
        }
        return cached
    }

    private fun localBreakdown(heaps: List<HeapSample>): Breakdown? {
        val h = heaps.indices.filter { heaps[it].local }.maxByOrNull { heaps[it].budget } ?: return null
        val s = heaps[h]
        val owners = ownersOn(h)
        val tex = texByOwner()
        val lb = owners.values.sum()
        val tb = tex.values.sum()
        return Breakdown(
            s.usage,
            s.budget,
            listOf(
                Group("Lumina", lb, top(owners, 4)),
                Group("MC textures", tb, top(tex, 4)),
                Group("MC other", s.allocationBytes - lb - tb, emptyList()),
                Group("Outside VMA", s.usage - s.blockBytes, emptyList()),
                Group("VMA free", s.blockBytes - s.allocationBytes, emptyList()),
            ),
        )
    }

    fun describe(heaps: List<HeapSample>): String {
        val tex = texByOwner()
        val ts = tex.entries.sortedByDescending { it.value }
        val texStr = "total ${tex.values.sum() shr 20}: ${
            ts.take(8).joinToString(", ") { "${it.key} ${it.value shr 20}" }
        }, other ${ts.drop(8).sumOf { it.value } shr 20}"
        val usage =
            heaps.indices.joinToString(" ") { "$it:${if (heaps[it].local) "local" else "nonlocal"}:${heaps[it].usage shr 20}/${heaps[it].budget shr 20}" }
        val parts = heaps.indices.filter { heaps[it].local }.joinToString(" | ") { h ->
            val owners = ownersOn(h)
            val b = heaps[h]
            val lum = owners.values.sum()
            "heap $h ${b.usage shr 20}/${b.budget shr 20} MiB; vma ${b.blockCount} blk ${b.blockBytes shr 20} used ${b.allocationBytes shr 20} (${b.allocationCount}): lumina ${lum shr 20} (${
                owners.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${it.value shr 20}" }
            }), mc tex $texStr, mc other ${(b.allocationBytes - lum - tex.values.sum()) shr 20}; outside ${(b.usage - b.blockBytes) shr 20}"
        }
        return "$usage; breakdown MiB: $parts"
    }

    private fun ownersOn(heap: Int) =
        lumina.values.filter { it.heap == heap }.groupingBy { it.owner }.fold(0L) { a, e -> a + e.bytes }

    private fun texByOwner() = textures.values.groupingBy(Texture::owner).fold(0L) { a, e -> a + e.bytes }
    private fun top(map: Map<String, Long>, n: Int) =
        map.entries.sortedByDescending { it.value }.take(n).map { Slice(it.key, it.value) }

    private fun memProps(vma: Long, s: org.lwjgl.system.MemoryStack) =
        VkPhysicalDeviceMemoryProperties.create(s.mallocPointer(1).also { Vma.vmaGetMemoryProperties(vma, it) }[0])

    private fun callerOwner(): String {
        if (!trackOwners) return "untracked"
        val w = walker ?: StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).also { walker = it }
        return w.walk { fs ->
            fs.filter { !it.declaringClass.packageName.startsWith(vkPkg) }.findFirst().map { f ->
                val t =
                    f.declaringClass.simpleName.ifEmpty { f.declaringClass.name.substringAfterLast('.') }.substringBefore('$')
                val l = f.methodName.substringBefore("\$lambda", "")
                if (l.isEmpty()) t else "$t.$l"
            }.orElse("unknown")
        }
    }
}
