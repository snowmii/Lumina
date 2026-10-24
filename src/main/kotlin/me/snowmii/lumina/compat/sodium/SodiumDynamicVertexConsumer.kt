package me.snowmii.lumina.compat.sodium

import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.vertex.VertexFormat
import me.snowmii.lumina.engine.geometry.DynamicVertexConsumer
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.PositionAttribute
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.TextureAttribute
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter
import net.caffeinemc.mods.sodium.client.render.vertex.VertexFormatOffsetCache
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil

/**
 * Sodium-compatible DynamicVertexConsumer implementing VertexBufferWriter.
 * Enables Sodium's SIMD fast-path for model and feature rendering while intercepting
 * primitive vertices for Lumina ray-tracing geometry capture.
 */
internal class SodiumDynamicVertexConsumer(
    delegate: VertexConsumer,
    primitiveSize: Int,
    captureOnly: Boolean = false,
    emit: (FloatArray, FloatArray, FloatArray, FloatArray, IntArray) -> Unit,
) : DynamicVertexConsumer(delegate, primitiveSize, captureOnly, emit), VertexBufferWriter {

    override fun canUseIntrinsics(): Boolean {
        // A capture-only consumer has no downstream writer; push() only reads the vertices.
        val writer = VertexBufferWriter.tryOf(sink ?: return true)
        return writer != null && writer.canUseIntrinsics()
    }

    override fun push(stack: MemoryStack, ptr: Long, count: Int, format: VertexFormat) {
        // 1. Forward directly to downstream writer
        sink?.let { VertexBufferWriter.of(it).push(stack, ptr, count, format) }

        // 2. Intercept geometry for Lumina RT capture
        val stride = format.vertexSize.toLong()
        val offsets = VertexFormatOffsetCache.getInstance().getCachedOffsets(format)
        val posOffset = offsets[VertexFormatOffsetCache.POSITION]
        val colorOffset = offsets[VertexFormatOffsetCache.COLOR]
        val uvOffset = offsets[VertexFormatOffsetCache.UV]
        val lightOffset = offsets[VertexFormatOffsetCache.LIGHT]

        var currentPtr = ptr
        for (i in 0 until count) {
            flushPrimitive()
            vertex++

            if (posOffset >= 0) {
                val p = currentPtr + posOffset
                positions[vertex * 3] = PositionAttribute.getX(p)
                positions[vertex * 3 + 1] = PositionAttribute.getY(p)
                positions[vertex * 3 + 2] = PositionAttribute.getZ(p)
            } else {
                positions[vertex * 3] = 0f
                positions[vertex * 3 + 1] = 0f
                positions[vertex * 3 + 2] = 0f
            }

            if (uvOffset >= 0) {
                val uAddress = currentPtr + uvOffset
                uvs[vertex * 2] = TextureAttribute.getU(uAddress)
                uvs[vertex * 2 + 1] = TextureAttribute.getV(uAddress)
            } else {
                uvs[vertex * 2] = 0f
                uvs[vertex * 2 + 1] = 0f
            }

            if (colorOffset >= 0) {
                val colorAddress = currentPtr + colorOffset
                val r = MemoryUtil.memGetByte(colorAddress).toInt() and 0xFF
                val g = MemoryUtil.memGetByte(colorAddress + 1).toInt() and 0xFF
                val b = MemoryUtil.memGetByte(colorAddress + 2).toInt() and 0xFF
                val a = MemoryUtil.memGetByte(colorAddress + 3).toInt() and 0xFF
                colors[vertex * 3] = r / 255f
                colors[vertex * 3 + 1] = g / 255f
                colors[vertex * 3 + 2] = b / 255f
                alpha[vertex] = a / 255f
            } else {
                colors[vertex * 3] = 1f
                colors[vertex * 3 + 1] = 1f
                colors[vertex * 3 + 2] = 1f
                alpha[vertex] = 1f
            }

            if (lightOffset >= 0) {
                lights[vertex] = MemoryUtil.memGetInt(currentPtr + lightOffset)
            } else {
                lights[vertex] = 0
            }

            currentPtr += stride
        }
        flushPrimitive()
    }
}

internal object SodiumVertexConsumerFactory {
    @JvmStatic
    fun create(
        delegate: VertexConsumer,
        primitiveSize: Int,
        captureOnly: Boolean = false,
        emit: (FloatArray, FloatArray, FloatArray, FloatArray, IntArray) -> Unit,
    ): DynamicVertexConsumer {
        return SodiumDynamicVertexConsumer(delegate, primitiveSize, captureOnly, emit)
    }
}
