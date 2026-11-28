package me.snowmii.lumina.engine.accel

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory.checkVk
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkImageViewCreateInfo
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal class TracerTextureArrayGrowth(
    private val context: VulkanContext,
    private val textures: TracerTextureArray,
    sceneTexture: ImageBinding,
    private val fillerTexture: ImageBinding,
) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val sceneView = createView(sceneTexture)
    private var sceneViewDestroyed = false
    private val owner = TestView {
        context.retire(context.lastSubmittedToken()) {
            VK10.vkDestroyImageView(device, sceneView.view, null)
            sceneViewDestroyed = true
        }
    }
    val index = try {
        textures.register(owner, sceneView)
    } catch (failure: Throwable) {
        close()
        throw failure
    }

    fun closeAndGrow(): IntArray {
        val previousCapacity = textures.capacity
        val previousSet = textures.set
        close()
        assertFalse(sceneViewDestroyed)
        val closedIndices = textures.retireClosedViews()
        assertContentEquals(intArrayOf(index), closedIndices)
        do {
            assertNotEquals(index, textures.register(TestView(), fillerTexture))
        } while (textures.capacity == previousCapacity)
        assertEquals(previousCapacity * 2, textures.capacity)
        assertNotEquals(previousSet, textures.set)
        assertFalse(sceneViewDestroyed)
        assertTrue(textures.retireClosedViews().isEmpty())
        return closedIndices
    }

    fun assertReused() {
        assertTrue(sceneViewDestroyed)
        assertEquals(index, textures.register(TestView(), fillerTexture))
    }

    override fun close() {
        if (owner.isClosed()) return
        owner.close()
        textures.noteViewClosed()
    }

    private fun createView(binding: ImageBinding): ImageBinding = MemoryStack.stackPush().use { stack ->
        val info = VkImageViewCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
            .image(binding.image).viewType(VK10.VK_IMAGE_VIEW_TYPE_2D).format(binding.format)
        info.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
        val handle = stack.mallocLong(1)
        checkVk(VK10.vkCreateImageView(device, info, null, handle), "vkCreateImageView (tracer growth test)")
        binding.copy(view = handle[0])
    }

    private class TestView(private val destroy: () -> Unit = {}) : GpuTextureView {
        private var closed = false

        override fun isClosed(): Boolean = closed
        override fun texture(): GpuTexture = error("The Vulkan binding is supplied by the test fixture")
        override fun baseMipLevel(): Int = 0
        override fun mipLevels(): Int = 1
        override fun getWidth(mipLevel: Int): Int = error("The registry does not query texture dimensions")
        override fun getHeight(mipLevel: Int): Int = error("The registry does not query texture dimensions")

        override fun close() {
            if (closed) return
            closed = true
            destroy()
        }
    }
}
