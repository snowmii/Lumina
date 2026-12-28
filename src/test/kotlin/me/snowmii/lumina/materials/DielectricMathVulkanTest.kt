package me.snowmii.lumina.materials

import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkCreateShaderModule
import org.lwjgl.vulkan.VK10.vkDestroyShaderModule
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DielectricMathVulkanTest {
    private data class Case(
        val dx: Float, val dy: Float, val dz: Float, val glassIor: Float = 1.5f,
        val nx: Float = 0f, val ny: Float = 0f, val nz: Float = 1f,
        val r: Float = 1f, val g: Float = 1f, val b: Float = 1f, val alpha: Float = 0f,
        val dist: Float = 1f,
        val flags: Int = 0,
    )

    private data class Result(
        val rx: Float, val ry: Float, val rz: Float, val reflectance: Float,
        val n1: Float, val n2: Float, val radianceScale: Float, val totalInternal: Boolean,
        val br: Float, val bg: Float, val bb: Float, val stepZ: Float,
    )

    @Test
    fun fresnelSnellTirBeerLambertAndCoincidentStepMatchPhysics() {
        val angle30 = Math.toRadians(30.0)
        val glassBelowCritical = Math.toRadians(40.0)
        val glassAboveCritical = Math.toRadians(45.0)
        val waterBelowCritical = Math.toRadians(45.0)
        val waterAboveCritical = Math.toRadians(52.0)

        val sinEnter = sin(angle30).toFloat()
        val cosEnter = cos(angle30).toFloat()
        val sinInside = sinEnter / 1.5f
        val cosInside = sqrt(1f - sinInside * sinInside)

        val cases = listOf(
            Case(0f, 0f, -1f, alpha = 0f),
            Case(0f, 0f, -1f, flags = FLAG_PANE),
            Case(sinEnter, 0f, -cosEnter),
            Case(sinInside, 0f, -cosInside, flags = FLAG_BACK or FLAG_EXITED_TO_AIR),
            Case(sin(glassBelowCritical).toFloat(), 0f, -cos(glassBelowCritical).toFloat(), flags = FLAG_BACK),
            Case(sin(glassAboveCritical).toFloat(), 0f, -cos(glassAboveCritical).toFloat(), flags = FLAG_BACK),
            Case(sin(waterBelowCritical).toFloat(), 0f, -cos(waterBelowCritical).toFloat(), flags = FLAG_WATER or FLAG_BACK),
            Case(sin(waterAboveCritical).toFloat(), 0f, -cos(waterAboveCritical).toFloat(), flags = FLAG_WATER or FLAG_BACK),
            Case(0f, 0f, -1f, flags = FLAG_SUBMERGED),
            Case(0f, 0f, -1f, r = 0.8f, g = 0.2f, b = 0.5f, alpha = 0.5f, dist = 2.0f),
        )

        val results = runOnGpu(cases)

        assertEquals(0.04f, results[0].reflectance, 1e-4f)
        assertEquals(1f / 2.25f, results[0].radianceScale, 1e-4f)
        assertFalse(results[0].totalInternal)
        assertEquals(1f, results[0].br, 1e-5f)
        assertTrue(results[0].stepZ < 0f)

        assertEquals(2f * 0.04f / 1.04f, results[1].reflectance, 1e-4f)
        assertEquals(1f, results[1].radianceScale, 1e-5f)
        assertEquals(-1f, results[1].rz, 1e-5f)

        assertEquals(sinInside, results[2].rx, 1e-4f)
        assertEquals(-cosInside, results[2].rz, 1e-4f)
        assertEquals(sinEnter, results[3].rx, 1e-4f)
        assertEquals(-cosEnter, results[3].rz, 1e-4f)
        assertEquals(1f, results[2].radianceScale * results[3].radianceScale, 1e-4f)
        assertTrue(results[3].stepZ > 0f)

        assertFalse(results[4].totalInternal)
        assertTrue(results[5].totalInternal)
        assertEquals(1f, results[5].reflectance, 1e-5f)

        assertFalse(results[6].totalInternal)
        assertEquals(WATER_IOR * WATER_IOR, results[6].radianceScale, 1e-4f)
        assertTrue(results[7].totalInternal)
        assertEquals(1f, results[7].reflectance, 1e-5f)

        assertEquals(WATER_IOR, results[8].n1, 1e-5f)
        assertEquals(1.5f, results[8].n2, 1e-5f)

        assertEquals(0.8f.pow(1.0f), results[9].br, 1e-4f)
        assertEquals(0.2f.pow(1.0f), results[9].bg, 1e-4f)
        assertEquals(0.5f.pow(1.0f), results[9].bb, 1e-4f)
    }

    @Test
    fun rewriteProductionShadersCreateValidVulkanModules() {
        val resources = listOf(
            "assets/lumina/shaders/path_camera.spv",
            "assets/lumina/shaders/path_primary.spv",
            "assets/lumina/shaders/path_bounce_rgen.spv",
            "assets/lumina/shaders/world_grid_resolve.spv",
            "assets/lumina/shaders/irradiance_cache_update.spv",
        )
        withTestGpu { gpu ->
            val device = gpu.device
            MemoryStack.stackPush().use { stack ->
                val out = stack.mallocLong(1)
                for (path in resources) {
                    val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream(path)) {
                        "Missing compiled shader resource: $path"
                    }.use { it.readBytes() }
                    assertTrue(bytes.size >= 20 && bytes.size % 4 == 0, "Invalid SPIR-V size for $path")
                    val nativeBuf = ByteBuffer.allocateDirect(bytes.size).put(bytes).flip()
                    val info = VkShaderModuleCreateInfo.calloc(stack).`sType$Default`().pCode(nativeBuf)
                    assertEquals(VK_SUCCESS, vkCreateShaderModule(device, info, null, out), "Failed module: $path")
                    vkDestroyShaderModule(device, out[0], null)
                }
            }
        }
    }

    private fun runOnGpu(cases: List<Case>): List<Result> {
        val out = ArrayList<Result>(cases.size)
        withTestGpu { gpu ->
            gpu.runStorageCompute(
                shaderResource = "dielectric_math_test.spv",
                inputBytes = cases.size * 64L,
                outputBytes = cases.size * 48L,
                groupsX = cases.size,
                fillInput = { buf ->
                    for (c in cases) {
                        buf.putFloat(c.dx).putFloat(c.dy).putFloat(c.dz).putFloat(c.glassIor)
                        buf.putFloat(c.nx).putFloat(c.ny).putFloat(c.nz).putFloat(0f)
                        buf.putFloat(c.r).putFloat(c.g).putFloat(c.b).putFloat(c.alpha)
                        buf.putFloat(c.dist).putInt(c.flags).putFloat(0f).putFloat(0f)
                    }
                },
                readOutput = { buf ->
                    repeat(cases.size) {
                        out += Result(
                            rx = buf.getFloat(),
                            ry = buf.getFloat(),
                            rz = buf.getFloat(),
                            reflectance = buf.getFloat(),
                            n1 = buf.getFloat(),
                            n2 = buf.getFloat(),
                            radianceScale = buf.getFloat(),
                            totalInternal = buf.getFloat() > 0.5f,
                            br = buf.getFloat(),
                            bg = buf.getFloat(),
                            bb = buf.getFloat(),
                            stepZ = buf.getFloat(),
                        )
                    }
                },
            )
        }
        return out
    }

    private companion object {
        const val WATER_IOR = 1f + 2f * 21f / 127f
        const val FLAG_WATER = 1
        const val FLAG_BACK = 2
        const val FLAG_SUBMERGED = 4
        const val FLAG_PANE = 8
        const val FLAG_EXITED_TO_AIR = 16
    }
}
