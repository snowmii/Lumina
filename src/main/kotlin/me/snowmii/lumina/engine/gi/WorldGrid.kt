package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.GpuMemoryLedger
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal class WorldGrid(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private var grid: DeviceBuffer? = null
    private var gridBytes = 0L
    private var capacity = 0L
    private var probes = 0
    private var maxLevel = SECTION_LEVEL
    private var frame = 0
    private var needsClear = true
    private var changeTable: DeviceBuffer? = null
    private var changeTableBytes = 0L
    private val changes = GridChanges()
    private var sizedFor: List<Any>? = null

    fun handle(): Long = checkNotNull(grid).handle()
    fun changesHandle(): Long = checkNotNull(changeTable).handle()

    fun invalidate() {
        needsClear = true
    }

    fun markSectionsChanged(sectionKeys: List<Long>) = changes.bump(sectionKeys, maxLevel)

    fun prepare(command: VkCommandBuffer, frame: PathTraceFrame, sections: TerrainSections) {
        resize(frame, sections)
        beforeTransfer(command)
        if (needsClear) {
            LuminaFrameProfiler.captureGpu(command, "g-world-grid-clear") {
                VK10.vkCmdFillBuffer(command, checkNotNull(grid).handle(), 0L, VK10.VK_WHOLE_SIZE, 0)
            }
            GpuBarriers.memory(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            needsClear = false
        }
        changes.takeTable()?.let { uploadChanges(command, it) }
        this.frame++
        MemoryStack.stackPush().use { stack ->
            val header = stack.ints(
                (capacity - 1).toInt(), probes, this.frame, maxLevel,
                (HEADER_WORDS + capacity * SPOT_WORDS).toInt(), 0, 0, 1, 1,
            )
            VK10.vkCmdUpdateBuffer(command, checkNotNull(grid).handle(), 0L, header)
        }
        afterTransfer(command)
    }

    private fun resize(frame: PathTraceFrame, sections: TerrainSections) {
        val spread = max(2f / (abs(frame.projection.m00()) * frame.width), 2f / (abs(frame.projection.m11()) * frame.height))
        val key = listOf(sections.sceneRevision, spread, frame.accelMaxDistance)
        if (key == sizedFor && grid != null) return
        sizedFor = key
        maxLevel = max(SECTION_LEVEL, ceil(log2(2.0 * frame.accelMaxDistance)).toInt())
        val cameraX = frame.currentSectionX * 16.0 + frame.cameraOffset.x
        val cameraY = frame.currentSectionY * 16.0 + frame.cameraOffset.y
        val cameraZ = frame.currentSectionZ * 16.0 + frame.cameraOffset.z
        var needed = 0L
        sections.forEachBuiltSection { key, triangles ->
            val distance = boxDistance(cameraX, cameraY, cameraZ, key)
            needed += spotsNeeded(triangles / TRIANGLES_PER_QUAD, spotLevel(distance * spread, maxLevel))
        }
        val wanted = VulkanMemory.nextPowerOfTwo(max(2L * needed, 1L))
        if (wanted <= capacity && grid != null) return
        val free = GpuMemoryLedger.sampleHeaps(device).filter { it.local }.maxOfOrNull { it.budget - it.usage } ?: 0L
        val allowed = min(context.maxStorageBufferRange, free + gridBytes)
        var next = wanted
        while (next > 1 && bytesFor(next) > allowed) next = next shr 1
        if (next <= capacity && grid != null) return
        grid?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
        gridBytes = bytesFor(next)
        grid = DeviceBuffer.createDeviceLocal(device, gridBytes,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
                VK10.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT, false)
        capacity = next
        probes = probeWindow(next)
        needsClear = true
    }

    private fun uploadChanges(command: VkCommandBuffer, words: IntArray) {
        val bytes = words.size.toLong() * Int.SIZE_BYTES
        if (bytes > changeTableBytes) {
            changeTable?.let { old -> context.retire(context.lastSubmittedToken(), old::close) }
            changeTableBytes = VulkanMemory.nextPowerOfTwo(bytes)
            changeTable = DeviceBuffer.createDeviceLocal(device, changeTableBytes,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false)
        }
        val data = MemoryUtil.memAlloc(bytes.toInt())
        try {
            data.asIntBuffer().put(words)
            val upload = context.uploadTransient(data, Int.SIZE_BYTES.toLong(), GpuBuffer.USAGE_COPY_SRC)
            MemoryStack.stackPush().use { stack ->
                val region = VkBufferCopy.calloc(1, stack)
                region[0].srcOffset(upload.offset).dstOffset(0L).size(bytes)
                VK10.vkCmdCopyBuffer(command, upload.buffer, checkNotNull(changeTable).handle(), region)
            }
        } finally {
            MemoryUtil.memFree(data)
        }
    }

    private val shaderStages: Int
        get() = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0

    private fun beforeTransfer(command: VkCommandBuffer) = GpuBarriers.memory(
        command, shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
    )

    private fun afterTransfer(command: VkCommandBuffer) = GpuBarriers.memory(
        command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, shaderStages,
        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
    )

    override fun close() {
        grid?.close()
        grid = null
        changeTable?.close()
        changeTable = null
    }

    companion object {
        const val SECTION_LEVEL = 4
        const val RESOLVE_ARGS_OFFSET = 6L * Int.SIZE_BYTES
        private const val HEADER_WORDS = 16L
        private const val SLOTS = 64L
        private const val SPOT_WORDS = 7L + SLOTS * 3L + SLOTS * 2L
        private const val TRIANGLES_PER_QUAD = 2
        private const val FACES = 6
        private const val TILE_PIXELS = 8.0
        private const val LOAD_FACTOR = 0.5

        private fun bytesFor(capacity: Long) = (HEADER_WORDS + capacity * SPOT_WORDS + capacity) * Int.SIZE_BYTES

        /** Pittel (1987): the longest linear-probing run at load factor a is ln(n) / (a - 1 - ln a). */
        fun probeWindow(capacity: Long): Int =
            ceil(ln(capacity.toDouble()) / (LOAD_FACTOR - 1.0 - ln(LOAD_FACTOR))).toInt().coerceAtLeast(1)

        fun spotLevel(footprint: Double, maxLevel: Int): Int {
            val width = TILE_PIXELS * footprint
            return if (width > 1.0) min(ceil(log2(width)).toInt(), maxLevel) else 0
        }

        fun spotsNeeded(faces: Int, finestLevel: Int): Long {
            var total = 0L
            for (level in finestLevel..max(finestLevel, SECTION_LEVEL)) {
                val edge = max(1, 16 shr level)
                total += min(faces.toLong(), edge.toLong() * edge * edge * FACES)
            }
            return total
        }

        private fun boxDistance(x: Double, y: Double, z: Double, key: Long): Double {
            fun axis(p: Double, section: Int): Double {
                val lo = section * 16.0
                return max(0.0, max(lo - p, p - lo - 16.0))
            }
            val dx = axis(x, SectionPos.x(key))
            val dy = axis(y, SectionPos.y(key))
            val dz = axis(z, SectionPos.z(key))
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }
}

/** Change counts of cubes at the section level and above, mirrored on the GPU as `wgChanges`. */
internal class GridChanges {
    private val counts = Long2IntOpenHashMap()
    private var dirty = true

    fun bump(sectionKeys: List<Long>, maxLevel: Int) {
        if (sectionKeys.isEmpty()) return
        val cubes = LongOpenHashSet()
        for (key in sectionKeys) {
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                val x = SectionPos.x(key) + dx
                val y = SectionPos.y(key) + dy
                val z = SectionPos.z(key) + dz
                for (level in WorldGrid.SECTION_LEVEL..maxLevel) {
                    val shift = level - WorldGrid.SECTION_LEVEL
                    cubes.add(pack(x shr shift, y shr shift, z shr shift, level))
                }
            }
        }
        val iterator = cubes.iterator()
        while (iterator.hasNext()) counts.addTo(iterator.nextLong(), 1)
        dirty = true
    }

    fun count(x: Int, y: Int, z: Int, level: Int): Int = counts.get(pack(x, y, z, level))

    fun takeTable(): IntArray? {
        if (!dirty) return null
        dirty = false
        return table()
    }

    fun table(): IntArray {
        if (counts.isEmpty()) return IntArray(CHANGE_HEADER)
        val capacity = VulkanMemory.nextPowerOfTwo(2L * counts.size).toInt()
        val words = IntArray(CHANGE_HEADER + capacity * CHANGE_WORDS)
        words[0] = capacity
        for (entry in counts.long2IntEntrySet()) {
            val k = entry.longKey
            val k0 = (k shl 40 shr 40).toInt()
            val k1 = (k shl 16 shr 40).toInt()
            val k2 = ((k ushr 59).toInt() shl 16) or (((k shl 5 shr 53).toInt()) and 0xFFFF) or OCCUPIED
            var slot = hash(k0, k1, k2) and (capacity - 1)
            while (words[CHANGE_HEADER + slot * CHANGE_WORDS + 2] != 0) slot = (slot + 1) and (capacity - 1)
            val e = CHANGE_HEADER + slot * CHANGE_WORDS
            words[e] = k0
            words[e + 1] = k1
            words[e + 2] = k2
            words[e + 3] = entry.intValue
        }
        return words
    }

    companion object {
        private const val CHANGE_HEADER = 4
        private const val CHANGE_WORDS = 4
        private const val OCCUPIED = 1 shl 31
        private const val COORD_BITS = 24
        private const val Y_BITS = 11

        fun pack(x: Int, y: Int, z: Int, level: Int): Long =
            (level.toLong() shl (2 * COORD_BITS + Y_BITS)) or
                ((y.toLong() and ((1L shl Y_BITS) - 1)) shl (2 * COORD_BITS)) or
                ((z.toLong() and ((1L shl COORD_BITS) - 1)) shl COORD_BITS) or
                (x.toLong() and ((1L shl COORD_BITS) - 1))

        fun hash(k0: Int, k1: Int, k2: Int): Int = pcg(k0 xor pcg(k1 xor pcg(k2)))

        private fun pcg(v: Int): Int {
            val state = v * 747796405 + -1403630843
            val word = ((state ushr ((state ushr 28) + 4)) xor state) * 277803737
            return (word ushr 22) xor word
        }
    }
}
