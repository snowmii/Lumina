package me.snowmii.lumina.engine.accel.features

import com.mojang.blaze3d.vertex.PoseStack
import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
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
        AccelResources(gpu.context).use { resources ->
            FeaturePoser(resources).use { poser ->
                visible(triangles.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES).use { positions ->
                    visible(triangles.toLong() * TriangleRecord.BYTES).use { records ->
                        val command = gpu.context.allocateRecordingCommandBuffer()
                        poser.add(posed, positions.deviceAddress(device), records.deviceAddress(device))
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
                        val actual = IntArray(triangles * TriangleRecord.UINTS).also { records.mapped().asIntBuffer().get(it) }
                        for (triangle in 0..<triangles) assertTriangle(expected.quadRecords, actual, triangle)
                    }
                }
            }
        }
    }

    private fun assertTriangle(expected: IntArray, actual: IntArray, triangle: Int) {
        val quad = triangle / 2 * TriangleRecord.UINTS
        val second = triangle % 2 == 1
        val at = triangle * TriangleRecord.UINTS
        for (corner in 0..<TerrainLayout.VERTICES_PER_TRIANGLE) {
            assertEquals(TriangleRecord.packedUv(expected, quad, corner, second), actual[at + corner], "triangle $triangle uv $corner")
        }
        val secondFlag = if (second) TriangleRecord.FLAG_QUAD_SECOND_TRI else 0
        assertEquals(expected[quad + TriangleRecord.FLAGS_WORD] or secondFlag, actual[at + TriangleRecord.FLAGS_WORD], "triangle $triangle flags")
        assertTrue(octahedral(expected[quad + TriangleRecord.NORMAL_WORD]).distance(octahedral(actual[at + TriangleRecord.NORMAL_WORD])) <=
            DIRECTION_TOLERANCE, "triangle $triangle normal")
        assertTrue(octahedral(expected[quad + TriangleRecord.TANGENT_WORD]).distance(octahedral(actual[at + TriangleRecord.TANGENT_WORD])) <=
            DIRECTION_TOLERANCE, "triangle $triangle tangent")
        assertEquals(TriangleRecord.tint(expected, quad), TriangleRecord.tint(actual, at), "triangle $triangle tint")
        assertEquals(TriangleRecord.emission(expected, quad), TriangleRecord.emission(actual, at), "triangle $triangle emission")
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
