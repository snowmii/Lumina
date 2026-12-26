package me.snowmii.lumina.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import java.util.BitSet
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.EmitterFaces
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transferBetweenShaders
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.sqrt

private const val SKY_OCTANTS = 8
private const val SKY_PATCHES = 32
private const val FIRST_SURFACE = 2 + SKY_OCTANTS
private const val ID_LIMIT = (1 shl 20) - 1
private const val GEN_MASK = 0xFFF
private const val LIGHT_WORDS = 8
private const val MAX_LIGHT_QUADS = 0xFFFF
private const val QUAD_WORDS = 16
private const val SIDE_WORDS = 4
private const val PIXEL_WORDS = 3
private const val PIXEL_HEADER_ENTRIES = 2
private const val BAKE_WORDS = 9
private const val SECTION_HASH_WORDS = 4
private const val SECTION_WORDS = 4
private const val SKY_WORDS = FIRST_SURFACE + SKY_OCTANTS * SKY_PATCHES * 2 + 1
private const val TEX_MASK = EmissiveQuads.GRAYSCALE_TEX - 1
private const val HAS_PIXELS = 1 shl 6
private const val CUTOUT_TEX = 1 shl 28
private const val HALF_MASK = 0xFFFF
private const val NEE_AT_PREPARE_LANES = 64
internal fun neeAtGroups(threads: Int): Int = (threads + NEE_AT_PREPARE_LANES - 1) / NEE_AT_PREPARE_LANES

internal class BlockAllocator {
    data class Block(val first: Int, val size: Int)

    private val free = Array(31) { IntArrayList() }
    var end = 0; private set
    fun allocate(count: Int): Block {
        require(count > 0)
        val exp = 32 - Integer.numberOfLeadingZeros(count - 1)
        val size = 1 shl exp
        val list = free[exp]
        return if (list.isNotEmpty()) Block(list.removeInt(list.size - 1), size) else Block(end, size).also { end += size }
    }

    fun free(block: Block) {
        free[Integer.numberOfTrailingZeros(block.size)].add(block.first)
    }

    companion object {
        fun blockSize(count: Int): Int {
            require(count > 0)
            return 1 shl (32 - Integer.numberOfLeadingZeros(count - 1))
        }
    }
}

/**
 * Numbers for lights. An owner has one number however many meshes show it, so a pushed block that lands stays the same light.
 * When its light goes dark it keeps the number until the space is needed, so whatever learned about that light still knows it
 * when it returns. A number passed to another owner gets a new generation.
 */
internal class LightSlots(private val firstId: Int, private val limit: Int) {
    val active = IntArrayList()
    private var pos = IntArray(0)
    private var gen = ShortArray(0)
    private val shownBy = Object2IntOpenHashMap<LightOwner>()
    private val lit = HashMap<LightOwner, Int>()
    private val dormant = LinkedHashMap<LightOwner, Int>()
    private val shared = IntOpenHashSet()
    private val darkened = IntOpenHashSet()
    private val moved = IntOpenHashSet()
    private val handoff = IntOpenHashSet()
    private var used = 0
    private var revived = false
    val end: Int get() = firstId + used

    fun isActive(id: Int): Boolean {
        val slot = id - firstId
        return slot in 0..<pos.size && pos[slot] >= 0
    }

    fun isShared(id: Int): Boolean = shared.contains(id)

    fun allocate(owner: LightOwner): Int {
        val count = shownBy.addTo(owner, 1) + 1
        lit[owner]?.let {
            val id = firstId + it
            if (count > 1) shared.add(id)
            return id
        }
        val slot = dormant.remove(owner)?.also { if (!darkened.remove(firstId + it)) revived = true } ?: freshSlot()
        lit[owner] = slot
        val id = firstId + slot
        pos[slot] = active.size; moved.add(active.size); active.add(id)
        return id
    }

    private fun freshSlot(): Int {
        if (used < pos.size) return used++
        val capacity = minOf(maxOf(MIN_CAPACITY, used * 2), limit - firstId)
        if (dormant.isNotEmpty() && (dormant.size > active.size || capacity == used)) {
            return checkNotNull(dormant.pollFirstEntry()).value.also { gen[it] = ((gen[it] + 1) and GEN_MASK).toShort() }
        }
        check(capacity > used) { "Light slots exhausted" }
        pos = pos.copyOf(capacity); gen = gen.copyOf(capacity)
        return used++
    }

    fun free(owner: LightOwner) {
        val prev = shownBy.addTo(owner, -1)
        if (prev > 1) {
            lit[owner]?.let {
                val id = firstId + it
                if (prev == 2) shared.remove(id)
                handoff.add(id)
            }
            return
        }
        shownBy.removeInt(owner)
        val slot = checkNotNull(lit.remove(owner)) { "$owner has no light" }
        val id = firstId + slot
        shared.remove(id)
        handoff.remove(id)
        val p = pos[slot]
        val last = active.removeInt(active.size - 1)
        if (p < active.size) {
            active.set(p, last); pos[last - firstId] = p; moved.add(p)
        }
        pos[slot] = -1
        darkened.add(id)
        dormant[owner] = slot
    }

    /** The lights that went dark since the last call. */
    fun drainDarkened(): IntArray = if (darkened.isEmpty()) EMPTY_INTS else darkened.toIntArray().also { darkened.clear() }
    /** Lights dropped by one arena while still shown by another. */
    fun drainHandoff(): IntArray = if (handoff.isEmpty()) EMPTY_INTS else handoff.toIntArray().also { handoff.clear() }
    /** The places in [active] that changed since the last call. */
    fun drainMoved(): IntArray {
        if (moved.isEmpty()) return EMPTY_INTS
        val activeSize = active.size
        val out = IntArrayList(moved.size)
        val it = moved.iterator()
        while (it.hasNext()) {
            val idx = it.nextInt()
            if (idx < activeSize) out.add(idx)
        }
        moved.clear()
        return if (out.isEmpty) EMPTY_INTS else out.toIntArray()
    }

    fun drainRevived(): Boolean = revived.also { revived = false }
    fun generation(id: Int): Int = gen[id - firstId].toInt()

    private companion object {
        const val MIN_CAPACITY = 64
        val EMPTY_INTS = IntArray(0)
    }
}

internal class LightNumbers {
    val slots = LightSlots(FIRST_SURFACE, ID_LIMIT)
    val sectionMap = BlockAllocator()
}

/** The lights of one kind of geometry, listed per mesh the way its triangles refer to them. */
internal class LightArena(private val numbers: LightNumbers) {
    class Section(
        val mapBlock: BlockAllocator.Block,
        val lightIds: IntArray,
        var lights: List<SurfaceLight>,
    ) {
        var mapDirty = true
        val lightBase: Int get() = mapBlock.first + 1
    }

    val sections = Long2ObjectOpenHashMap<Section>()
    val changed = LongOpenHashSet()
    private val unclaimed = Object2IntOpenHashMap<LightOwner>().apply { defaultReturnValue(-1) }
    private var kept = IntArray(0)

    fun replace(key: Long, lights: List<SurfaceLight>): Int {
        val prev = sections[key]
        if (prev == null && lights.isEmpty()) return 0
        if (prev != null && sameLights(prev.lights, lights)) return prev.lightBase
        unclaimed.clear()
        if (prev != null) {
            for (i in prev.lightIds.indices) unclaimed.put(prev.lights[i].owner, i)
        }
        val count = lights.size
        if (kept.size < count) kept = IntArray(maxOf(count, kept.size * 2))
        var resolved: ArrayList<SurfaceLight>? = null
        for (i in 0..<count) {
            val prevIdx = unclaimed.removeInt(lights[i].owner)
            if (prevIdx >= 0) {
                kept[i] = prev!!.lightIds[prevIdx]
                val prevLight = prev.lights[prevIdx]
                if (prevLight !== lights[i] && prevLight == lights[i]) {
                    if (resolved == null) resolved = ArrayList(lights)
                    resolved[i] = prevLight
                }
            } else {
                kept[i] = -1
            }
        }
        if (!unclaimed.isEmpty()) {
            val it = unclaimed.keys.iterator()
            while (it.hasNext()) numbers.slots.free(it.next())
            unclaimed.clear()
        }
        changed.add(key)
        if (count == 0) {
            if (prev != null) numbers.sectionMap.free(prev.mapBlock)
            sections.remove(key)
            return 0
        }
        val finalLights = resolved ?: lights
        var sameIds = prev != null && prev.lightIds.size == count
        for (i in 0..<count) {
            if (kept[i] < 0) {
                kept[i] = numbers.slots.allocate(finalLights[i].owner)
                sameIds = false
            } else if (sameIds && prev!!.lightIds[i] != kept[i]) {
                sameIds = false
            }
        }
        if (sameIds) {
            prev!!.lights = finalLights
            return prev.lightBase
        }
        val lightIds = IntArray(count) { kept[it] }
        val block = prev?.mapBlock?.takeIf { count in 1..it.size }
        if (prev != null && block == null) numbers.sectionMap.free(prev.mapBlock)
        val section = Section(block ?: numbers.sectionMap.allocate(count), lightIds, finalLights)
        sections.put(key, section)
        return section.lightBase
    }

    private fun sameLights(a: List<SurfaceLight>, b: List<SurfaceLight>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i] !== b[i] && a[i] != b[i]) return false
        return true
    }

    fun clear() = sections.keys.toLongArray().forEach { replace(it, emptyList()) }
}

class SceneLightSink : LightSink {
    internal val numbers = LightNumbers()
    private val terrain = LightArena(numbers)
    private val still = LightArena(numbers)
    private val stillEntities = LightArena(numbers)
    private val moving = LightArena(numbers)
    internal val arenas = listOf(terrain, still, stillEntities, moving)

    override fun putTerrainSection(key: Long, emitters: SectionEmitters): Int = terrain.replace(key, emitters.lights)
    override fun removeTerrainSection(key: Long) {
        terrain.replace(key, emptyList())
    }

    override fun clearTerrain() = terrain.clear()
    override fun putFeatureSection(key: Long, emitters: SectionEmitters): Int = still.replace(key, emitters.lights)
    override fun removeFeatureSection(key: Long) {
        still.replace(key, emptyList())
    }

    override fun putEntitySection(key: Long, emitters: SectionEmitters): Int = stillEntities.replace(key, emitters.lights)
    override fun removeEntitySection(key: Long) {
        stillEntities.replace(key, emptyList())
    }

    override fun putMoving(emitters: SectionEmitters): Int = moving.replace(0L, emitters.lights)
    override fun clearFeatures() {
        still.clear(); stillEntities.clear(); moving.clear()
    }
}

private class LightSide(var nx: Float = 0f, var ny: Float = 0f, var nz: Float = 0f) {
    val faces = IntArrayList()
    var backmost = Float.POSITIVE_INFINITY

    fun reset(x: Float, y: Float, z: Float) {
        nx = x; ny = y; nz = z; faces.clear(); backmost = Float.POSITIVE_INFINITY
    }

    fun looks(x: Float, y: Float, z: Float): Boolean {
        val dx = nx - x; val dy = ny - y; val dz = nz - z
        return dx * dx + dy * dy + dz * dz <= NORMAL_ERROR_SQUARED
    }

    class Scratch {
        private val pool = ArrayList<LightSide>()
        val sides = ArrayList<LightSide>()

        fun collect(faces: EmitterFaces): List<LightSide> {
            sides.clear()
            val fl = faces.floats
            var last: LightSide? = null
            for (i in 0..<minOf(faces.count, MAX_LIGHT_QUADS)) {
                val f = i * EmitterFaces.FLOAT_STRIDE
                val cx = fl[f + 4] * fl[f + 8] - fl[f + 5] * fl[f + 7]
                val cy = fl[f + 5] * fl[f + 6] - fl[f + 3] * fl[f + 8]
                val cz = fl[f + 3] * fl[f + 7] - fl[f + 4] * fl[f + 6]
                val inv = 1f / sqrt(cx * cx + cy * cy + cz * cz)
                val x = cx * inv; val y = cy * inv; val z = cz * inv
                var side: LightSide? = if (last != null && last.looks(x, y, z)) last else null
                if (side == null) {
                    for (j in 0..<sides.size) {
                        val candidate = sides[j]
                        if (candidate.looks(x, y, z)) {
                            side = candidate; break
                        }
                    }
                }
                if (side == null) {
                    val idx = sides.size
                    side = if (idx < pool.size) pool[idx] else LightSide().also { pool.add(it) }
                    side.reset(x, y, z)
                    sides.add(side)
                }
                side.faces.add(i)
                val b = faces.backmost(i, side.nx, side.ny, side.nz)
                if (b < side.backmost) side.backmost = b
                last = side
            }
            return sides
        }
    }

    companion object {
        const val NORMAL_ERROR_SQUARED = 3f / (Byte.MAX_VALUE * Byte.MAX_VALUE)
    }
}

private class SpritePixels(
    var texture: Int, var size: Int, var left: Float, var top: Float, var right: Float, var bottom: Float,
    var tint: Int, var lit: Boolean, var cutout: Boolean,
) {
    val x: Int get() = left.toInt()
    val y: Int get() = top.toInt()
    val width: Int get() = ceil(right).toInt() - x
    val height: Int get() = ceil(bottom).toInt() - y
    val entries: Int get() = Math.multiplyExact(width, height) + PIXEL_HEADER_ENTRIES

    fun copy() = SpritePixels(texture, size, left, top, right, bottom, tint, lit, cutout)

    fun matches(o: SpritePixels): Boolean =
        texture == o.texture && size == o.size && left == o.left && top == o.top && right == o.right && bottom == o.bottom &&
            tint == o.tint && lit == o.lit && cutout == o.cutout

    override fun equals(other: Any?): Boolean = other === this || (other is SpritePixels && matches(other))

    override fun hashCode(): Int {
        var h = texture
        h = 31 * h + size
        h = 31 * h + left.toBits()
        h = 31 * h + top.toBits()
        h = 31 * h + right.toBits()
        h = 31 * h + bottom.toBits()
        h = 31 * h + tint
        h = 31 * h + (if (lit) 1231 else 1237)
        h = 31 * h + (if (cutout) 1231 else 1237)
        return h
    }

    fun bakeAt(t: IntArray, o: Int, pool: Int) {
        t[o] = if (cutout) texture or CUTOUT_TEX else texture; t[o + 1] = size
        t[o + 2] = left.toRawBits(); t[o + 3] = top.toRawBits(); t[o + 4] = right.toRawBits(); t[o + 5] = bottom.toRawBits()
        t[o + 6] = tint; t[o + 7] = (if (lit) 1f else 0f).toRawBits(); t[o + 8] = pool
    }
}

private fun fillSpriteProbe(faces: EmitterFaces, i: Int, size: Int, out: SpritePixels): Boolean {
    val w = (size ushr 16).toFloat(); val h = (size and HALF_MASK).toFloat()
    val far = if (faces.lone(i)) 0f else 1f
    val f = i * EmitterFaces.FLOAT_STRIDE; val fl = faces.floats
    val uvx = fl[f + 9]; val uvy = fl[f + 10]
    val du1 = fl[f + 11]; val dv1 = fl[f + 12]; val du2 = fl[f + 13]; val dv2 = fl[f + 14]
    val tiled = faces.tiles(i) > 1
    val l = ((uvx + minOf(0f, du1, du2, far * (du1 + du2))) * w).coerceIn(0f, w)
    val t = if (tiled) 0f else ((uvy + minOf(0f, dv1, dv2, far * (dv1 + dv2))) * h).coerceIn(0f, h)
    val r = ((uvx + maxOf(0f, du1, du2, far * (du1 + du2))) * w).coerceIn(0f, w)
    val b = if (tiled) h else ((uvy + maxOf(0f, dv1, dv2, far * (dv1 + dv2))) * h).coerceIn(0f, h)
    if (!(r > l && b > t)) return false
    val k = i * EmitterFaces.INT_STRIDE
    out.texture = faces.ints[k + EmitterFaces.TEXTURE]
    out.size = size
    out.left = l; out.top = t; out.right = r; out.bottom = b
    out.tint = faces.ints[k + EmitterFaces.TINT]
    out.lit = fl[f + 15] > 0f
    out.cutout = faces.ints[k + EmitterFaces.FLAGS] and EmissiveQuads.CUTOUT != 0
    return true
}

private fun writeQuad(faces: EmitterFaces, i: Int, sp: SpritePixels?, size: Int, t: IntArray, o: Int, pool: Int) {
    val f = i * EmitterFaces.FLOAT_STRIDE; val fl = faces.floats
    for (c in 0..<9) t[o + c] = fl[f + c].toRawBits()
    if (sp == null) return
    val w = size ushr 16; val h = size and HALF_MASK
    t[o + 10] = pool
    t[o + 11] = faces.ints[i * EmitterFaces.INT_STRIDE + EmitterFaces.FLAGS] or HAS_PIXELS or
        (java.lang.Float.floatToFloat16(if (sp.lit) fl[f + 15] else 1f).toInt() shl 16)
    val ax = fl[f + 11]; val ay = fl[f + 12]; val bx = fl[f + 13]; val by = fl[f + 14]
    val det = ax * by - ay * bx
    val u = sp.x.toFloat() / w - fl[f + 9]; val v = sp.y.toFloat() / h - fl[f + 10]
    t[o + 12] = ((u * by - v * bx) / det).toRawBits(); t[o + 13] = ((v * ax - u * ay) / det).toRawBits()
    t[o + 14] = packHalf(by / (det * w), -bx / (det * h))
    t[o + 15] = packHalf(-ay / (det * w), ax / (det * h))
}

private fun packHalf(a: Float, b: Float): Int =
    (java.lang.Float.floatToFloat16(a).toInt() and HALF_MASK) or (java.lang.Float.floatToFloat16(b).toInt() shl 16)

private class SpritePixelTablePool {
    class Table(val pixels: SpritePixels, val block: BlockAllocator.Block, val animated: Boolean, val ephemeral: Boolean, var refs: Int = 1)

    val allocator = BlockAllocator()
    val probe = SpritePixels(0, 0, 0f, 0f, 0f, 0f, 0, false, false)
    private val tables = HashMap<SpritePixels, Table>()
    private val animated = LinkedHashSet<Table>()
    private val nonBlock = LinkedHashSet<Table>()
    private val added = LinkedHashSet<Table>()
    private var animatedWordsCache: IntArray? = null

    fun retain(keyProbe: SpritePixels, textureAnimates: (Int, Int, Int, Int, Int) -> Boolean): Table = tables[keyProbe]?.also { it.refs++ } ?: run {
        val px = keyProbe.copy()
        val texIdx = px.texture and TEX_MASK
        val isBlock = texIdx == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        val anim = if (isBlock) BlockAtlasIngest.animatesPixels(px.x, px.y, px.width, px.height)
        else textureAnimates(texIdx, px.x, px.y, px.width, px.height)
        Table(px, allocator.allocate(px.entries), anim, ephemeral = !isBlock || anim).also {
            tables[px] = it; added += it
            if (anim) {
                animated += it; animatedWordsCache = null
            }
            if (!isBlock) nonBlock += it
        }
    }

    fun release(t: Table) {
        if (--t.refs == 0 && t.ephemeral) {
            tables.remove(t.pixels); nonBlock -= t; added -= t; allocator.free(t.block)
            if (animated.remove(t)) animatedWordsCache = null
        }
    }

    fun rebakeTextures(indices: IntArray) {
        for (t in nonBlock) {
            val tex = t.pixels.texture and TEX_MASK
            for (idx in indices) if (idx == tex) {
                added += t; break
            }
        }
    }

    fun drainBakeWords(tick: Boolean): IntArray {
        if (!tick) {
            if (added.isEmpty()) return EMPTY_WORDS
            val words = IntArray(added.size * BAKE_WORDS)
            var i = 0
            for (t in added) t.pixels.bakeAt(words, i++ * BAKE_WORDS, t.block.first)
            added.clear()
            return words
        }
        if (added.isEmpty()) {
            if (animated.isEmpty()) return EMPTY_WORDS
            return animatedWordsCache ?: IntArray(animated.size * BAKE_WORDS).also { words ->
                var i = 0
                for (t in animated) t.pixels.bakeAt(words, i++ * BAKE_WORDS, t.block.first)
                animatedWordsCache = words
            }
        }
        added.addAll(animated)
        val words = IntArray(added.size * BAKE_WORDS)
        var i = 0
        for (t in added) t.pixels.bakeAt(words, i++ * BAKE_WORDS, t.block.first)
        added.clear()
        return words
    }

    private companion object {
        val EMPTY_WORDS = IntArray(0)
    }
}

class NeeAtLights(private val context: VulkanContext) : AutoCloseable {
    private enum class Region(val words: Int, val persistent: Boolean = false) {
        LIGHTS(LIGHT_WORDS, true), QUADS(QUAD_WORDS, true), PIXELS(PIXEL_WORDS, true),
        BAKES(BAKE_WORDS), ACTIVE(1, true), DIRTY(1), PREFIX(1), GROUPS(1), SKY(1, true), SECTION_MAP(1, true),
        SECTION_HASH(SECTION_HASH_WORDS, true), SECTIONS(SECTION_WORDS, true), SECTION_LIGHTS(1, true),
        SECTION_PREFIX(1, true), DIRTY_SECTIONS(1), SIDES(SIDE_WORDS, true),
    }

    private class WriteBuffer {
        var words = IntArray(4096); private set
        var wordCount = 0; private set
        var regions = IntArray(256); private set
        var indices = IntArray(256); private set
        var starts = IntArray(256); private set
        var lengths = IntArray(256); private set
        var count = 0; private set

        fun clear() {
            wordCount = 0; count = 0
        }

        val isNotEmpty: Boolean get() = count > 0

        fun alloc(region: Region, index: Int, len: Int): Int {
            if (len <= 0) return wordCount
            val start = wordCount
            val end = start + len
            if (words.size < end) words = words.copyOf(maxOf(end, words.size * 2))
            if (count == regions.size) {
                val next = regions.size * 2
                regions = regions.copyOf(next)
                indices = indices.copyOf(next)
                starts = starts.copyOf(next)
                lengths = lengths.copyOf(next)
            }
            regions[count] = region.ordinal
            indices[count] = index
            starts[count] = start
            lengths[count] = len
            count++
            wordCount = end
            return start
        }

        fun add(region: Region, index: Int, src: IntArray, len: Int = src.size) {
            if (len <= 0) return
            val dst = alloc(region, index, len)
            src.copyInto(words, dst, 0, len)
        }

        fun addInt(region: Region, index: Int, value: Int) {
            val dst = alloc(region, index, 1)
            words[dst] = value
        }
    }
    private class Allocation(
        var light: SurfaceLight, var quads: BlockAllocator.Block, var sides: BlockAllocator.Block,
        var tables: List<SpritePixelTablePool.Table>, var sectionKey: Long,
    )

    private class SectionEntry(
        val index: Int,
        val lights: IntOpenHashSet = IntOpenHashSet(4),
        var block: BlockAllocator.Block? = null,
        var listDirty: Boolean = true,
    )

    private val allocations = Int2ObjectOpenHashMap<Allocation>()
    private val animated = IntOpenHashSet()
    private val animatedSectionRefs = Int2IntOpenHashMap()
    private var animatedIdsCache: IntArray? = null
    private var animatedSectionIdsCache: IntArray? = null
    private val sectionEntries = Long2ObjectOpenHashMap<SectionEntry>()
    private val freeSectionIndices = IntArrayList()
    private val clearedSectionIndices = IntOpenHashSet()
    private var sectionEnd = 0
    private var sectionLightBlocks = BlockAllocator()
    private val halo = Long2LongOpenHashMap()
    private val dirtyHaloKeys = LongOpenHashSet()
    private val dirtyHashSlots = IntOpenHashSet()
    private val dirtySections = LongOpenHashSet()
    private var sectionHashSize = 0
    private var sectionHashMask = 0
    private var sectionHashWords = IntArray(0)
    private var quadBlocks = BlockAllocator()
    private var sideBlocks = BlockAllocator()
    private var pool = SpritePixelTablePool()
    private val sideScratch = LightSide.Scratch()
    private var buffer: DeviceBuffer? = null
    private var scratch: ByteBuffer? = null
    private var offsets = IntArray(Region.entries.size)
    private var capacity = IntArray(Region.entries.size)
    private var needsFullSync = true
    private var environmentReady = false
    private var atlasSize = 0
    private var atlasRevision = -1L
    private var animationTick = -1L
    private var previousSunOn: Boolean? = null
    private var previousMoonOn: Boolean? = null
    private val frameWrites = WriteBuffer()
    private val framePendingWrites = Int2ObjectOpenHashMap<SurfaceLight>()
    private val frameDirty = IntOpenHashSet()
    private val frameDirtyIds = IntArrayList()
    private val frameDirtySecs = IntArrayList()
    private val frameDirtySecMask = BitSet()
    private val frameNeeded = IntArray(Region.entries.size)
    private val frameWords = IntArray(6)
    private val lastFrameWords = IntArray(6)
    private val frameHeader = IntArray(HEADER_WORDS)
    private var hasUploadedHeader = false
    private val retired = ArrayList<DeviceBuffer>()

    var environmentUpdateRequired = true; private set
    var surfaceUpdateRequired = true; private set
    var weightsUpdateRequired = true; private set
    var lampsSwitched = true; private set
    var lightCount = 0; private set
    var tableCount = 0; private set
    var dirtyLightCount = 0; private set
    var sectionCount = 0; private set
    var dirtySectionCount = 0; private set

    fun invalidate() {
        needsFullSync = true; environmentReady = false; hasUploadedHeader = false; previousSunOn = null; previousMoonOn = null
    }

    fun submitted(token: CompletionToken) {
        environmentReady = true; retired.forEach { context.retire(token, it::close) }; retired.clear()
    }

    fun prepare(
        cmd: VkCommandBuffer, lights: SceneLightSink, blockAtlasSize: Int, textureSize: (Int) -> Int, closedTextures: IntArray,
        sunOn: Boolean, moonOn: Boolean, skyChanged: Boolean,
        textureAnimates: (Int, Int, Int, Int, Int) -> Boolean = { _, _, _, _, _ -> false },
    ): Long {
        val slots = lights.numbers.slots
        val rev = BlockAtlasIngest.reloadRevision
        val tick = BlockAtlasIngest.animationTick
        val writes = frameWrites.also { it.clear() }
        val dirty = frameDirty.also { it.clear() }
        val fullSync = needsFullSync || blockAtlasSize != atlasSize || rev != atlasRevision
        val tickChanged = tick != animationTick
        if (fullSync) {
            allocations.clear(); animated.clear(); animatedSectionRefs.clear()
            animatedIdsCache = null; animatedSectionIdsCache = null
            sectionEntries.clear(); freeSectionIndices.clear()
            clearedSectionIndices.clear(); sectionEnd = 0; sectionLightBlocks = BlockAllocator(); halo.clear()
            dirtyHaloKeys.clear(); dirtySections.clear(); sectionHashSize = 0; sectionHashMask = 0
            quadBlocks = BlockAllocator(); sideBlocks = BlockAllocator(); pool = SpritePixelTablePool(); atlasSize = blockAtlasSize; atlasRevision = rev
        }
        val texSize = { tex: Int ->
            (tex and TEX_MASK).let {
                if (it == TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX) atlasSize else textureSize(it)
            }
        }
        val darkened = slots.drainDarkened()
        for (id in darkened) {
            val prevAlloc = allocations.remove(id)
            if (animated.remove(id) && prevAlloc != null) {
                decAnimatedSection(prevAlloc.sectionKey)
                animatedIdsCache = null
            }
            prevAlloc?.let { removeFromSection(it.sectionKey, id); freeAllocation(it) }
            if (!slots.isActive(id)) writeDarkLight(writes, id - FIRST_SURFACE, slots.generation(id))
        }
        val pending = framePendingWrites.also { it.clear() }
        for (arena in lights.arenas) sync(arena, fullSync, writes, pending)
        val handedOff = slots.drainHandoff()
        if (!fullSync && handedOff.isNotEmpty()) resolveHandoffs(lights.arenas, slots, handedOff, pending)
        if (!pending.isEmpty()) {
            val it = pending.int2ObjectEntrySet().fastIterator()
            while (it.hasNext()) {
                val e = it.next()
                val id = e.intKey
                var light = e.value
                if (!fullSync && slots.isShared(id)) {
                    val live = findLiveLight(lights.arenas, id)
                    if (live != null) {
                        val current = allocations.get(id)?.light
                        if (current === live || current == live) continue
                        light = live
                    }
                }
                write(id, light, slots, texSize, textureAnimates, writes, dirty)
            }
            pending.clear()
        }
        val tickAnimated = !fullSync && tickChanged && !animated.isEmpty()
        if (!fullSync && closedTextures.isNotEmpty()) pool.rebakeTextures(closedTextures)
        val bakeWords = pool.drainBakeWords(tickChanged); animationTick = tick

        val moved = slots.drainMoved()
        lightCount = slots.active.size; tableCount = bakeWords.size / BAKE_WORDS
        environmentUpdateRequired = skyChanged || !environmentReady
        if (!fullSync) moved.forEach { writes.addInt(Region.ACTIVE, it, slots.active.getInt(it)) }
        else if (lightCount > 0) writes.add(Region.ACTIVE, 0, slots.active.elements(), lightCount)
        flushSections(writes, tickAnimated)
        dirtyLightCount = writeDirtyWords(writes, dirty, tickAnimated)
        if (bakeWords.isNotEmpty()) writes.add(Region.BAKES, 0, bakeWords)
        val skyPowerChanged = previousSunOn != sunOn || previousMoonOn != moonOn
        previousSunOn = sunOn; previousMoonOn = moonOn
        surfaceUpdateRequired = writes.isNotEmpty
        weightsUpdateRequired = fullSync || dirtyLightCount > 0 || darkened.isNotEmpty() || moved.isNotEmpty()
        lampsSwitched = fullSync || skyPowerChanged || darkened.isNotEmpty() || slots.drainRevived()

        frameNeeded[Region.LIGHTS.ordinal] = slots.end - FIRST_SURFACE
        frameNeeded[Region.QUADS.ordinal] = quadBlocks.end
        frameNeeded[Region.SIDES.ordinal] = sideBlocks.end
        frameNeeded[Region.PIXELS.ordinal] = pool.allocator.end
        frameNeeded[Region.BAKES.ordinal] = tableCount
        frameNeeded[Region.ACTIVE.ordinal] = lightCount
        frameNeeded[Region.DIRTY.ordinal] = dirtyLightCount
        frameNeeded[Region.PREFIX.ordinal] = lightCount
        frameNeeded[Region.GROUPS.ordinal] = neeAtGroups(lightCount)
        frameNeeded[Region.SKY.ordinal] = SKY_WORDS
        frameNeeded[Region.SECTION_MAP.ordinal] = lights.numbers.sectionMap.end
        frameNeeded[Region.SECTION_HASH.ordinal] = sectionHashSize
        frameNeeded[Region.SECTIONS.ordinal] = sectionCount
        frameNeeded[Region.SECTION_LIGHTS.ordinal] = sectionLightBlocks.end
        frameNeeded[Region.SECTION_PREFIX.ordinal] = sectionLightBlocks.end
        frameNeeded[Region.DIRTY_SECTIONS.ordinal] = dirtySectionCount
        val prev = buffer
        val target = grow(cmd, frameNeeded)
        if (target !== prev) {
            surfaceUpdateRequired = true; weightsUpdateRequired = true
        }
        frameWords[0] = lightCount; frameWords[1] = tableCount; frameWords[2] = dirtyLightCount
        frameWords[3] = slots.end; frameWords[4] = sectionCount; frameWords[5] = sectionHashMask
        if (surfaceUpdateRequired) {
            offsets.copyInto(frameHeader); frameWords.copyInto(frameHeader, offsets.size)
            frameHeader[HEADER_WORDS - 2] = 0; frameHeader[HEADER_WORDS - 1] = dirtySectionCount
            upload(cmd, target, frameHeader, writes)
            frameWords.copyInto(lastFrameWords); hasUploadedHeader = true
        } else if (!hasUploadedHeader || !frameWords.contentEquals(lastFrameWords)) {
            MemoryStack.stackPush().use { s ->
                val b = s.mallocInt(6).put(frameWords).flip()
                cmd.transferBetweenShaders(context.shaderStages) { VK10.vkCmdUpdateBuffer(cmd, target.handle(), offsets.size * 4L, b) }
            }
            frameWords.copyInto(lastFrameWords); hasUploadedHeader = true
        }
        needsFullSync = false
        return target.handle()
    }

    private fun sync(
        arena: LightArena, full: Boolean, writes: WriteBuffer, pending: Int2ObjectOpenHashMap<SurfaceLight>,
    ) {
        if (!full && arena.changed.isEmpty()) return
        val keys = if (full) arena.sections.keys.iterator() else arena.changed.iterator()
        while (keys.hasNext()) {
            val section = arena.sections[keys.nextLong()] ?: continue
            if (full || section.mapDirty) {
                writes.add(Region.SECTION_MAP, section.mapBlock.first, section.lightIds)
                section.mapDirty = false
            }
            val lightIds = section.lightIds
            val lights = section.lights
            for (i in lights.indices) {
                val id = lightIds[i]
                val light = lights[i]
                val current = allocations.get(id)?.light
                if (current !== light && current != light) pending.put(id, light)
                else pending.remove(id)
            }
        }
        arena.changed.clear()
    }

    private fun resolveHandoffs(
        arenas: List<LightArena>, slots: LightSlots, handedOff: IntArray, pending: Int2ObjectOpenHashMap<SurfaceLight>,
    ) {
        for (id in handedOff) {
            if (!slots.isActive(id) || pending.containsKey(id)) continue
            val live = findLiveLight(arenas, id) ?: continue
            val current = allocations.get(id)?.light
            if (current !== live && current != live) pending.put(id, live)
        }
    }

    private fun findLiveLight(arenas: List<LightArena>, id: Int): SurfaceLight? {
        for (a in arenas.lastIndex downTo 0) {
            val it = arenas[a].sections.values.iterator()
            while (it.hasNext()) {
                val section = it.next()
                val ids = section.lightIds
                for (i in ids.indices) if (ids[i] == id) return section.lights[i]
            }
        }
        return null
    }

    private fun write(
        id: Int, light: SurfaceLight, slots: LightSlots, texSize: (Int) -> Int,
        textureAnimates: (Int, Int, Int, Int, Int) -> Boolean, writes: WriteBuffer, dirty: IntOpenHashSet,
    ) {
        val old = allocations.get(id)
        val wasAnimated = animated.contains(id)
        val sectionKey = SectionPos.asLong(light.origin)
        if (old?.sectionKey == sectionKey) dirtySections.add(sectionKey) else {
            if (wasAnimated && old != null) decAnimatedSection(old.sectionKey)
            old?.let { removeFromSection(it.sectionKey, id) }; addToSection(sectionKey, id)
        }
        val faces = light.faces
        val sides = sideScratch.collect(faces)
        val quadCount = minOf(faces.count, MAX_LIGHT_QUADS)
        val quads = if (old != null && old.quads.size == BlockAllocator.blockSize(quadCount)) old.quads else quadBlocks.allocate(quadCount)
        val sideBlock = if (old != null && old.sides.size == BlockAllocator.blockSize(sides.size)) old.sides else sideBlocks.allocate(sides.size)
        val quadOff = writes.alloc(Region.QUADS, quads.first, quadCount * QUAD_WORDS)
        val sideOff = writes.alloc(Region.SIDES, sideBlock.first, sides.size * SIDE_WORDS)
        val lightOff = writes.alloc(Region.LIGHTS, id - FIRST_SURFACE, LIGHT_WORDS)
        val buf = writes.words
        val oldTables = old?.tables
        var newTables: ArrayList<SpritePixelTablePool.Table>? = if (oldTables == null) ArrayList(quadCount) else null
        var matchedTables = 0
        var anyAnimated = false
        var quad = 0
        for (i in 0..<sides.size) {
            val side = sides[i]
            val o = sideOff + i * SIDE_WORDS
            buf[o] = TriangleRecord.packDirection(side.nx, side.ny, side.nz)
            buf[o + 1] = side.backmost.toRawBits()
            buf[o + 2] = 0
            buf[o + 3] = quad or (side.faces.size shl 16)
            for (k in 0..<side.faces.size) {
                val face = side.faces.getInt(k)
                val size = texSize(faces.ints[face * EmitterFaces.INT_STRIDE + EmitterFaces.TEXTURE])
                val table = if (!fillSpriteProbe(faces, face, size, pool.probe)) null else {
                    val nt = newTables
                    if (nt == null && matchedTables < oldTables!!.size && oldTables[matchedTables].pixels.matches(pool.probe)) {
                        oldTables[matchedTables++]
                    } else {
                        val list = nt ?: ArrayList<SpritePixelTablePool.Table>(quadCount).also { dst ->
                            for (m in 0..<matchedTables) dst.add(oldTables!![m].also { it.refs++ })
                            newTables = dst
                        }
                        pool.retain(pool.probe, textureAnimates).also { list += it }
                    }
                }
                if (table != null && table.animated) anyAnimated = true
                val qo = quadOff + quad++ * QUAD_WORDS
                buf[qo + 9] = 0; buf[qo + 10] = 0; buf[qo + 11] = 0
                buf[qo + 12] = 0; buf[qo + 13] = 0; buf[qo + 14] = 0; buf[qo + 15] = 0
                writeQuad(faces, face, table?.pixels, size, buf, qo, table?.block?.first ?: 0)
            }
        }
        val tables: List<SpritePixelTablePool.Table> = newTables ?: if (matchedTables == oldTables!!.size) {
            oldTables
        } else {
            ArrayList<SpritePixelTablePool.Table>(matchedTables).also { dst ->
                for (m in 0..<matchedTables) dst.add(oldTables[m].also { it.refs++ })
            }
        }
        buf[lightOff] = light.origin.x
        buf[lightOff + 1] = light.origin.y
        buf[lightOff + 2] = light.origin.z
        buf[lightOff + 3] = quads.first
        buf[lightOff + 4] = slots.generation(id) or (sides.size shl 16)
        buf[lightOff + 5] = 0
        buf[lightOff + 6] = 0
        buf[lightOff + 7] = sideBlock.first
        dirty.add(id)
        if (anyAnimated) {
            if (animated.add(id)) {
                animatedIdsCache = null
                incAnimatedSection(sectionKey)
            } else if (old != null && old.sectionKey != sectionKey) {
                incAnimatedSection(sectionKey)
            }
        } else if (wasAnimated) {
            animated.remove(id)
            animatedIdsCache = null
            if (old == null || old.sectionKey == sectionKey) decAnimatedSection(sectionKey)
        }
        if (old != null) {
            if (old.quads !== quads) quadBlocks.free(old.quads)
            if (old.sides !== sideBlock) sideBlocks.free(old.sides)
            if (old.tables !== tables) old.tables.forEach(pool::release)
            old.light = light; old.quads = quads; old.sides = sideBlock; old.tables = tables; old.sectionKey = sectionKey
        } else {
            allocations.put(id, Allocation(light, quads, sideBlock, tables, sectionKey))
        }
    }

    private fun incAnimatedSection(sk: Long) {
        val idx = sectionEntries.get(sk)?.index ?: return
        if (animatedSectionRefs.addTo(idx, 1) == 0) animatedSectionIdsCache = null
    }

    private fun decAnimatedSection(sk: Long) {
        val idx = sectionEntries.get(sk)?.index ?: return
        if (animatedSectionRefs.addTo(idx, -1) <= 1) {
            animatedSectionRefs.remove(idx)
            animatedSectionIdsCache = null
        }
    }

    private fun animatedIds(): IntArray = animatedIdsCache ?: animated.toIntArray().also { animatedIdsCache = it }

    private fun animatedSectionIds(): IntArray =
        animatedSectionIdsCache ?: animatedSectionRefs.keys.toIntArray().also { animatedSectionIdsCache = it }

    private fun writeDirtyWords(writes: WriteBuffer, dirty: IntOpenHashSet, tickAnimated: Boolean): Int {
        if (!tickAnimated) {
            if (dirty.isEmpty()) return 0
            val dst = writes.alloc(Region.DIRTY, 0, dirty.size)
            val out = writes.words
            var p = dst
            val it = dirty.iterator()
            while (it.hasNext()) out[p++] = it.nextInt()
            return dirty.size
        }
        val animIds = animatedIds()
        if (dirty.isEmpty()) {
            writes.add(Region.DIRTY, 0, animIds)
            return animIds.size
        }
        val out = frameDirtyIds.also { it.clear() }
        val it = dirty.iterator()
        while (it.hasNext()) out.add(it.nextInt())
        for (id in animIds) if (!dirty.contains(id)) out.add(id)
        writes.add(Region.DIRTY, 0, out.elements(), out.size)
        return out.size
    }

    private fun freeAllocation(a: Allocation) {
        quadBlocks.free(a.quads); sideBlocks.free(a.sides); a.tables.forEach(pool::release)
    }

    /** No flux, but still the same light. */
    private fun writeDarkLight(writes: WriteBuffer, index: Int, generation: Int) {
        val o = writes.alloc(Region.LIGHTS, index, LIGHT_WORDS)
        val b = writes.words
        b[o] = 0; b[o + 1] = 0; b[o + 2] = 0; b[o + 3] = 0
        b[o + 4] = generation; b[o + 5] = 0; b[o + 6] = 0; b[o + 7] = 0
    }

    private fun addToSection(sk: Long, id: Int) {
        val e = sectionEntries[sk] ?: SectionEntry(
            if (freeSectionIndices.isEmpty) sectionEnd++ else freeSectionIndices.popInt(),
        ).also {
            clearedSectionIndices.remove(it.index); sectionEntries.put(sk, it); updateHalo(sk, it.index, true)
        }
        if (e.lights.add(id)) {
            e.listDirty = true; dirtySections.add(sk)
        }
    }

    private fun removeFromSection(sk: Long, id: Int) {
        val e = sectionEntries[sk] ?: return
        if (!e.lights.remove(id)) return
        if (e.lights.isEmpty()) {
            sectionEntries.remove(sk); e.block?.let(sectionLightBlocks::free); freeSectionIndices.add(e.index)
            clearedSectionIndices.add(e.index); dirtySections.remove(sk); updateHalo(sk, e.index, false)
        } else {
            e.listDirty = true; dirtySections.add(sk)
        }
    }

    private fun updateHalo(sk: Long, index: Int, add: Boolean) {
        val sx = SectionPos.x(sk)
        val sy = SectionPos.y(sk)
        val sz = SectionPos.z(sk)
        if (add) {
            halo.put(sk, (halo.get(sk) and 0xFFFF_FFFFL) or ((index + 1).toLong() shl 32))
            dirtyHaloKeys.add(sk)
            for (oy in -1..1) for (oz in -1..1) for (ox in -1..1) {
                val obs = SectionPos.asLong(sx + ox, sy + oy, sz + oz)
                halo.put(obs, halo.get(obs) or (1L shl ((1 - oy) * 9 + (1 - oz) * 3 + (1 - ox))))
                dirtyHaloKeys.add(obs)
            }
        } else {
            (halo.get(sk) and 0xFFFF_FFFFL).let { if (it == 0L) halo.remove(sk) else halo.put(sk, it) }
            dirtyHaloKeys.add(sk)
            for (oy in -1..1) for (oz in -1..1) for (ox in -1..1) {
                val obs = SectionPos.asLong(sx + ox, sy + oy, sz + oz)
                val next = halo.get(obs) and (1L shl ((1 - oy) * 9 + (1 - oz) * 3 + (1 - ox))).inv()
                if (next == 0L) halo.remove(obs) else halo.put(obs, next)
                dirtyHaloKeys.add(obs)
            }
        }
    }

    private fun flushSections(writes: WriteBuffer, tickAnimated: Boolean) {
        if (sectionEntries.isEmpty()) {
            sectionCount = 0; dirtySectionCount = 0; sectionHashSize = 0; sectionHashMask = 0
            dirtySections.clear(); clearedSectionIndices.clear(); dirtyHaloKeys.clear()
            return
        }
        sectionCount = sectionEnd
        if (!clearedSectionIndices.isEmpty()) {
            val clearedIt = clearedSectionIndices.iterator()
            while (clearedIt.hasNext()) writes.add(Region.SECTIONS, clearedIt.nextInt(), ZERO_SECTION)
            clearedSectionIndices.clear()
        }
        if (dirtySections.isEmpty()) {
            val animSecs = if (tickAnimated) animatedSectionIds() else EMPTY_INTS
            dirtySectionCount = animSecs.size
            if (dirtySectionCount > 0) writes.add(Region.DIRTY_SECTIONS, 0, animSecs)
        } else {
            val ids = frameDirtySecs.also { it.clear() }
            val mask = frameDirtySecMask
            if (tickAnimated) mask.clear()
            val secIt = dirtySections.iterator()
            while (secIt.hasNext()) {
                val e = sectionEntries[secIt.nextLong()] ?: continue
                ids.add(e.index)
                if (tickAnimated) mask.set(e.index)
                if (e.listDirty) {
                    val c = e.lights.size
                    var b = e.block
                    if (b == null || c > b.size || c * 2 < b.size) {
                        b?.let(sectionLightBlocks::free); b = sectionLightBlocks.allocate(c); e.block = b
                    }
                    val lo = writes.alloc(Region.SECTION_LIGHTS, b.first, c)
                    val lBuf = writes.words
                    var p = lo
                    val lit = e.lights.iterator()
                    while (lit.hasNext()) lBuf[p++] = lit.nextInt()
                    val so = writes.alloc(Region.SECTIONS, e.index, SECTION_WORDS)
                    val sBuf = writes.words
                    sBuf[so] = b.first; sBuf[so + 1] = c; sBuf[so + 2] = 0; sBuf[so + 3] = 0
                    e.listDirty = false
                }
            }
            dirtySections.clear()
            if (tickAnimated) {
                for (secIdx in animatedSectionIds()) if (!mask.get(secIdx)) ids.add(secIdx)
            }
            dirtySectionCount = ids.size
            if (dirtySectionCount > 0) writes.add(Region.DIRTY_SECTIONS, 0, ids.elements(), ids.size)
        }
        if (!dirtyHaloKeys.isEmpty()) {
            val neededTbl = VulkanMemory.nextPowerOfTwo(maxOf(64L, halo.size * 2L)).toInt()
            if (sectionHashSize < neededTbl) {
                val mask = neededTbl - 1
                val wordCount = neededTbl * SECTION_HASH_WORDS
                val words = if (sectionHashWords.size == wordCount) sectionHashWords.also { it.fill(0) }
                else IntArray(wordCount).also { sectionHashWords = it }
                val it = halo.long2LongEntrySet().fastIterator()
                while (it.hasNext()) {
                    val e = it.next()
                    val k = e.longKey
                    val p = e.longValue
                    val lo = hashKeyLo(k)
                    val hi = hashKeyHi(k)
                    var slot = pcgHash(lo xor pcgHash(hi)) and mask
                    while (words[slot * SECTION_HASH_WORDS] != 0) slot = (slot + 1) and mask
                    val d = slot * SECTION_HASH_WORDS
                    words[d] = lo; words[d + 1] = hi; words[d + 2] = p.toInt(); words[d + 3] = (p ushr 32).toInt()
                }
                sectionHashSize = neededTbl; sectionHashMask = mask
                writes.add(Region.SECTION_HASH, 0, words)
            } else {
                val mask = sectionHashMask
                val words = sectionHashWords
                val touched = dirtyHashSlots.also { it.clear() }
                val it = dirtyHaloKeys.iterator()
                while (it.hasNext()) {
                    val k = it.nextLong()
                    val lo = hashKeyLo(k)
                    val hi = hashKeyHi(k)
                    var slot = pcgHash(lo xor pcgHash(hi)) and mask
                    if (halo.containsKey(k)) {
                        val p = halo.get(k)
                        while (words[slot * SECTION_HASH_WORDS] != 0 &&
                            (words[slot * SECTION_HASH_WORDS] != lo || words[slot * SECTION_HASH_WORDS + 1] != hi)
                        ) slot = (slot + 1) and mask
                        val d = slot * SECTION_HASH_WORDS
                        words[d] = lo; words[d + 1] = hi; words[d + 2] = p.toInt(); words[d + 3] = (p ushr 32).toInt()
                        touched.add(slot)
                    } else {
                        while (words[slot * SECTION_HASH_WORDS] != 0 &&
                            (words[slot * SECTION_HASH_WORDS] != lo || words[slot * SECTION_HASH_WORDS + 1] != hi)
                        ) slot = (slot + 1) and mask
                        if (words[slot * SECTION_HASH_WORDS] != 0) {
                            var hole = slot
                            var cur = (hole + 1) and mask
                            while (words[cur * SECTION_HASH_WORDS] != 0) {
                                val cd = cur * SECTION_HASH_WORDS
                                val home = pcgHash(words[cd] xor pcgHash(words[cd + 1])) and mask
                                if (((hole - home) and mask) < ((cur - home) and mask)) {
                                    val hd = hole * SECTION_HASH_WORDS
                                    words[hd] = words[cd]; words[hd + 1] = words[cd + 1]
                                    words[hd + 2] = words[cd + 2]; words[hd + 3] = words[cd + 3]
                                    touched.add(hole)
                                    hole = cur
                                }
                                cur = (cur + 1) and mask
                            }
                            val hd = hole * SECTION_HASH_WORDS
                            words[hd] = 0; words[hd + 1] = 0; words[hd + 2] = 0; words[hd + 3] = 0
                            touched.add(hole)
                        }
                    }
                }
                val sit = touched.iterator()
                while (sit.hasNext()) {
                    val slot = sit.nextInt()
                    val d = slot * SECTION_HASH_WORDS
                    val dst = writes.alloc(Region.SECTION_HASH, slot, SECTION_HASH_WORDS)
                    val wb = writes.words
                    wb[dst] = words[d]; wb[dst + 1] = words[d + 1]; wb[dst + 2] = words[d + 2]; wb[dst + 3] = words[d + 3]
                }
            }
            dirtyHaloKeys.clear()
        }
    }

    private fun hashKeyLo(k: Long): Int =
        ((SectionPos.x(k) and 0x3FFFFF) shl 10) or ((SectionPos.y(k) and 0x1FF) shl 1) or 1

    private fun hashKeyHi(k: Long): Int =
        ((SectionPos.z(k) and 0x3FFFFF) shl 3) or ((SectionPos.y(k) ushr 9) and 0x7)

    private fun pcgHash(seed: Int): Int {
        val st = seed.toUInt() * 747796405u + 2891336453u
        val w = ((st shr ((st shr 28).toInt() + 4)) xor st) * 277803737u
        return ((w shr 22) xor w).toInt()
    }

    private fun grow(cmd: VkCommandBuffer, needed: IntArray): DeviceBuffer {
        val prev = buffer
        if (prev != null && needed.indices.all { needed[it] <= capacity[it] }) return prev
        val nextCap = IntArray(needed.size) { i ->
            maxOf(
                needed[i],
                INITIAL_CAPS[i],
            ).let { if (it <= capacity[i]) capacity[i] else VulkanMemory.nextPowerOfTwo(it.toLong()).toInt() }
        }
        var end = HEADER_WORDS.toLong()
        val nextOff = IntArray(needed.size)
        for (r in Region.entries) {
            end = (end + 3) / 4 * 4; nextOff[r.ordinal] = Math.toIntExact(end); end += nextCap[r.ordinal].toLong() * r.words
        }
        val bytes = end * 4L
        require(bytes <= context.maxStorageBufferRange) { "NEE storage $bytes exceeds ${context.maxStorageBufferRange}" }
        val target = DeviceBuffer.createDeviceLocal(
            context.vkDevice,
            bytes,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            false,
        )
        VK10.vkCmdFillBuffer(cmd, target.handle(), 0L, bytes, 0)
        cmd.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        if (prev != null) {
            val persist = Region.entries.filter { it.persistent && capacity[it.ordinal] > 0 }
            if (persist.isNotEmpty()) {
                cmd.memoryBarrier(
                    context.shaderStages,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_SHADER_WRITE_BIT,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT,
                )
                VkBufferCopy.calloc(persist.size).use { copies ->
                    persist.forEachIndexed { idx, r ->
                        val i = r.ordinal; copies[idx].srcOffset(offsets[i] * 4L).dstOffset(nextOff[i] * 4L)
                        .size(capacity[i].toLong() * r.words * 4L)
                    }
                    VK10.vkCmdCopyBuffer(cmd, prev.handle(), target.handle(), copies)
                }
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
            }
            retired += prev
        }
        buffer = target; offsets = nextOff; capacity = nextCap
        return target
    }

    private fun upload(cmd: VkCommandBuffer, target: DeviceBuffer, header: IntArray, writes: WriteBuffer) {
        val totalWords = header.size.toLong() + writes.wordCount.toLong()
        val bytes = Math.toIntExact(totalWords * 4L)
        val data = scratch?.takeIf { it.capacity() >= bytes } ?: ByteBuffer.allocateDirect(
            VulkanMemory.nextPowerOfTwo(bytes.toLong()).toInt(),
        ).order(ByteOrder.nativeOrder()).also { scratch = it }
        data.clear().limit(bytes)
        val ints = data.asIntBuffer().put(header)
        ints.put(writes.words, 0, writes.wordCount)
        val up = context.uploadTransient(data, 4L, GpuBuffer.USAGE_COPY_SRC)
        cmd.transferBetweenShaders(context.shaderStages) {
            MemoryStack.stackPush().use { stack ->
                val batchCap = minOf(writes.count + 1, COPY_BATCH)
                val copies = VkBufferCopy.calloc(batchCap, stack)
                var count = 0
                fun flush() {
                    if (count == 0) return
                    copies.limit(count)
                    VK10.vkCmdCopyBuffer(cmd, up.buffer, target.handle(), copies)
                    copies.limit(batchCap)
                    count = 0
                }
                var src = up.offset
                copies[count++].srcOffset(src).dstOffset(0L).size(header.size * 4L)
                src += header.size * 4L
                val regionWords = REGION_WORDS
                for (i in 0..<writes.count) {
                    val reg = writes.regions[i]
                    val sz = writes.lengths[i] * 4L
                    val dst = (offsets[reg] + writes.indices[i] * regionWords[reg]) * 4L
                    if (count > 0 && copies[count - 1].dstOffset() + copies[count - 1].size() == dst) {
                        copies[count - 1].size(copies[count - 1].size() + sz)
                    } else {
                        if (count == batchCap) flush()
                        copies[count++].srcOffset(src).dstOffset(dst).size(sz)
                    }
                    src += sz
                }
                flush()
            }
        }
    }

    override fun close() {
        buffer?.close(); retired.forEach(DeviceBuffer::close)
    }

    private companion object {
        const val HEADER_WORDS = 24
        const val COPY_BATCH = 256
        val EMPTY_INTS = IntArray(0)
        val INITIAL_CAPS = intArrayOf(64, 256, 4096, 32, 64, 64, 64, 4, SKY_WORDS, 64, 64, 16, 64, 64, 16, 256)
        val REGION_WORDS = IntArray(Region.entries.size) { Region.entries[it].words }
        val ZERO_SECTION = IntArray(SECTION_WORDS)
    }
}
