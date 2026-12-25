package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.PackResources
import net.minecraft.server.packs.resources.IoSupplier
import net.minecraft.server.packs.resources.Resource
import net.minecraft.server.packs.resources.ResourceManager
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.Optional
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TextureMaterialsTest {
    private inline fun <reified T> fake(crossinline answer: (String, Array<out Any?>) -> Any?): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java),
    ) { _, method, args -> answer(method.name, args.orEmpty()) } as T

    private fun packOf(vararg images: Pair<String, Int>): ResourceManager {
        val pack = fake<PackResources> { name, _ -> if (name == "packId") "pack" else error("unexpected $name") }
        val files = images.associate { (path, colour) ->
            val png = ByteArrayOutputStream().also { out ->
                ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).apply { setRGB(0, 0, colour) }, "png", out)
            }.toByteArray()
            Identifier.withDefaultNamespace(path) to Resource(pack, IoSupplier { png.inputStream() })
        }
        return fake { name, args ->
            when (name) {
                "getResource" -> Optional.ofNullable(files[args[0]])
                "getResourceStack" -> listOfNotNull(files[args[0]])
                else -> error("unexpected $name")
            }
        }
    }

    @Test
    fun aMobTextureGetsTheMaterialThePackShipsNextToIt() {
        val copper = argb(255, 220, 255, 0)
        val golem = "textures/entity/copper_golem/copper_golem"
        val pack = packOf("$golem.png" to argb(255, 200, 120, 90), "${golem}_s.png" to copper)
        val (_, material) = assertNotNull(assertNotNull(TextureMaterials.ofFile(pack, Identifier.withDefaultNamespace("$golem.png"), 1, 1))())
        val expected = unmappedEmissionPixel(LabPbrAdapter.packMaterialArgb(copper, true))
        val rgba = material.patches.single().rgba.map { it.toInt() and 255 }
        assertEquals(expected, argb(rgba[3], rgba[0], rgba[1], rgba[2]))
        assertNull(TextureMaterials.ofFile(pack, Identifier.withDefaultNamespace("skins/someone"), 64, 64))
    }

    @Test
    fun packImagesReadTheSameWhetherOrNotTheyWereResized() {
        val smoothMetal = argb(255, 200, 238, 0)
        val slope = argb(64, 90, 160, 200)
        for ((texel, specular, expected) in listOf(
            Triple(smoothMetal, true, LabPbrAdapter.packMaterialArgb(smoothMetal, true)),
            Triple(slope, false, LabPbrAdapter.packNormalAoArgb(slope)),
        )) {
            fun image(value: Int) = NativeImage(1, 1, false).also { it.setPixel(0, 0, value) }
            BlockAtlasIngest.CompanionImage(image(texel), packed = false, specular).use { assertEquals(expected, it[0, 0]) }
            BlockAtlasIngest.CompanionImage(image(expected), packed = true, specular).use { assertEquals(expected, it[0, 0]) }
        }
    }

    @Test
    fun glowingOpacitiesComeFromThePacksOwnList() {
        val shader = """
            // 252 = opaque, 127 = half
            if (alphaByte == 252) return 1.0;
            if (alphaByte == 127) return 0.5;
        """
        assertEquals(setOf(252, 127), PackGlow.parse(shader))
    }
}
