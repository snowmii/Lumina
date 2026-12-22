package me.snowmii.lumina.scene.features

import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.UploadArenas
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.vulkan.VK10
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeaturePoserVulkanTest {
    @Test
    fun posesShapeAndParticleWithOneRecordPerQuad() = withTestGpu { gpu ->
        val ctx = gpu.context
        FeatureShapes.clear()
        val verts = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f)
        val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val shape = FeatureShapes.register(verts, uvs, 1)
        val stream = FeatureStream()
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f)
        stream.addPlacement(identity, shape, TriangleRecord.LAYER_SOLID, 0xFFFFFFFF.toInt(), TriangleRecord.packEmission(2f))
        val posBytes = shape.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
        val recBytes = shape.faceCount.toLong() * TriangleRecord.BYTES
        val posDst = DeviceBuffer.createDeviceLocal(ctx.vkDevice, posBytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true)
        val recDst = DeviceBuffer.createDeviceLocal(ctx.vkDevice, recBytes, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true)
        val posRead = DeviceBuffer.createHostVisible(ctx.vkDevice, posBytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
        val recRead = DeviceBuffer.createHostVisible(ctx.vkDevice, recBytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
        val arenas = UploadArenas(ctx.vkDevice)
        val poser = FeaturePoser(ctx)
        try {
            val cmd = ctx.allocateRecordingCommandBuffer()
            poser.queue(stream, posDst.deviceAddress(ctx.vkDevice), recDst.deviceAddress(ctx.vkDevice), arenas, cmd)
            poser.flush(cmd, arenas)
            cmd.copyBuffer(posDst.handle(), posRead.handle(), posBytes)
            cmd.copyBuffer(recDst.handle(), recRead.handle(), recBytes)
            val tok = ctx.enqueueOnEngineEncoder(cmd)
            ctx.waitForDeviceIdle()
            ctx.completeAfterDeviceIdle()
            arenas.seal(tok); arenas.reclaim(tok)
            val p = posRead.mapped().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            assertEquals(0f, p.get(0), 1e-5f)
            assertEquals(1f, p.get(3), 1e-5f)
            assertEquals(1f, p.get(7), 1e-5f)
            val r = recRead.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            val recs = IntArray(TriangleRecord.INTS) { r.get(it) }
            assertEquals(TriangleRecord.LAYER_SOLID, TriangleRecord.flags(recs, 0) and TriangleRecord.LAYER_MASK)
            assertTrue(TriangleRecord.emission(recs, 0) >= 1.9f)
        } finally {
            poser.close(); arenas.close(); posRead.close(); recRead.close(); posDst.close(); recDst.close()
        }
    }
}
