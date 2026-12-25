package me.snowmii.lumina.scene.features

import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.UploadArenas
import me.snowmii.lumina.vk.withTestGpu
import org.joml.Matrix4f
import org.lwjgl.vulkan.VK10
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

class FeaturePoserVulkanTest {
    private val corners = listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f)

    /** More faces than one workgroup handles, each at its own height. */
    private val shape = checkNotNull(FeatureShape.of(FACES) { face, corner, put ->
        val (x, y) = corners[corner]
        put(x, y, face.toFloat(), x, y)
    })

    @Test
    fun placedShapesAndParticlesMatchTheirInputs() = withTestGpu { gpu ->
        val ctx = gpu.context
        val stream = FeatureStream(posesOnGpu = true)
        stream.opaque.add(shape, Matrix4f(), TriangleRecord.LAYER_SOLID, RED, TriangleRecord.packEmission(4f) or (7 shl 16))
        stream.opaque.add(shape, Matrix4f().translation(10f, 0f, 0f), TriangleRecord.LAYER_SOLID, BLUE)
        for ((x, tint) in listOf(20f to RED, 30f to BLUE)) stream.addParticle(
            x, 0f, 0f, 0.5f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 1f, TriangleRecord.LAYER_CUTOUT, tint, TriangleRecord.packEmission(x),
        )
        val quads = 2 * FACES + 2
        val posBytes = quads * 2 * TerrainLayout.TRIANGLE_VERTEX_BYTES
        val recBytes = quads.toLong() * TriangleRecord.BYTES
        val usage = VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT
        val positions = DeviceBuffer.createDeviceLocal(ctx.vkDevice, posBytes, usage, true)
        val records = DeviceBuffer.createDeviceLocal(ctx.vkDevice, recBytes, usage, true)
        val posRead = DeviceBuffer.createHostVisible(ctx.vkDevice, posBytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
        val recRead = DeviceBuffer.createHostVisible(ctx.vkDevice, recBytes, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
        val arenas = UploadArenas(ctx.vkDevice)
        val poser = FeaturePoser(ctx)
        try {
            val cmd = ctx.allocateRecordingCommandBuffer()
            val posAddress = positions.deviceAddress(ctx.vkDevice)
            val recAddress = records.deviceAddress(ctx.vkDevice)
            poser.queue(cmd, arenas, stream.opaque, posAddress, recAddress)
            poser.queueParticles(
                cmd, arenas, stream, posAddress + 4L * FACES * TerrainLayout.TRIANGLE_VERTEX_BYTES, recAddress + 2L * FACES * TriangleRecord.BYTES,
            )
            poser.flush(cmd, arenas)
            cmd.copyBuffer(positions.handle(), posRead.handle(), posBytes)
            cmd.copyBuffer(records.handle(), recRead.handle(), recBytes)
            val token = ctx.enqueueOnEngineEncoder(cmd)
            ctx.waitForDeviceIdle()
            ctx.completeAfterDeviceIdle()
            arenas.seal(token); arenas.reclaim(token)

            val p = posRead.mapped().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val r = recRead.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            val recs = IntArray(quads * TriangleRecord.INTS) { r.get(it) }
            fun tint(quad: Int) = TriangleRecord.tint(recs, quad * TriangleRecord.INTS)
            fun emission(quad: Int) = TriangleRecord.emission(recs, quad * TriangleRecord.INTS)
            for (face in 0..<FACES) {
                assertEquals(0f, p.get(face * 18), 1e-5f)
                assertEquals(10f, p.get((FACES + face) * 18), 1e-5f)
                assertEquals(face.toFloat(), p.get(face * 18 + 2), 1e-5f)
                assertEquals(RED, tint(face)); assertEquals(BLUE, tint(FACES + face))
            }
            assertEquals(4f, emission(0), 0.1f)
            assertEquals(7, TriangleRecord.emitterOrdinal(recs, 0))
            assertEquals(0f, emission(FACES))
            assertEquals(0, TriangleRecord.emitterOrdinal(recs, FACES * TriangleRecord.INTS))
            for ((i, x) in listOf(20f, 30f).withIndex()) {
                val quad = 2 * FACES + i
                val centre = (p.get(quad * 18) + p.get(quad * 18 + 6)) / 2f
                assertEquals(x, centre, 1e-4f)
                assertEquals(if (i == 0) RED else BLUE, tint(quad))
                assertEquals(x, emission(quad), 0.1f)
            }
        } finally {
            poser.close(); arenas.close(); posRead.close(); recRead.close(); positions.close(); records.close()
        }
    }

    private companion object {
        const val FACES = 40
        const val RED = 0xFF0000FF.toInt()
        const val BLUE = 0xFFFF0000.toInt()
    }
}
