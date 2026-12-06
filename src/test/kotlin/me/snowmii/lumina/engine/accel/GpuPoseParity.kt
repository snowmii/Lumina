package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import com.mojang.blaze3d.vertex.PoseStack
import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.FeatureMaterial
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.geometry.ownerStream
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.util.ARGB
import org.joml.Matrix4f
import org.joml.Vector3f
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10 as VK
import java.util.EnumSet
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun checkGpuPoseParity(context: VulkanContext) {
    val device = context.requireVkDevice()
    val owned = ArrayDeque<AutoCloseable>()
    fun visible(bytes: Long): DeviceBuffer =
        DeviceBuffer.createHostVisible(device, bytes, VK.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, deviceAddress = true)
            .also(owned::addFirst)

    try {
        val stream = GpuPoseStream()
        val cube = ModelPart.Cube(0, 0, 0f, 0f, 0f, 4f, 6f, 8f,
            0f, 0f, 0f, true, 64f, 64f, EnumSet.allOf(Direction::class.java))
        val origin = SectionPos.asLong(2, -1, 3)
        val ownerX = SectionPos.sectionToBlockCoord(SectionPos.x(origin)) + 3
        val ownerY = SectionPos.sectionToBlockCoord(SectionPos.y(origin)) + 2
        val ownerZ = SectionPos.sectionToBlockCoord(SectionPos.z(origin)) + 1
        val material = FeatureMaterial(4, cutout = true, flags = TerrainLayout.VERTEX_ALPHA_FLAG)
        val color = 0x8FA0B0C0.toInt()
        val emission = 0.125f
        val transforms = listOf(
            Matrix4f().translation(1f, 2f, 3f),
            Matrix4f().translation(2f, 4f, 6f).rotateY(0.4f).scale(-2f, 0.75f, 1.4f),
            Matrix4f().translation(-1f, 1f, 2f).scale(0f),
        )
        val geometry = FeatureGeometryGroups()
        val dx = (ownerX - SectionPos.sectionToBlockCoord(SectionPos.x(origin))).toFloat()
        val dy = (ownerY - SectionPos.sectionToBlockCoord(SectionPos.y(origin))).toFloat()
        val dz = (ownerZ - SectionPos.sectionToBlockCoord(SectionPos.z(origin))).toFloat()
        val shape = assertNotNull(GpuPoseStream.shapeForCube(cube, null))
        for (transform in transforms) {
            assertTrue(stream.addShape(shape, transform, material, ARGB.toABGR(color), emission,
                offsetX = dx, offsetY = dy, offsetZ = dz))
            val pose = PoseStack().last()
            pose.pose().set(transform)
            geometry.addStream(DirectFeatureSink().ownerStream(ownerX, ownerY, ownerZ) {
                cube.compile(pose, select(material, emissionLevel = emission), 0, 0, color)
            })
        }
        val expected = assertNotNull(geometry.pack(origin))
        val vertexStride = TerrainLayout.VERTICES_PER_TRIANGLE * TerrainLayout.VERTEX_BYTES
        val positions = visible(expected.vertexBytes + Float.SIZE_BYTES)
        val records = visible(stream.triangleCount.toLong() * TriangleRecord.BYTES + TriangleRecord.BYTES)
        val expander = GpuPoseExpander(context).also(owned::addFirst)
        val plans = listOf(GpuPoseBucketPlan(stream.nonOpaque, Float.SIZE_BYTES.toLong(), TriangleRecord.BYTES.toLong()))
        val command = context.allocateRecordingCommandBuffer()
        val dispatch = expander.stage(
            command = command,
            plans = plans,
            positionsAddress = positions.deviceAddress(device),
            recordsAddress = records.deviceAddress(device),
            uploadTransient = { size, fill ->
                val input = visible(size)
                fill(MemoryUtil.memByteBuffer(input.mappedAddress(), Math.toIntExact(size)))
                input.deviceAddress(device)
            },
            stageToBuffer = { targetHandle, dstOffset, size, fill ->
                val stage = DeviceBuffer.createStaging(device, size).also(owned::addFirst)
                fill(MemoryUtil.memByteBuffer(stage.mappedAddress(), Math.toIntExact(size)).order(java.nio.ByteOrder.LITTLE_ENDIAN))
                org.lwjgl.system.MemoryStack.stackPush().use { stack ->
                    val copy = org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack)
                    copy[0].srcOffset(0L).dstOffset(dstOffset).size(size)
                    VK.vkCmdCopyBuffer(command, stage.handle(), targetHandle, copy)
                }
            },
        )
        command.barrierAfterTransfer()
        expander.record(command, dispatch)
        expander.afterDispatches(command)
        command.memoryBarrier(
            VK.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK.VK_PIPELINE_STAGE_HOST_BIT,
            VK.VK_ACCESS_SHADER_WRITE_BIT, VK.VK_ACCESS_HOST_READ_BIT)
        val token = context.enqueueOnEngineEncoder(command)
        expander.retireSubmitted(token)
        context.waitForDeviceIdle()

        val actualPositions = MemoryUtil.memFloatBuffer(positions.mappedAddress() + Float.SIZE_BYTES,
            Math.toIntExact(expected.vertexBytes / Float.SIZE_BYTES))
        val actualRecords = MemoryUtil.memIntBuffer(records.mappedAddress() + TriangleRecord.BYTES,
            stream.triangleCount * TriangleRecord.UINTS)
        val expectedPositions = FloatArray(actualPositions.capacity())
        val expectedRecords = IntArray(Math.toIntExact(expected.recordBytes / Int.SIZE_BYTES))
        expected.writeVertices(java.nio.FloatBuffer.wrap(expectedPositions))
        expected.writeRecords(java.nio.IntBuffer.wrap(expectedRecords))
        val quadCount = expected.geometries.single().quadCount
        val matched = BooleanArray(stream.triangleCount)
        val floatsPerTriangle = Math.toIntExact(vertexStride / Float.SIZE_BYTES)
        for (actual in matched.indices) {
            val base = actual * TriangleRecord.UINTS
            val match = matched.indices.firstOrNull { candidate ->
                val sharedSecond = candidate < quadCount * 2 && candidate % 2 == 1
                val packetRecord = (if (candidate < quadCount * 2) candidate / 2 else candidate - quadCount) * TriangleRecord.UINTS
                val flags = TriangleRecord.flags(expectedRecords, packetRecord) or
                    if (sharedSecond) TriangleRecord.FLAG_QUAD_SECOND_TRI else 0
                !matched[candidate] && actualRecords[base + TriangleRecord.FLAGS_WORD] == flags &&
                    (0..<TerrainLayout.VERTICES_PER_TRIANGLE).all { corner ->
                        actualRecords[base + corner] == TriangleRecord.packedUv(expectedRecords, packetRecord, corner, sharedSecond)
                    } && (0..<floatsPerTriangle).all { word ->
                        abs(actualPositions[actual * floatsPerTriangle + word] -
                            expectedPositions[candidate * floatsPerTriangle + word]) <= 0.00001f
                    }
            }
            assertNotNull(match, "GPU triangle $actual has no matching vanilla positions, UVs, and flags")
            val record = (if (match < quadCount * 2) match / 2 else match - quadCount) * TriangleRecord.UINTS
            val actualNormal = unpackNormal(actualRecords[base + TriangleRecord.NORMAL_WORD])
            val expectedNormal = unpackNormal(expectedRecords[record + TriangleRecord.NORMAL_WORD])
            val quantizationTolerance = 4f / Short.MAX_VALUE
            val uvStep = 1f / (1 shl (Short.SIZE_BITS - 1))
            val smallestCubeUvSpan = 4f / 64f
            val uvQuantizationTolerance = quantizationTolerance + 2f * uvStep / smallestCubeUvSpan
            assertTrue(actualNormal.distance(expectedNormal) <= quantizationTolerance,
                "GPU triangle $actual normal $actualNormal differs from vanilla $expectedNormal")
            val actualTangent = unpackNormal(actualRecords[base + TriangleRecord.TANGENT_WORD])
            val expectedTangent = unpackNormal(expectedRecords[record + TriangleRecord.TANGENT_WORD])
            assertTrue(actualTangent.distance(expectedTangent) <= uvQuantizationTolerance,
                "GPU triangle $actual tangent $actualTangent differs from vanilla $expectedTangent")
            for (word in TriangleRecord.TANGENT_WORD + 1..<TriangleRecord.UINTS) {
                assertEquals(expectedRecords[record + word], actualRecords[base + word], "GPU triangle $actual material word $word")
            }
            matched[match] = true
        }
    } finally {
        context.waitForDeviceIdle()
        owned.forEach(AutoCloseable::close)
    }
}

private fun unpackNormal(word: Int): Vector3f {
    val x = word.toShort() / Short.MAX_VALUE.toFloat()
    val y = (word shr Short.SIZE_BITS).toShort() / Short.MAX_VALUE.toFloat()
    val z = 1f - abs(x) - abs(y)
    val fold = maxOf(-z, 0f)
    return Vector3f(x + if (x < 0f) fold else -fold, y + if (y < 0f) fold else -fold, z).normalize()
}
