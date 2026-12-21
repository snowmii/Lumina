package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaterialTranslationTest {
    private fun infer(argb: IntArray): FloatArray =
        FloatArray(argb.size).also { inferEmissionWeights(argb, it, argb.size) }

    private fun translateThenMip(rawSpec: IntArray): Int =
        materialMipPixel(IntArray(rawSpec.size) { LabPbrAdapter.packMaterialArgb(rawSpec[it], hasSpec = true) }, MaterialMips.LINEAR)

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
    fun translatedSpecularMipMergesMetalCodeAndAveragesRoughness() {
        val pixel = translateThenMip(
            intArrayOf(argb(255, 200, 231, 0), argb(255, 200, 10, 0), argb(255, 200, 10, 0), argb(255, 200, 10, 0)),
        )
        assertEquals(255 - 200, pixel shr 16 and 255)
        assertEquals(10, pixel and 255)
        assertEquals(0, pixel shr 8 and 255)
    }

    @Test
    fun atlasEncodingPreservesAllLabPbrRoughnessBytes() {
        for (red in 0..255) {
            val atlasPixel = LabPbrAdapter.packMaterialArgb(argb(255, red, 10, 0), hasSpec = true)
            assertEquals(255 - red, atlasPixel ushr 16 and 255, "LabPBR red $red")
        }
    }

    @Test
    fun translatedSpecularAndAtlasMipsAverageTheSameLinearRoughness() {
        val mirror = argb(255, 255, 10, 0)
        val rough = argb(255, 0, 10, 0)
        val translatedMip = translateThenMip(intArrayOf(mirror, rough, mirror, rough))
        val mip = materialMipPixel(intArrayOf(0, 255 shl 16, 0, 255 shl 16), MaterialMips.LINEAR)
        assertEquals(mip ushr 16 and 255, translatedMip ushr 16 and 255)
    }

    @Test
    fun filteringRetainsNonzeroRoughnessNearAMirror() {
        val pixels = IntArray(9)
        pixels[0] = 1 shl 16
        assertEquals(1, materialMipPixel(pixels, MaterialMips.LINEAR) ushr 16 and 255)
        assertEquals(0, materialMipPixel(IntArray(4), MaterialMips.LINEAR) ushr 16 and 255)
    }

    @Test
    fun translatedSpecularFiltersExtraWithinMajorityPropertyKind() {
        val porous = argb(255, 128, 10, 64)
        val scattering = argb(255, 128, 10, 255)
        val weakScattering = argb(255, 128, 10, 65)
        val twoMixed = translateThenMip(intArrayOf(porous, scattering))
        assertTrue((twoMixed ushr 24 and 128) != 0)
        val majoritySss = translateThenMip(intArrayOf(porous, weakScattering, scattering))
        assertEquals(0, majoritySss ushr 24 and 128)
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
    fun translatedSpecularMipDecodesLabPbrEmissionAlphaBeforeAveraging() {
        val mixedOff = translateThenMip(
            intArrayOf(argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(0, 0, 10, 0)),
        )
        assertEquals(0, mixedOff shr 8 and 255)

        val quarterMax = translateThenMip(
            intArrayOf(argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(255, 0, 10, 0), argb(254, 0, 10, 0)),
        )
        assertEquals(64, quarterMax shr 8 and 255)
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
        val images = assertNotNull(BlockAtlasIngest.prepareFeatureMaterialTask(resources, zombie, pixelTexture())?.invoke())
        val flat = 128
        assertTrue((images.normalAoPatches[0].rgba[0].toInt() and 255) > flat)
        assertNull(BlockAtlasIngest.prepareFeatureMaterialTask(resources, plain, pixelTexture()))
    }

    @Test
    fun aDarkTextureGlowsOnlyWhereItIsBright() {
        val stone = argb(255, 20, 10, 30)
        val stoneShade = argb(255, 30, 15, 45)
        val tear = argb(255, 160, 60, 240)
        val clear = argb(0, 0, 0, 0)
        val weights = infer(intArrayOf(stone, stoneShade, stone, tear, clear))
        assertEquals(listOf(false, false, false, true, false), weights.map { it > 0f })
        assertTrue(infer(intArrayOf(stone, stone)).all { it == 1f })
    }

    @Test
    fun chromaticEmittersSeparateFromHigherLumaNeutralHost() {
        val obsidian = argb(255, 59, 39, 84)
        val darkObsidian = argb(255, 16, 12, 28)
        val purpleTear = argb(255, 96, 6, 171)
        val crying = infer(intArrayOf(darkObsidian, darkObsidian, obsidian, purpleTear, purpleTear))
        assertEquals(listOf(false, false, false, true, true), crying.map { it > 0f })

        val stone = argb(255, 125, 125, 125)
        val redstone = argb(255, 230, 15, 15)
        val ore = infer(intArrayOf(stone, stone, stone, redstone, redstone))
        assertEquals(listOf(false, false, false, true, true), ore.map { it > 0f })

        val stick = argb(255, 149, 117, 70)
        val darkStick = argb(255, 85, 69, 46)
        val redHalo = argb(255, 253, 0, 0)
        val midPink = argb(255, 255, 119, 119)
        val pinkCore = argb(255, 255, 215, 215)
        val redstoneTorch = infer(intArrayOf(stick, darkStick, stick, darkStick, redHalo, midPink, pinkCore))
        assertEquals(listOf(false, false, false, false, true, true, true), redstoneTorch.map { it > 0f })
    }

    @Test
    fun triMaterialNeutralTrimStaysDarkBesideSmallChromaticEmitter() {
        val darkIron = argb(255, 52, 52, 52)
        val lightStone = argb(255, 170, 170, 170)
        val fire = argb(255, 250, 145, 25)
        val pixels = IntArray(20) { i ->
            when {
                i < 10 -> darkIron
                i < 18 -> lightStone
                else -> fire
            }
        }
        val weights = infer(pixels)
        for (i in 0..<18) assertEquals(0f, weights[i], "neutral frame texel $i")
        for (i in 18..<20) assertTrue(weights[i] > 0.9f, "fire texel $i")
    }

    @Test
    fun incandescentCoolingGradientKeepsOuterFlameLitSmoothly() {
        val orangeRim = argb(255, 230, 105, 15)
        val yellowMid = argb(255, 250, 185, 45)
        val whiteCore = argb(255, 255, 250, 225)
        val weights = infer(intArrayOf(orangeRim, orangeRim, orangeRim, yellowMid, whiteCore, whiteCore))
        assertTrue(weights[0] > 0.2f && weights[0] < weights[4])
        assertEquals(1f, weights[5], 1e-3f)
    }

    @Test
    fun oppositeHueHostAndEmitterSeparateEvenWhenBrightnessIsClose() {
        val oxidizedCopper = argb(255, 92, 165, 140)
        val warmBulb = argb(255, 225, 165, 80)
        val weights = infer(intArrayOf(oxidizedCopper, oxidizedCopper, oxidizedCopper, warmBulb, warmBulb))
        assertEquals(listOf(false, false, false, true, true), weights.map { it > 0f })
    }

    @Test
    fun hueShiftedSmallEmitterExcludesColoredHostLeaves() {
        val darkVine = argb(255, 82, 86, 46)
        val brightLeaf = argb(255, 90, 126, 44)
        val glowBerry = argb(255, 245, 180, 62)
        val pixels = IntArray(30) { i ->
            when {
                i < 9 -> darkVine
                i < 27 -> brightLeaf
                else -> glowBerry
            }
        }
        val weights = infer(pixels)
        for (i in 0..<27) assertEquals(0f, weights[i], "vine leaf texel $i")
        for (i in 27..<30) assertTrue(weights[i] > 0.9f, "glow berry texel $i")
    }

    @Test
    fun continuousSameHueLuminanceGradientStaysSmoothWithoutLightingBimodalEndRodBase() {
        val darkTeal = argb(255, 102, 134, 126)
        val midTeal = argb(255, 152, 186, 178)
        val brightTeal = argb(255, 212, 236, 228)
        val gradient = infer(intArrayOf(darkTeal, darkTeal, midTeal, brightTeal, brightTeal))
        assertTrue(gradient[0] > 0.1f && gradient[0] < gradient[2] && gradient[2] < gradient[3])

        val rodBase = argb(255, 142, 138, 146)
        val rodShaft = argb(255, 245, 242, 236)
        val rod = infer(intArrayOf(rodBase, rodBase, rodShaft, rodShaft, rodShaft))
        assertEquals(0f, rod[0])
        assertEquals(1f, rod[2], 1e-3f)
    }

    @Test
    fun torchIncludesOrangeFlameEdgeAndUnimodalLavaStaysWhole() {
        val wood = argb(255, 149, 117, 70)
        val darkWood = argb(255, 85, 69, 46)
        val orangeFlame = argb(255, 255, 143, 0)
        val yellowFlame = argb(255, 255, 216, 0)
        val whiteFlame = argb(255, 255, 255, 255)
        val torch = infer(intArrayOf(wood, darkWood, wood, darkWood, orangeFlame, yellowFlame, whiteFlame))
        assertEquals(listOf(false, false, false, false, true, true, true), torch.map { it > 0f })

        val lavaRim = argb(255, 220, 112, 28)
        val lavaCore = argb(255, 248, 175, 58)
        assertTrue(infer(intArrayOf(lavaRim, lavaRim, lavaCore, lavaCore)).all { it == 1f })
    }

    @Test
    fun splitGlowMipsStayEitherFollowingTheLevelOrDark() {
        fun mip(vararg emission: Int) =
            materialMipPixel(emission.map { it shl 8 }.toIntArray(), MaterialMips.LINEAR) shr 8 and 255
        assertEquals(EMISSION_UNMAPPED, mip(EMISSION_UNMAPPED, EMISSION_UNMAPPED, EMISSION_UNMAPPED, 0))
        assertEquals(0, mip(EMISSION_UNMAPPED, 0, 0, 0))
        assertEquals(0, mip(EMISSION_UNMAPPED, EMISSION_UNMAPPED, 0, 0))
    }

    @Test
    fun authoredEntitySpecularMasksOnlyGlowingTexelsAndMipNeverBecomesUnmapped() {
        val mob = Identifier.withDefaultNamespace("textures/entity/mob.png")
        val mobSpec = Identifier.withDefaultNamespace("textures/entity/mob_s.png")
        val resources = packOf(
            mob to png(argb(255, 80, 80, 80), argb(255, 255, 180, 40)),
            mobSpec to png(argb(255, 0, 10, 0), argb(254, 0, 10, 0)),
        )
        val images = assertNotNull(BlockAtlasIngest.prepareFeatureMaterialTask(resources, mob, pixelTexture(2, 1))?.invoke())
        val patch = images.materialPatches[0].rgba
        assertEquals(0, patch[1].toInt() and 255)
        assertEquals(EMISSION_AUTHORED_MAX, patch[5].toInt() and 255)
        val pixel1 = argb(patch[7].toInt() and 255, patch[4].toInt() and 255, patch[5].toInt() and 255, patch[6].toInt() and 255)
        val mip = materialMipPixel(intArrayOf(pixel1, pixel1, pixel1, pixel1), MaterialMips.LINEAR)
        assertEquals(EMISSION_AUTHORED_MAX, mip shr 8 and 255)
    }

    @Test
    fun featureMaterialRequestSkipsNonFileTextures() {
        val nonResource = Identifier.withDefaultNamespace("dynamic/skin")
        val resources = packOf()
        assertNull(BlockAtlasIngest.prepareFeatureMaterialTask(resources, nonResource, pixelTexture()))
    }

    @Test
    fun inferredEmissionWritesLayer1GreenChannelForVanillaAndPbrEmitters() {
        val weights = floatArrayOf(0f, 0.5f, 1f)
        val vanillaOut = BlockAtlasIngest.applyInferredEmissionToMaterial(null, weights)
        val defaultMat = LabPbrAdapter.packMaterialArgb(0, hasSpec = false)
        for (i in weights.indices) {
            val expectedEm = encodeEmissionByte(weights[i])
            assertEquals(expectedEm, vanillaOut[i] ushr 8 and 255)
            assertEquals(defaultMat ushr 24 and 255, vanillaOut[i] ushr 24 and 255)
            assertEquals(defaultMat ushr 16 and 255, vanillaOut[i] ushr 16 and 255)
            assertEquals(defaultMat and 255, vanillaOut[i] and 255)
        }
        assertEquals(0, vanillaOut[0] ushr 8 and 255)
        assertEquals(EMISSION_AUTHORED_MAX, vanillaOut[2] ushr 8 and 255)

        val pbrBase = intArrayOf(
            LabPbrAdapter.packMaterialArgb(argb(255, 200, 235, 32), hasSpec = true),
            LabPbrAdapter.packMaterialArgb(argb(255, 120, 40, 20), hasSpec = true),
            LabPbrAdapter.packMaterialArgb(argb(255, 40, 10, 180), hasSpec = true),
        )
        val pbrOut = BlockAtlasIngest.applyInferredEmissionToMaterial(pbrBase, weights)
        for (i in weights.indices) {
            assertEquals(encodeEmissionByte(weights[i]), pbrOut[i] ushr 8 and 255)
            assertEquals(pbrBase[i] ushr 24 and 255, pbrOut[i] ushr 24 and 255)
            assertEquals(pbrBase[i] ushr 16 and 255, pbrOut[i] ushr 16 and 255)
            assertEquals(pbrBase[i] and 255, pbrOut[i] and 255)
        }
        val mip = materialMipPixel(intArrayOf(pbrOut[2], pbrOut[2], pbrOut[2], pbrOut[2]), MaterialMips.LINEAR)
        assertEquals(EMISSION_AUTHORED_MAX, mip ushr 8 and 255)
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
}
