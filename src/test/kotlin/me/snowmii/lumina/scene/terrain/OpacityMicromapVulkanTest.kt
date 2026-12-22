package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.materials.AtlasAlphaMask
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.accel.TriangleBlasBuild
import me.snowmii.lumina.vk.accel.TriangleRange
import me.snowmii.lumina.vk.accel.buildOpacityMicromaps
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.maxOpacityMicromapLevel
import me.snowmii.lumina.vk.accel.queryMicromapSizing
import me.snowmii.lumina.vk.accel.triangleBlasSizes
import me.snowmii.lumina.vk.accel.triangleBlasSizingStackBytes
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTOpacityMicromap
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpacityMicromapVulkanTest {
    @Test
    fun buildsOpacityMicromapAndAttachesToCutoutBlas() = withTestGpu { gpu ->
        val ctx = gpu.context
        if (!ctx.vkDevice.capabilities.VK_EXT_opacity_micromap) return@withTestGpu
        val maxLvl = maxOpacityMicromapLevel(ctx.vkDevice)
        assertTrue(maxLvl >= 1)
        val words = IntArray(8) { i ->
            val lo = if (((i * 2) and 1) == 0) 255 else 0
            val hi = if (((i * 2 + 1) and 1) == 0) 255 else 0
            lo or (hi shl 16)
        }
        val mask = AtlasAlphaMask(4, 4, words)
        val registry = AtlasOpacityRegistry.forMask(mask, minOf(2, maxLvl))
        val verts = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 1f, 0f)
        val uvs = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        val b = MeshBucketBuilder()
        b.addQuad(verts, uvs, TriangleRecord.LAYER_CUTOUT)
        val mesh = b.build(registry)
        val snap = registry.snapshot()
        assertTrue(snap.triangleCount > 0)
        assertTrue(snap.uploadBytes > 0L)

        val ommSizes = queryMicromapSizing(ctx.vkDevice, snap.levelUsage)
        val omm = OpacityMicromap.create(ctx.vkDevice, snap.levelUsage)
        val ommData = DeviceBuffer.createDeviceLocal(ctx.vkDevice, snap.uploadBytes, EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT, true)
        val ommStage = DeviceBuffer.createStaging(ctx.vkDevice, snap.uploadBytes)
        snap.write(ommStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
        val ommScratch = DeviceBuffer.createDeviceLocal(ctx.vkDevice, maxOf(1L, ommSizes.scratchBytes), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true)
        val idxBytes = mesh.nonOpaqueTriCount.toLong() * 4L
        val idxStage = DeviceBuffer.createStaging(ctx.vkDevice, idxBytes)
        idxStage.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(mesh.opacity!!.values)
        val idxBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, idxBytes, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true)
        val posBytes = mesh.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
        val posStage = DeviceBuffer.createStaging(ctx.vkDevice, posBytes)
        mesh.writePositions(posStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
        val posBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, posBytes, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true)

        val ext = OpacityMicromapData.attach(mesh.opacity!!.levelUsage, idxBuf.deviceAddress(ctx.vkDevice), omm.handle, cutoutGeometry = 0)
        val ranges = listOf(object : TriangleRange { override val triangleCount = mesh.nonOpaqueTriCount; override val opaque = false })
        val blasFlags = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
        val blasSizes = MemoryStack.create(triangleBlasSizingStackBytes(1)).let { s ->
            triangleBlasSizes(ctx.vkDevice, s, ranges, TerrainLayout.POSITION_BYTES, blasFlags, ext)
        }
        val blasBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, blasSizes.structure, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true)
        val blas = AccelerationStructure.create(ctx.vkDevice, blasBuf, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, blasSizes.structure)
        val blasScratch = DeviceBuffer.createDeviceLocal(ctx.vkDevice, maxOf(1L, blasSizes.buildScratch), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true)
        try {
            val cmd = ctx.allocateRecordingCommandBuffer()
            cmd.copyBuffer(ommStage.handle(), ommData.handle(), snap.uploadBytes)
            cmd.copyBuffer(idxStage.handle(), idxBuf.handle(), idxBytes)
            cmd.copyBuffer(posStage.handle(), posBuf.handle(), posBytes)
            cmd.buildOpacityMicromaps(
                listOf(OpacityMicromap.Build(omm.handle, ommData.deviceAddress(ctx.vkDevice) + snap.dataOffset, ommData.deviceAddress(ctx.vkDevice), ommScratch.deviceAddress(ctx.vkDevice), snap.levelUsage)),
            )
            cmd.barrierAfterTransfer()
            cmd.buildTriangleBlases(
                listOf(TriangleBlasBuild(blas.handle(), ranges, posBuf.deviceAddress(ctx.vkDevice), blasScratch.deviceAddress(ctx.vkDevice), blasFlags, ext)),
                TerrainLayout.POSITION_BYTES,
            ) { MemoryStack.create(it) }
            cmd.barrierAfterAccelerationStructureBuild()
            ctx.enqueueOnEngineEncoder(cmd)
            ctx.waitForDeviceIdle()
            assertEquals(1, mesh.nonOpaqueQuadCount)
        } finally {
            blas.close(); blasBuf.close(); blasScratch.close()
            posBuf.close(); posStage.close(); idxBuf.close(); idxStage.close()
            omm.close(); ommData.close(); ommStage.close(); ommScratch.close()
        }
    }
}
