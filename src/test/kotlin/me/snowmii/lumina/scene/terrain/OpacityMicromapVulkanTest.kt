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
import me.snowmii.lumina.vk.accel.buildTlas
import me.snowmii.lumina.vk.accel.buildTriangleBlases
import me.snowmii.lumina.vk.accel.maxOpacityMicromapLevel
import me.snowmii.lumina.vk.accel.queryMicromapSizing
import me.snowmii.lumina.vk.accel.tlasSizes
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
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDescriptorBufferInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkWriteDescriptorSet
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpacityMicromapVulkanTest {
    @Test
    fun hardwareOpacityMicromapDecidesCheckerboardHitsWithoutCandidates() = withTestGpu { gpu ->
        val ctx = gpu.context
        if (!ctx.vkDevice.capabilities.VK_EXT_opacity_micromap) return@withTestGpu
        val maxLvl = maxOpacityMicromapLevel(ctx.vkDevice)
        assertTrue(maxLvl >= 2)
        val pixels = IntArray(16) { idx ->
            val x = idx and 3
            val y = idx ushr 2
            if (((x + y) and 1) == 0) 255 else 0
        }
        val words = IntArray(8) { i -> pixels[i * 2] or (pixels[i * 2 + 1] shl 16) }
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

        val ext = OpacityMicromapData.attach(mesh.opacity.levelUsage, idxBuf.deviceAddress(ctx.vkDevice), omm.handle, cutoutGeometry = 0)
        val ranges = listOf(object : TriangleRange { override val triangleCount = mesh.nonOpaqueTriCount; override val opaque = false })
        val blasFlags = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
        val blasSizes = MemoryStack.create(triangleBlasSizingStackBytes(1)).let { s ->
            triangleBlasSizes(ctx.vkDevice, s, ranges, TerrainLayout.POSITION_BYTES, blasFlags, ext)
        }
        val blasBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, blasSizes.structure, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true)
        val blas = AccelerationStructure.create(ctx.vkDevice, blasBuf, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, blasSizes.structure)
        val blasScratch = DeviceBuffer.createDeviceLocal(ctx.vkDevice, maxOf(1L, blasSizes.buildScratch), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true)

        val tlasFlags = AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
        val tlasS = tlasSizes(ctx.vkDevice, 1, tlasFlags)
        val tlasBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, tlasS.structure, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true)
        val tlas = AccelerationStructure.create(ctx.vkDevice, tlasBuf, AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, tlasS.structure)
        val tlasScratch = DeviceBuffer.createDeviceLocal(ctx.vkDevice, maxOf(1L, tlasS.buildScratch), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true)
        val instStage = DeviceBuffer.createStaging(ctx.vkDevice, 64L)
        instStage.mapped().order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(1f).putFloat(0f).putFloat(0f).putFloat(0f)
            .putFloat(0f).putFloat(1f).putFloat(0f).putFloat(0f)
            .putFloat(0f).putFloat(0f).putFloat(1f).putFloat(0f)
            .putInt(0xFF shl 24)
            .putInt(0)
            .putLong(blas.deviceAddress())
        val instBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, 64L, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true)
        val outBuf = DeviceBuffer.createHostVisible(ctx.vkDevice, 16L * 4L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, preferCached = true)

        val spirv = checkNotNull(javaClass.classLoader.getResourceAsStream("opacity_micromap_test.spv")).use { it.readBytes() }
        var dsLayout = 0L
        var dsPool = 0L
        var pipeLayout = 0L
        var module = 0L
        var pipeline = 0L
        try {
            MemoryStack.stackPush().use { stack ->
                val handle = stack.mallocLong(1)
                val bindings = VkDescriptorSetLayoutBinding.calloc(2, stack)
                bindings[0].binding(0).descriptorType(AS.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                bindings[1].binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
                val dslInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).`sType$Default`().pBindings(bindings)
                assertEquals(VK10.VK_SUCCESS, VK10.vkCreateDescriptorSetLayout(ctx.vkDevice, dslInfo, null, handle))
                dsLayout = handle[0]

                val poolSizes = VkDescriptorPoolSize.calloc(2, stack)
                poolSizes[0].type(AS.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1)
                poolSizes[1].type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
                val dpInfo = VkDescriptorPoolCreateInfo.calloc(stack).`sType$Default`().maxSets(1).pPoolSizes(poolSizes)
                assertEquals(VK10.VK_SUCCESS, VK10.vkCreateDescriptorPool(ctx.vkDevice, dpInfo, null, handle))
                dsPool = handle[0]

                val allocInfo = VkDescriptorSetAllocateInfo.calloc(stack).`sType$Default`().descriptorPool(dsPool).pSetLayouts(stack.longs(dsLayout))
                assertEquals(VK10.VK_SUCCESS, VK10.vkAllocateDescriptorSets(ctx.vkDevice, allocInfo, handle))
                val ds = handle[0]

                val asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).`sType$Default`().pAccelerationStructures(stack.longs(tlas.handle()))
                val bufDesc = VkDescriptorBufferInfo.calloc(1, stack)
                bufDesc[0].buffer(outBuf.handle()).offset(0L).range(16L * 4L)
                val writes = VkWriteDescriptorSet.calloc(2, stack)
                writes[0].`sType$Default`().pNext(asWrite.address()).dstSet(ds).dstBinding(0).descriptorCount(1).descriptorType(AS.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                writes[1].`sType$Default`().dstSet(ds).dstBinding(1).descriptorCount(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(bufDesc)
                VK10.vkUpdateDescriptorSets(ctx.vkDevice, writes, null)

                val plInfo = VkPipelineLayoutCreateInfo.calloc(stack).`sType$Default`().pSetLayouts(stack.longs(dsLayout))
                assertEquals(VK10.VK_SUCCESS, VK10.vkCreatePipelineLayout(ctx.vkDevice, plInfo, null, handle))
                pipeLayout = handle[0]

                val codeBuf = ByteBuffer.allocateDirect(spirv.size).put(spirv).flip()
                val modInfo = VkShaderModuleCreateInfo.calloc(stack).`sType$Default`().pCode(codeBuf)
                assertEquals(VK10.VK_SUCCESS, VK10.vkCreateShaderModule(ctx.vkDevice, modInfo, null, handle))
                module = handle[0]

                val stage = VkPipelineShaderStageCreateInfo.calloc(stack).`sType$Default`()
                    .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"))
                val cpInfo = VkComputePipelineCreateInfo.calloc(1, stack)
                cpInfo[0].`sType$Default`().stage(stage).layout(pipeLayout)
                assertEquals(VK10.VK_SUCCESS, VK10.vkCreateComputePipelines(ctx.vkDevice, VK10.VK_NULL_HANDLE, cpInfo, null, handle))
                pipeline = handle[0]

                val cmd = ctx.allocateRecordingCommandBuffer()
                cmd.copyBuffer(ommStage.handle(), ommData.handle(), snap.uploadBytes)
                cmd.copyBuffer(idxStage.handle(), idxBuf.handle(), idxBytes)
                cmd.copyBuffer(posStage.handle(), posBuf.handle(), posBytes)
                cmd.copyBuffer(instStage.handle(), instBuf.handle(), 64L)
                cmd.buildOpacityMicromaps(
                    listOf(OpacityMicromap.Build(omm.handle, ommData.deviceAddress(ctx.vkDevice) + snap.dataOffset, ommData.deviceAddress(ctx.vkDevice), ommScratch.deviceAddress(ctx.vkDevice), snap.levelUsage)),
                )
                cmd.barrierAfterTransfer()
                cmd.buildTriangleBlases(
                    listOf(TriangleBlasBuild(blas.handle(), ranges, posBuf.deviceAddress(ctx.vkDevice), blasScratch.deviceAddress(ctx.vkDevice), blasFlags, ext)),
                    TerrainLayout.POSITION_BYTES,
                ) { MemoryStack.create(it) }
                cmd.barrierAfterAccelerationStructureBuild()
                cmd.buildTlas(tlas.handle(), instBuf.deviceAddress(ctx.vkDevice), 1, tlasScratch.deviceAddress(ctx.vkDevice), tlasFlags)
                cmd.barrierAfterAccelerationStructureBuild()

                VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
                VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, stack.longs(ds), null)
                VK10.vkCmdDispatch(cmd, 1, 1, 1)
                val toHost = VkMemoryBarrier.calloc(1, stack)
                toHost[0].`sType$Default`().srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT)
                VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_HOST_BIT, 0, toHost, null, null)

                ctx.enqueueOnEngineEncoder(cmd)
                ctx.waitForDeviceIdle()

                val ints = outBuf.mapped().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                for (id in 0..<16) {
                    val x = id and 3
                    val y = id ushr 2
                    val status = ints.get(id)
                    val hit = status and 1
                    val candidates = status ushr 1
                    val expectedHit = if (((x + y) and 1) == 0) 1 else 0
                    assertEquals(0, candidates, "texel ($x,$y) invoked shader candidate instead of hardware OMM")
                    assertEquals(expectedHit, hit, "texel ($x,$y) hit mismatch")
                }
            }
            assertEquals(1, mesh.nonOpaqueQuadCount)
        } finally {
            if (pipeline != 0L) VK10.vkDestroyPipeline(ctx.vkDevice, pipeline, null)
            if (module != 0L) VK10.vkDestroyShaderModule(ctx.vkDevice, module, null)
            if (pipeLayout != 0L) VK10.vkDestroyPipelineLayout(ctx.vkDevice, pipeLayout, null)
            if (dsPool != 0L) VK10.vkDestroyDescriptorPool(ctx.vkDevice, dsPool, null)
            if (dsLayout != 0L) VK10.vkDestroyDescriptorSetLayout(ctx.vkDevice, dsLayout, null)
            outBuf.close(); instBuf.close(); instStage.close()
            tlas.close(); tlasBuf.close(); tlasScratch.close()
            blas.close(); blasBuf.close(); blasScratch.close()
            posBuf.close(); posStage.close(); idxBuf.close(); idxStage.close()
            omm.close(); ommData.close(); ommStage.close(); ommScratch.close()
        }
    }
}
