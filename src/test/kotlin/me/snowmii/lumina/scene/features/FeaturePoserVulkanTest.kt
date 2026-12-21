package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.vertex.PoseStack
import me.snowmii.lumina.scene.AccelResources
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.commands.AsyncComputeQueue
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.core.Direction
import org.joml.Matrix4f
import org.joml.Vector3f
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10 as VK
import org.lwjgl.vulkan.VK12
import java.util.EnumSet
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeaturePoserVulkanTest {
    @Test
    fun posedCubeMatchesTheCapturedCube() = withTestGpu { gpu ->
        val cube = ModelPart.Cube(0, 0, -1f, 0f, -2f, 4f, 6f, 8f, 0f, 0f, 0f, true, 64f, 64f, EnumSet.allOf(Direction::class.java))
        val transform = Matrix4f().translation(2f, 4f, 6f).rotateY(0.4f).scale(-2f, 0.75f, 1.4f)
        val material = FeatureMaterial(4, cutout = true)
        val color = 0x8FA0B0C0.toInt()
        val sink = DirectFeatureSink()
        fun capture(draw: () -> Unit): DirectMaterialBucket {
            val owner = DirectFeatureStream().also { sink.beginOwner(it) }
            sink.select(material)
            draw()
            sink.flush()
            return listOf(owner.opaque, owner.nonOpaque).single { !it.isEmpty }
        }
        val expected = capture {
            val pose = PoseStack().last().also { it.pose().set(transform) }
            cube.compile(pose, sink, 0, 0, color)
        }
        val posed = capture { assertTrue(sink.placeCube(cube, transform, 0, color, null)) }
        assertEquals(0, expected.tailCount)
        assertEquals(expected.triangleCount, posed.triangleCount)

        val device = gpu.context.vkDevice
        fun visible(bytes: Long) = DeviceBuffer.createHostVisible(device, bytes, VK.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, deviceAddress = true)
        val triangles = posed.triangleCount
        val recordCount = posed.recordCount
        assertEquals(expected.quadCount, recordCount)
        assertEquals(recordCount, posed.totalQuadCount)
        assertEquals(recordCount, posed.posedFaces)
        AccelResources(gpu.context).use { resources ->
            FeaturePoser(resources).use { poser ->
                visible(triangles.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES).use { positions ->
                    visible(recordCount.toLong() * TriangleRecord.BYTES).use { records ->
                        val command = gpu.context.allocateRecordingCommandBuffer()
                        poser.add(posed, positions.deviceAddress(device), records.deviceAddress(device), command, resources.arenas)
                        poser.record(command, resources.arenas)
                        command.memoryBarrier(
                            VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK.VK_PIPELINE_STAGE_HOST_BIT,
                            VK.VK_ACCESS_SHADER_WRITE_BIT, VK.VK_ACCESS_HOST_READ_BIT,
                        )
                        val token = gpu.context.enqueueOnEngineEncoder(command)
                        resources.seal(token)
                        poser.retirePending { action -> gpu.context.retire(token, action) }
                        gpu.context.waitForDeviceIdle()

                        val actualPositions = positions.mapped().asFloatBuffer()
                        for (i in 0..<expected.quadCount * DirectMaterialBucket.FLOATS_PER_QUAD) {
                            assertTrue(abs(actualPositions[i] - expected.quadVertices[i]) <= POSITION_TOLERANCE,
                                "position word $i: ${actualPositions[i]} vs ${expected.quadVertices[i]}")
                        }
                        val actual = IntArray(recordCount * TriangleRecord.UINTS).also { records.mapped().asIntBuffer().get(it) }
                        for (quad in 0..<recordCount) assertSharedQuad(expected.quadRecords, actual, quad)
                    }
                }
            }
        }
    }

    @Test
    fun particleQuadSharesOneRecordAndSkipsNormalEncoding() = withTestGpu { gpu ->
        val materialBits = TriangleRecord.featureMaterialBits(
            7, TerrainLayout.PARTICLE_FLAG or TerrainLayout.VERTEX_ALPHA_FLAG,
        )
        val tint = 0xCC224466.toInt()
        val emission = TriangleRecord.packEmission(0.5f)
        val bucket = DirectMaterialBucket().apply {
            appendParticle(
                1f, 2f, 3f, 0.5f,
                0f, 0f, 0f, 1f,
                0.25f, 0.75f, 0.125f, 0.625f,
                materialBits, tint, emission,
            )
        }
        assertEquals(1, bucket.totalQuadCount)
        assertEquals(1, bucket.recordCount)
        assertEquals(2, bucket.triangleCount)

        val device = gpu.context.vkDevice
        fun visible(bytes: Long) = DeviceBuffer.createHostVisible(device, bytes, VK.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, deviceAddress = true)
        AccelResources(gpu.context).use { resources ->
            FeaturePoser(resources).use { poser ->
                visible(bucket.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES).use { positions ->
                    visible(bucket.recordCount.toLong() * TriangleRecord.BYTES).use { records ->
                        val command = gpu.context.allocateRecordingCommandBuffer()
                        poser.add(bucket, positions.deviceAddress(device), records.deviceAddress(device), command, resources.arenas)
                        poser.record(command, resources.arenas)
                        command.memoryBarrier(
                            VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK.VK_PIPELINE_STAGE_HOST_BIT,
                            VK.VK_ACCESS_SHADER_WRITE_BIT, VK.VK_ACCESS_HOST_READ_BIT,
                        )
                        val token = gpu.context.enqueueOnEngineEncoder(command)
                        resources.seal(token)
                        poser.retirePending { action -> gpu.context.retire(token, action) }
                        gpu.context.waitForDeviceIdle()

                        val rec = IntArray(TriangleRecord.UINTS).also { records.mapped().asIntBuffer().get(it) }
                        assertEquals(TriangleRecord.packUv(0.75f, 0.625f), rec[0])
                        assertEquals(TriangleRecord.packUv(0.75f, 0.125f), rec[1])
                        assertEquals(TriangleRecord.packUv(0.25f, 0.125f), rec[2])
                        assertEquals(TriangleRecord.packUv(0.25f, 0.625f), rec[0] xor rec[1] xor rec[2])
                        assertEquals(TriangleRecord.LAYER_CUTOUT or materialBits, rec[TriangleRecord.FLAGS_WORD])
                        assertEquals(0, rec[TriangleRecord.NORMAL_WORD])
                        assertEquals(0, rec[TriangleRecord.TANGENT_WORD])
                        assertEquals(tint, rec[TriangleRecord.TINT_WORD])
                        assertEquals(emission, rec[TriangleRecord.EMISSION_WORD])
                    }
                }
            }
        }
    }

    private fun assertSharedQuad(expected: IntArray, actual: IntArray, quadIndex: Int) {
        val at = quadIndex * TriangleRecord.UINTS
        for (corner in 0..<TerrainLayout.VERTICES_PER_TRIANGLE) {
            assertEquals(TriangleRecord.packedUv(expected, at, corner, false), actual[at + corner], "quad $quadIndex uv $corner")
            assertEquals(
                TriangleRecord.packedUv(expected, at, corner, true),
                TriangleRecord.packedUv(actual, at, corner, true),
                "quad $quadIndex shared second-tri uv $corner",
            )
        }
        assertEquals(expected[at + TriangleRecord.FLAGS_WORD], actual[at + TriangleRecord.FLAGS_WORD], "quad $quadIndex flags")
        assertTrue(octahedral(expected[at + TriangleRecord.NORMAL_WORD]).distance(octahedral(actual[at + TriangleRecord.NORMAL_WORD])) <=
            DIRECTION_TOLERANCE, "quad $quadIndex normal")
        assertTrue(octahedral(expected[at + TriangleRecord.TANGENT_WORD]).distance(octahedral(actual[at + TriangleRecord.TANGENT_WORD])) <=
            DIRECTION_TOLERANCE, "quad $quadIndex tangent")
        assertEquals(TriangleRecord.tint(expected, at), TriangleRecord.tint(actual, at), "quad $quadIndex tint")
        assertEquals(TriangleRecord.emission(expected, at), TriangleRecord.emission(actual, at), "quad $quadIndex emission")
    }

    @Test
    fun asyncComputeQueueSignalsTimelineSemaphoreAndSkipsEmptySubmits() = withTestGpu { gpu ->
        val device = gpu.device
        AsyncComputeQueue(device, gpu.context.graphicsQueueHandle, gpu.context.graphicsQueueFamily).use { queue ->
            assertEquals(null, queue.submitIfNonEmpty { false })
            val token = requireNotNull(queue.submitIfNonEmpty { true })
            var retired = false
            queue.retire(token) { retired = true }
            queue.waitIdle()
            assertTrue(retired)
            assertTrue(queue.completedToken() >= token)
            val signaled = MemoryStack.stackPush().use { stack ->
                val out = stack.mallocLong(1)
                assertEquals(VK.VK_SUCCESS, VK12.vkGetSemaphoreCounterValue(device, queue.semaphore, out))
                out[0]
            }
            assertEquals(token.value, signaled)
        }
    }

    private fun octahedral(word: Int): Vector3f {
        val x = word.toShort() / Short.MAX_VALUE.toFloat()
        val y = (word shr Short.SIZE_BITS).toShort() / Short.MAX_VALUE.toFloat()
        val z = 1f - abs(x) - abs(y)
        val fold = maxOf(-z, 0f)
        return Vector3f(x + if (x >= 0f) -fold else fold, y + if (y >= 0f) -fold else fold, z).normalize()
    }

    private companion object {
        const val POSITION_TOLERANCE = 1e-5f
        /** Two 16-bit octahedral steps, the rounding either side may add. */
        const val DIRECTION_TOLERANCE = 4f / Short.MAX_VALUE
    }
}
