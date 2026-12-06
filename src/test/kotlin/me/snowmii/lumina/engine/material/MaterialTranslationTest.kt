package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.engine.material.labpbr.EMISSION_AUTHORED_MAX
import me.snowmii.lumina.engine.material.labpbr.LabPbr13Adapter
import me.snowmii.lumina.engine.material.labpbr.MaterialMips
import me.snowmii.lumina.engine.material.labpbr.argb
import me.snowmii.lumina.engine.material.labpbr.downsampleSpecularPixel
import me.snowmii.lumina.engine.material.labpbr.inferDiffEmissionMask
import me.snowmii.lumina.engine.material.labpbr.materialMipPixel
import me.snowmii.lumina.engine.material.labpbr.mergeMetalCodes
import me.snowmii.lumina.engine.material.labpbr.neutralizeTransparentTexels
import me.snowmii.lumina.engine.material.labpbr.unmappedEmissionPixel
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.PackResources
import net.minecraft.server.packs.resources.Resource
import net.minecraft.server.packs.resources.ResourceManager
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaterialTranslationTest {
    @Test
    fun metalCodesMergeByMajorityNotAverage() {
        assertEquals(10, mergeMetalCodes(intArrayOf(231, 10, 10, 10)))
        assertEquals(10, mergeMetalCodes(intArrayOf(10, 231, 231, 10)))
    }

    @Test
    fun linearMipKeepsMetalCodeAsLookupKey() {
        val mip = materialMipPixel(
            intArrayOf(argb(0, 0, 0, 231), argb(0, 0, 0, 10), argb(0, 0, 0, 10), argb(0, 0, 0, 10)),
            MaterialMips.LINEAR,
        )
        assertEquals(10, mip and 255)
    }

    @Test
    fun companionSpecularDownsampleMergesMetalCodeAndAveragesOtherChannels() {
        val pixel = downsampleSpecularPixel(
            intArrayOf(argb(255, 200, 231, 0), argb(255, 200, 10, 0), argb(255, 200, 10, 0), argb(255, 200, 10, 0)),
        )
        assertEquals(200, pixel shr 16 and 255)
        assertEquals(10, pixel shr 8 and 255)
        assertEquals(255, pixel ushr 24)
    }

    @Test
    fun atlasEncodingPreservesAllLabPbrRoughnessBytes() {
        for (red in 0..255) {
            val atlasPixel = LabPbr13Adapter.packMaterialArgb(
                argb(255, red, 10, 0),
                hasSpec = true,
                isWater = false,
                emissionMax = EMISSION_AUTHORED_MAX,
            )
            assertEquals(255 - red, atlasPixel ushr 16 and 255, "LabPBR red $red")
        }
    }

    @Test
    fun companionResizeAndAtlasMipsAverageTheSameLinearRoughness() {
        val mirror = argb(255, 255, 10, 0)
        val rough = argb(255, 0, 10, 0)
        val fitted = downsampleSpecularPixel(intArrayOf(mirror, rough, mirror, rough))
        val mip = materialMipPixel(intArrayOf(0, 255 shl 16, 0, 255 shl 16), MaterialMips.LINEAR)
        assertEquals(mip ushr 16 and 255, 255 - (fitted ushr 16 and 255))
    }

    @Test
    fun filteringRetainsNonzeroRoughnessNearAMirror() {
        val pixels = IntArray(9)
        pixels[0] = 1 shl 16
        assertEquals(1, materialMipPixel(pixels, MaterialMips.LINEAR) ushr 16 and 255)
        assertEquals(0, materialMipPixel(IntArray(4), MaterialMips.LINEAR) ushr 16 and 255)
    }

    @Test
    fun companionResizeFiltersBlueWithinTheMajorityPropertyKind() {
        val porous = argb(255, 128, 10, 64)
        val scattering = argb(255, 128, 10, 255)
        val weakScattering = argb(255, 128, 10, 65)
        assertEquals(64, downsampleSpecularPixel(intArrayOf(porous, scattering)) and 255)
        assertEquals(160, downsampleSpecularPixel(intArrayOf(porous, weakScattering, scattering)) and 255)
    }

    @Test
    fun alphaZeroTexelsTakeNeutralValuesFromVisibleTexels() {
        val base = intArrayOf(0xFF000000.toInt(), 0xFF000000.toInt(), 0, 0)
        val normal = intArrayOf(argb(200, 90, 90, 100), argb(200, 90, 90, 100), argb(255, 255, 255, 255), argb(255, 255, 255, 255))
        val material = intArrayOf(argb(3, 40, 0, 10), argb(3, 40, 0, 10), argb(255, 255, 255, 255), argb(255, 255, 255, 255))
        neutralizeTransparentTexels(normal, material, base)
        assertEquals(argb(200, 90, 90, 100), normal[0])
        assertEquals(argb(3, 40, 0, 10), material[0])
        assertEquals(argb(200, 128, 128, 100), normal[2])
        assertEquals(argb(3, 40, 0, 10), material[2])
        assertEquals(argb(3, 40, 0, 10), material[3])
    }

    @Test
    fun unmappedSpriteGlowsFullOnVisibleTexels() {
        assertEquals(argb(3, 40, 255, 10), unmappedEmissionPixel(argb(3, 40, 0, 10)))
        assertEquals(255, unmappedEmissionPixel(argb(0, 0, 0, 0)) shr 8 and 255)
    }

    @Test
    fun spriteWithoutVisibleTexelsIsLeftAlone() {
        val normal = intArrayOf(argb(255, 255, 255, 255))
        val material = intArrayOf(argb(255, 255, 255, 255))
        neutralizeTransparentTexels(normal, material, intArrayOf(0))
        assertEquals(argb(255, 255, 255, 255), material[0])
    }

    @Test
    fun companionSpecularDownsampleDecodesLabPbrEmissionAlphaBeforeAveraging() {
        val mixedOff = downsampleSpecularPixel(
            intArrayOf(argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(0, 0, 10, 0)),
        )
        assertEquals(255, mixedOff ushr 24)

        val quarterMax = downsampleSpecularPixel(
            intArrayOf(argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(254, 0, 10, 0)),
        )
        assertEquals(64, quarterMax ushr 24)
    }

    @Test
    fun alphaZeroTexelsDoNotInheritEmissionFromVisibleTexels() {
        val base = intArrayOf(0xFF000000.toInt(), 0)
        val normal = intArrayOf(argb(200, 90, 90, 100), argb(255, 255, 255, 255))
        val material = intArrayOf(argb(3, 40, 200, 10), argb(255, 255, 255, 255))
        neutralizeTransparentTexels(normal, material, base)
        assertEquals(200, material[0] shr 8 and 255)
        assertEquals(0, material[1] shr 8 and 255)
    }

    @Test
    fun entityTextureTakesItsPackNormalMapAndPlainTexturesGetNone() {
        val zombie = Identifier.withDefaultNamespace("textures/entity/zombie/zombie.png")
        val plain = Identifier.withDefaultNamespace("textures/entity/pig/pig.png")
        val tiltedTowardPlusU = argb(255, 255, 128, 255)
        val resources = packOf(
            zombie to png(argb(255, 90, 140, 60)),
            Identifier.withDefaultNamespace("textures/entity/zombie/zombie_n.png") to png(tiltedTowardPlusU),
            plain to png(argb(255, 240, 160, 160)),
        )
        val images = PbrMaterialAtlases.translateFeatureMaterials(resources, zombie, pixelTexture())!!
        val flat = 128
        assertTrue((images.normalAoPixel(0) shr 16 and 255) > flat)
        assertNull(PbrMaterialAtlases.translateFeatureMaterials(resources, plain, pixelTexture()))
    }

    private fun png(vararg pixels: Int): ByteArray {
        val file = Files.createTempFile("lumina-texture", ".png")
        try {
            NativeImage(pixels.size, 1, false).use { img ->
                pixels.forEachIndexed { x, pixel -> img.setPixel(x, 0, pixel) }
                img.writeToFile(file)
            }
            return Files.readAllBytes(file)
        } finally {
            Files.delete(file)
        }
    }

    private fun packOf(vararg files: Pair<Identifier, ByteArray>): ResourceManager {
        val pack = proxy<PackResources> { name, _ -> if (name == "packId") "pack" else error("Unexpected call $name") }
        val resources = files.associate { (id, bytes) -> id to Resource(pack) { bytes.inputStream() } }
        return proxy<ResourceManager> { name, args ->
            when (name) {
                "getResource" -> Optional.ofNullable(resources[args[0]])
                "getResourceStack" -> listOfNotNull(resources[args[0]])
                else -> error("Unexpected call $name")
            }
        }
    }

    private fun pixelTexture(width: Int = 1, height: Int = 1): AbstractTexture = object : AbstractTexture() {
        init {
            textureView = proxy<GpuTextureView> { name, _ ->
                when (name) {
                    "getWidth" -> width
                    "getHeight" -> height
                    else -> error("Unexpected call $name")
                }
            }
        }
    }

    private inline fun <reified T> proxy(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T

    @Test
    fun litCounterpartDiffSeparatesEmissiveTexelsFromUnchangedLeaves() {
        val leaf = argb(255, 60, 120, 40)
        val berry = argb(255, 250, 210, 70)
        val mask = inferDiffEmissionMask(
            intArrayOf(leaf, berry, 0),
            intArrayOf(leaf, 0, 0),
        )!!
        assertEquals(0f, mask[0])
        assertEquals(1f, mask[1])
        assertEquals(0f, mask[2])
    }

    @Test
    fun authoredEntitySpecularMasksOnlyGlowingTexelsAndMipNeverBecomesUnmapped() {
        val mob = Identifier.withDefaultNamespace("textures/entity/mob.png")
        val mobSpec = Identifier.withDefaultNamespace("textures/entity/mob_s.png")
        val resources = packOf(
            mob to png(argb(255, 80, 80, 80), argb(255, 255, 180, 40)),
            mobSpec to png(argb(255, 0, 10, 0), argb(254, 0, 10, 0)),
        )
        val images = PbrMaterialAtlases.translateFeatureMaterials(resources, mob, pixelTexture(2, 1))!!
        assertEquals(0, images.materialPixel(0) shr 8 and 255)
        assertEquals(EMISSION_AUTHORED_MAX, images.materialPixel(1) shr 8 and 255)
        val pixel = images.materialPixel(1)
        val mip = materialMipPixel(intArrayOf(pixel, pixel, pixel, pixel), MaterialMips.LINEAR)
        assertEquals(EMISSION_AUTHORED_MAX, mip shr 8 and 255)
    }

    @Test
    fun featureMaterialRequestSkipsNonFileTextures() {
        val nonResource = Identifier.withDefaultNamespace("dynamic/skin")
        val resources = packOf()
        assertNull(PbrMaterialAtlases.prepareFeatureMaterialTask(resources, nonResource, pixelTexture()))
    }
}
