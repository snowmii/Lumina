package me.snowmii.lumina.compat.sodium

import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.SectionQuadConsumer
import me.snowmii.lumina.engine.geometry.captureSectionQuads
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.GraphDirection
import net.caffeinemc.mods.sodium.client.world.LevelSlice
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.function.Consumer

object SodiumSectionCapture {
    const val STRIDE = 20
    private const val QUAD_VERTICES = 4
    private const val POSITION_COMPONENTS = 3
    private const val UV_COMPONENTS = 2
    private const val POSITION_WORD_BITS = 10
    private const val POSITION_WORD_MASK = 1023
    private const val POSITION_SCALE = 32f / 1048576f
    private const val POSITION_ORIGIN = 8f
    private const val POSITION_LOW_OFFSET = 4
    private const val COLOR_OFFSET = 8
    private const val UV_OFFSET = 12
    private const val MATERIAL_OFFSET = 18
    private const val THIN_SHEET_MATERIAL_BIT = 0x80
    private const val BYTE_MASK = 255
    private const val COLOR_SCALE = 255f
    private const val UV_WORD_MASK = 65535
    private const val UV_BIAS_BIT = 32768
    private const val UV_MASK = 32767
    private const val UV_SCALE = 32768f
    private const val ALPHA_CUTOFF_MASK = 3
    private const val VISIBILITY_ROW_BITS = 8
    private const val EMISSION_SHIFT = 30
    private const val EMISSION_HIGH_SHIFT = 2

    fun decodeQuad(buffer: ByteBuffer, offset: Int, vertices: FloatArray, uvs: FloatArray, colors: FloatArray) {
        for (vertex in 0 until QUAD_VERTICES) {
            val base = offset + vertex * STRIDE
            val hi = buffer.getInt(base)
            val lo = buffer.getInt(base + POSITION_LOW_OFFSET)
            for (axis in 0 until POSITION_COMPONENTS) {
                val shift = axis * POSITION_WORD_BITS
                val coordinate = (((hi ushr shift) and POSITION_WORD_MASK) shl POSITION_WORD_BITS) or
                    ((lo ushr shift) and POSITION_WORD_MASK)
                vertices[vertex * POSITION_COMPONENTS + axis] = coordinate * POSITION_SCALE - POSITION_ORIGIN
                colors[vertex * POSITION_COMPONENTS + axis] =
                    (buffer.get(base + COLOR_OFFSET + axis).toInt() and BYTE_MASK) / COLOR_SCALE
            }
            for (axis in 0 until UV_COMPONENTS) {
                val packed = buffer.getShort(base + UV_OFFSET + axis * Short.SIZE_BYTES).toInt() and UV_WORD_MASK
                // Undo the one-unit centroid bias before using UVs for RT material lookup.
                val bias = if (packed and UV_BIAS_BIT == 0) 1 else -1
                uvs[vertex * UV_COMPONENTS + axis] = ((packed and UV_MASK) - bias) / UV_SCALE
            }
        }
    }

    @JvmStatic
    fun capture(output: ChunkBuildOutput, slice: LevelSlice, epoch: Long, revision: Long, publish: Consumer<SectionCapture>) {
        val visibility = decodeConnectivity(output.info.visibilityData)
        captureSectionQuads(slice, output.section.position.origin(), epoch, revision, visibility, publish::accept) { consumer ->
            for ((pass, mesh) in output.meshes) {
                walkMesh(mesh, pass.isTranslucent, consumer)
            }
        }
    }

    internal fun decodeConnectivity(encodedVisibility: LongArray): Long {
        val encoded = encodedVisibility.fold(0L) { merged, bits -> merged or bits }
        var visibility = 0L
        for (from in 0 until GraphDirection.COUNT) for (to in 0 until GraphDirection.COUNT) {
            if (encoded and (1L shl (from * VISIBILITY_ROW_BITS + to)) != 0L) {
                val bit = GraphDirection.toEnum(from).ordinal * GraphDirection.COUNT + GraphDirection.toEnum(to).ordinal
                visibility = visibility or (1L shl bit)
            }
        }
        return visibility
    }

    internal fun decodeEmission(buffer: ByteBuffer, offset: Int): Int {
        var emission = 0
        for (vertex in 0 until QUAD_VERTICES) {
            val base = offset + vertex * STRIDE
            val low = buffer.getInt(base) ushr EMISSION_SHIFT
            val high = buffer.getInt(base + POSITION_LOW_OFFSET) ushr EMISSION_SHIFT
            emission = maxOf(emission, low or (high shl EMISSION_HIGH_SHIFT))
        }
        return emission
    }

    private fun walkMesh(mesh: BuiltSectionMeshParts, translucent: Boolean, consumer: SectionQuadConsumer) {
        val vertices = FloatArray(QUAD_VERTICES * POSITION_COMPONENTS)
        val uvs = FloatArray(QUAD_VERTICES * UV_COMPONENTS)
        val colors = FloatArray(QUAD_VERTICES * POSITION_COMPONENTS)
        val buffer = mesh.vertexData.directBuffer.order(ByteOrder.nativeOrder())
        val quadBytes = STRIDE * QUAD_VERTICES
        require(buffer.remaining() % quadBytes == 0) { "Unsupported Sodium terrain vertex format" }
        for (offset in buffer.position() until buffer.limit() step quadBytes) {
            decodeQuad(buffer, offset, vertices, uvs, colors)
            val material = buffer.get(offset + MATERIAL_OFFSET).toInt() and BYTE_MASK
            val layer = when {
                translucent -> ChunkSectionLayer.TRANSLUCENT
                (material ushr 1) and ALPHA_CUTOFF_MASK != 0 -> ChunkSectionLayer.CUTOUT
                else -> ChunkSectionLayer.SOLID
            }
            if (consumer.accept(layer, vertices, uvs, colors, decodeEmission(buffer, offset))) {
                for (vertex in 0 until QUAD_VERTICES) {
                    val at = offset + vertex * STRIDE + MATERIAL_OFFSET
                    buffer.put(at, (buffer.get(at).toInt() or THIN_SHEET_MATERIAL_BIT).toByte())
                }
            }
        }
    }
}
