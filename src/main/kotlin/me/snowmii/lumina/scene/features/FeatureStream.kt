package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.MeshBucketBuilder
import org.joml.Matrix4fc

/** Shapes for the GPU to pose, [WORDS] each: a row-major 3x4 matrix, then flags and tint. */
internal class Placements {
    var words = IntArray(0); private set
    val shapes = ArrayList<FeatureShape>()
    val emissive = IntArrayList()
    var faces = 0; private set

    fun clear() {
        shapes.clear(); emissive.clear(); faces = 0
    }

    fun contentEquals(other: Placements): Boolean {
        val count = shapes.size
        if (count != other.shapes.size || faces != other.faces) return false
        for (i in 0..<count) if (shapes[i] !== other.shapes[i]) return false
        return java.util.Arrays.equals(words, 0, count * WORDS, other.words, 0, count * WORDS)
    }

    fun add(shape: FeatureShape, m: Matrix4fc, flags: Int, tint: Int, emissionWord: Int = 0, liftBits: Int = 0) {
        val idx = shapes.size
        val base = idx * WORDS
        if (words.size < base + WORDS) words = words.copyOf(maxOf(base + WORDS, words.size * 2))
        row(base, m.m00(), m.m10(), m.m20(), m.m30())
        row(base + 4, m.m01(), m.m11(), m.m21(), m.m31())
        row(base + 8, m.m02(), m.m12(), m.m22(), m.m32())
        words[base + 12] = flags; words[base + 13] = tint; words[base + 14] = emissionWord; words[base + 15] = liftBits
        if ((emissionWord and 0xFFFF) in 1..<0x7C00) emissive.add(idx)
        shapes += shape
        faces += shape.faceCount
    }

    fun setEmitterOrdinal(placementIndex: Int, ordinal: Int) {
        val at = placementIndex * WORDS + 14
        words[at] = (words[at] and 0xFFFF) or ((ordinal and 0xFFFF) shl 16)
    }

    fun copyFrom(other: Placements) {
        val count = other.shapes.size
        val needed = count * WORDS
        if (words.size < needed) words = IntArray(maxOf(needed, words.size * 2))
        if (needed > 0) System.arraycopy(other.words, 0, words, 0, needed)
        shapes.clear()
        if (count > 0) shapes.addAll(other.shapes)
        emissive.clear()
        if (!other.emissive.isEmpty) emissive.addAll(other.emissive)
        faces = other.faces
    }

    fun appendFrom(other: Placements, ownerOrdinalOverride: Int) {
        val count = other.shapes.size
        if (count == 0) return
        val baseIdx = shapes.size
        val base = baseIdx * WORDS
        val add = count * WORDS
        if (words.size < base + add) words = words.copyOf(maxOf(base + add, words.size * 2))
        System.arraycopy(other.words, 0, words, base, add)
        if (!other.emissive.isEmpty) {
            val shifted = (ownerOrdinalOverride and 0xFFFF) shl 16
            for (i in 0..<other.emissive.size) {
                val idx = baseIdx + other.emissive.getInt(i)
                val emIdx = idx * WORDS + 14
                val w = words[emIdx]
                if ((w ushr 16) != 0) words[emIdx] = (w and 0xFFFF) or shifted
                emissive.add(idx)
            }
        }
        shapes.addAll(other.shapes)
        faces += other.faces
    }

    private fun row(at: Int, x: Float, y: Float, z: Float, w: Float) {
        words[at] = x.toRawBits(); words[at + 1] = y.toRawBits(); words[at + 2] = z.toRawBits(); words[at + 3] = w.toRawBits()
    }

    companion object {
        const val WORDS = 16
    }
}

/** What one capture produced: finished triangles, shapes to pose and particles to expand. */
internal class FeatureStream(val posesOnGpu: Boolean) {
    val builder = MeshBucketBuilder()
    /** Pushed and falling blocks, in the format of chunk meshes. */
    val blocks = MeshBucketBuilder()
    private var ownerKinds = ByteArray(16)
    private var ownerIds = LongArray(16)
    private var ownerCache = arrayOfNulls<LightOwner>(16)
    private var ownerCount = 0
    val opaque = Placements()
    val nonOpaque = Placements()
    var particleWords = IntArray(0); private set
    var particleCount = 0; private set

    fun clear() {
        builder.clear(); blocks.clear(); opaque.clear(); nonOpaque.clear(); particleCount = 0
        ownerCache.fill(null, 0, ownerCount)
        ownerCount = 0
    }

    fun appendFrom(other: FeatureStream, kind: LightOwner.Kind, ownerId: Long) {
        startOwner(kind, ownerId)
        val ord = ownerCount
        opaque.appendFrom(other.opaque, ord)
        nonOpaque.appendFrom(other.nonOpaque, ord)
        if (!other.builder.isEmpty) builder.appendFrom(other.builder, ord)
        if (!other.blocks.isEmpty) blocks.appendFrom(other.blocks, ord)
    }

    /** Whose light the glowing triangles added from here on are. */
    fun startOwner(kind: LightOwner.Kind, id: Long) {
        val idx = ownerCount++
        if (ownerKinds.size < ownerCount) {
            val next = maxOf(ownerCount, ownerKinds.size * 2)
            ownerKinds = ownerKinds.copyOf(next)
            ownerIds = ownerIds.copyOf(next)
            ownerCache = ownerCache.copyOf(next)
        }
        ownerKinds[idx] = kind.ordinal.toByte()
        ownerIds[idx] = id
        builder.ownerOrdinal = ownerCount; blocks.ownerOrdinal = ownerCount
    }

    fun ownerAt(ordinal: Int): LightOwner {
        val idx = ordinal - 1
        return ownerCache[idx] ?: LightOwner(OWNER_KINDS[ownerKinds[idx].toInt()], ownerIds[idx]).also { ownerCache[idx] = it }
    }

    /** Whether what glows from here on is the owner's light, or only looks bright. */
    fun givesLight(gives: Boolean) {
        builder.ownerOrdinal = if (gives) ownerCount else 0
    }

    fun addParticle(
        px: Float, py: Float, pz: Float, scale: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
        u0: Float, u1: Float, v0: Float, v1: Float,
        material: Int, tint: Int, emission: Int,
    ) {
        val base = particleCount++ * PARTICLE_WORDS
        if (particleWords.size < base + PARTICLE_WORDS) particleWords = particleWords.copyOf(maxOf(base + PARTICLE_WORDS, particleWords.size * 2))
        val w = particleWords
        w[base] = px.toRawBits(); w[base + 1] = py.toRawBits(); w[base + 2] = pz.toRawBits(); w[base + 3] = scale.toRawBits()
        w[base + 4] = qx.toRawBits(); w[base + 5] = qy.toRawBits(); w[base + 6] = qz.toRawBits(); w[base + 7] = qw.toRawBits()
        w[base + 8] = u0.toRawBits(); w[base + 9] = u1.toRawBits(); w[base + 10] = v0.toRawBits(); w[base + 11] = v1.toRawBits()
        w[base + 12] = material; w[base + 13] = tint; w[base + 14] = emission; w[base + 15] = 0
    }

    fun particlesEqual(other: FeatureStream): Boolean =
        particleCount == other.particleCount &&
            java.util.Arrays.equals(particleWords, 0, particleCount * PARTICLE_WORDS, other.particleWords, 0, particleCount * PARTICLE_WORDS)

    companion object {
        const val PARTICLE_WORDS = 16
        private val OWNER_KINDS = LightOwner.Kind.entries.toTypedArray()
    }
}
