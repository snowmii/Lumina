package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.mixin.SpriteContentsAccessor
import me.snowmii.lumina.mixin.TextureAtlasSpriteInvoker
import me.snowmii.lumina.vk.VulkanContextRegistry
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import org.lwjgl.system.MemoryStack
import java.util.Optional
import kotlin.collections.iterator
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class MaterialMip { LINEAR, NORMAL_AO }

/** Eight-bit optical packing shared by raster and hardware material decoders. */
internal const val CANONICAL_IOR_MIN = 1f
internal const val CANONICAL_IOR_MAX = 3f
internal fun encodeCanonicalIor(ior: Float): Float =
    ((ior.coerceIn(CANONICAL_IOR_MIN, CANONICAL_IOR_MAX) - CANONICAL_IOR_MIN) /
        (CANONICAL_IOR_MAX - CANONICAL_IOR_MIN))

internal fun packMaterialIor(ior: Float, emissionMapped: Boolean): Int =
    (encodeCanonicalIor(ior) * 127f).roundToInt() or if (emissionMapped) 128 else 0

private fun srgb(channel: Int): Float {
    val value = channel / 255f
    return if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
}

/**
 * Per-texel emission weight for sprites without LabPBR emission, scaled by the block's light level.
 * Only bright texels glow: smoothstep(0.45, 0.70) of linear luminance. On vanilla 26.3 textures this gives
 * 0 for pumpkin_side/top (max 0.44/0.45) and campfire_log (0.36), while the jack o'lantern face (26% of the
 * sprite), campfire_fire (22%), the embers of campfire_log_lit (4%), the torch flame and the bright 28% of
 * glowstone pass. Cells with almost no passing texels (lava, magma) fall back to uniform in EmitterCells.
 */
internal fun vanillaEmissionWeight(argb: Int): Float {
    if ((argb ushr 24) < 26) return 0f
    val luminance = 0.2126f * srgb(argb shr 16 and 255) + 0.7152f * srgb(argb shr 8 and 255) +
        0.0722f * srgb(argb and 255)
    val t = ((luminance - 0.45f) / 0.25f).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun materialMipPixel(pixels: IntArray, kind: MaterialMip): Int {
    fun average(shift: Int) = pixels.sumOf { it ushr shift and 255 }.div(pixels.size.toFloat()).roundToInt()
    fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b
    fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    if (kind == MaterialMip.LINEAR) {
        return argb(average(24), average(16), average(8), average(0))
    }
    var x = 0f
    var y = 0f
    var z = 0f
    for (pixel in pixels) {
        val nx = (pixel ushr 16 and 255) / 127.5f - 1f
        val ny = (pixel ushr 8 and 255) / 127.5f - 1f
        x += nx
        y += ny
        z += sqrt((1f - nx * nx - ny * ny).coerceAtLeast(0f))
    }
    val length = sqrt(x * x + y * y + z * z)
    if (length > 1e-8f) {
        x /= length
        y /= length
    } else {
        x = 0f
        y = 0f
    }
    return argb(average(24), byte(x * 0.5f + 0.5f), byte(y * 0.5f + 0.5f), average(0))
}

/** Remove water's frame-wide tilt without removing its local ripples or changing height/AO. */
internal fun centerWaterNormalFrames(image: NativeImage, frameWidth: Int, frameHeight: Int) {
    val columns = image.width / frameWidth
    for (frame in 0..<columns * (image.height / frameHeight)) {
        val fx = frame % columns * frameWidth
        val fy = frame / columns * frameHeight
        var meanX = 0.0
        var meanY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            meanX += pixel ushr 16 and 255
            meanY += pixel ushr 8 and 255
        }
        meanX /= frameWidth * frameHeight
        meanY /= frameWidth * frameHeight
        var radiusSquared = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            val nx = (pixel ushr 16 and 255) - meanX
            val ny = (pixel ushr 8 and 255) - meanY
            radiusSquared = maxOf(radiusSquared, nx * nx + ny * ny)
        }
        if (radiusSquared < 1.0) {
            // Flat water has zero ripple variance: keep exact neutral (128, 128) without error-diffusion chatter.
            for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
                val pixel = image.getPixel(x, y)
                image.setPixel(x, y, (pixel and 0xFF0000FF.toInt()) or (128 shl 16) or (128 shl 8))
            }
            continue
        }
        // Leave room for quantization; even steep maps must decode inside the unit disk.
        val scale = if (radiusSquared > 126.0 * 126.0) 126.0 / sqrt(radiusSquared) else 1.0
        var errorX = 0.0
        var errorY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            val nx = 127.5 + ((pixel ushr 16 and 255) - meanX) * scale + errorX
            val ny = 127.5 + ((pixel ushr 8 and 255) - meanY) * scale + errorY
            val r = nx.roundToInt()
            val g = ny.roundToInt()
            // Carry rounding error so small mips cannot regain a frame-dependent mean slope.
            errorX = nx - r
            errorY = ny - g
            image.setPixel(x, y, (pixel and 0xFF0000FF.toInt()) or (r shl 16) or (g shl 8))
        }
    }
}

/** Owns engine-format atlases. LabPBR channel layouts stop at reload-time translation here. */
object PbrMaterialAtlases {
    private const val SETTINGS_BYTES = 16
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val materials = PbrAtlas(Lumina.id("textures/atlas/materials"))
    @Volatile private var emissionAtlas = EmissionAtlas.EMPTY
    @JvmStatic var alphaMask: AtlasAlphaMask
        get() = AtlasAlphaMask.current
        private set(value) { AtlasAlphaMask.current = value }
    private val waterBounds = ArrayList<FloatArray>()
    var settingsBuffer: GpuBuffer? = null
        private set
    private var uploadedTransparentIor = Float.NaN
    private var uploadedDynamicTracing = Float.NaN
    private var uploadedMipBias = Float.NaN

    fun isWater(u: Float, v: Float): Boolean {
        for (i in 0..<waterBounds.size) {
            val b = waterBounds[i]
            if (u >= b[0] && u <= b[2] && v >= b[1] && v <= b[3]) return true
        }
        return false
    }

    /** Called before opening the raster pass; GPU copies preserve ordering with earlier draws. */
    fun updateSettings(
        transparentIor: Float,
        dynamicTracing: Boolean = LuminaConfig.dynamicGeometryTracing, mipBias: Float = 0f,
    ) {
        val buffer = settingsBuffer ?: RenderSystem.getDevice().createBuffer(
            { "Lumina material settings" }, GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST, SETTINGS_BYTES.toLong()
        ).also { settingsBuffer = it }
        val dynamicFlag = if (dynamicTracing) 1f else 0f
        if (uploadedTransparentIor == transparentIor &&
            uploadedDynamicTracing == dynamicFlag && uploadedMipBias == mipBias) return
        MemoryStack.stackPush().use { stack ->
            val data = Std140Builder.onStack(stack, SETTINGS_BYTES).putVec4(0f, transparentIor, dynamicFlag, mipBias).get()
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(), data)
        }
        uploadedTransparentIor = transparentIor
        uploadedDynamicTracing = dynamicFlag
        uploadedMipBias = mipBias
    }

    val textureView: GpuTextureView? get() = materials.textureView

    @JvmStatic
    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        // RenderPearl's OpenGL backend has no array textures. Unsupported backends use vanilla rendering.
        if (VulkanContextRegistry.getCurrent() == null) {
            close()
            return
        }
        val normalRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val specularRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val propertyRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val animations = HashMap<Identifier, AnimationMetadataSection>()
        val emissionPixels = ByteArray(blocks.width() * blocks.height())
        waterBounds.clear()

        for ((id, baseSprite) in blocks.regions()) {
            if (id.namespace == "minecraft" && (id.path.contains("water_still") || id.path.contains("water_flow"))) {
                waterBounds.add(floatArrayOf(baseSprite.u0, baseSprite.v0, baseSprite.u1, baseSprite.v1))
            }
            val translated = runCatching { translateSprite(resources, id, baseSprite) }
                .onFailure { logger.warn("Unable to translate PBR sprite {}; using unmaterialled defaults", id, it) }
                .getOrElse { defaultSprite(id, baseSprite.contents().width(), baseSprite.contents().height()) }
            val padding = (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt()
            normalRegions[id] = sprite(materials.location(), translated.normalAo, blocks, baseSprite, padding)
            specularRegions[id] = sprite(materials.location(), translated.specularRoughness, blocks, baseSprite, padding)
            propertyRegions[id] = sprite(materials.location(), translated.properties, blocks, baseSprite, padding)
            translated.animation?.let { animations[id] = it }
            copyEmission(translated, baseSprite, blocks.width(), blocks.height(), emissionPixels)
        }

        // Layer order matches sampler2DArray coordinates in material.glsl and bsdf.glsl.
        val layers = listOf(normalRegions, specularRegions, propertyRegions)
        var generated = false
        try {
            for ((layer, regions) in layers.withIndex()) regions.values.forEach {
                generateMaterialMips(it.contents(), blocks.mipLevel(),
                    if (layer == 0) MaterialMip.NORMAL_AO else MaterialMip.LINEAR)
            }
            generated = true
        } finally {
            if (!generated) layers.forEach { regions -> regions.values.forEach { it.close() } }
        }
        materials.upload(blocks, layers, animations)
        emissionAtlas = EmissionAtlas(blocks.width(), blocks.height(), emissionPixels)
        alphaMask = AtlasAlphaMask.build(blocks)
        val normalAnimated = normalRegions.values.count { it.isAnimated }
        val specularAnimated = specularRegions.values.count { it.isAnimated }
        val propertiesAnimated = propertyRegions.values.count { it.isAnimated }
        logger.info(
            "Translated {} block sprites into Lumina material atlases: normalAo ({} static, {} animated), specularRoughness ({} static, {} animated), properties ({} static, {} animated)",
            blocks.regions().size,
            blocks.regions().size - normalAnimated, normalAnimated,
            blocks.regions().size - specularAnimated, specularAnimated,
            blocks.regions().size - propertiesAnimated, propertiesAnimated,
        )
    }

    @JvmStatic
    fun tick() {
        if (java.lang.Boolean.getBoolean("lumina.profile.skipAtlasAnimation")) return
        materials.tick()
    }

    @JvmStatic
    fun close() {
        settingsBuffer?.close()
        settingsBuffer = null
        uploadedTransparentIor = Float.NaN
        materials.close()
        emissionAtlas = EmissionAtlas.EMPTY
        alphaMask = AtlasAlphaMask.EMPTY
        waterBounds.clear()
    }

    /** The quad's sprite has LabPBR emission, which glows whatever the block's light level. */
    fun emissionMapped(uvs: FloatArray): Boolean =
        emissionAtlas.sample((uvs[0] + uvs[4]) * 0.5f, (uvs[1] + uvs[5]) * 0.5f) >= 128

    /** Mean alpha x emission weight over a quad, one sample per covered texel (capped at 16 x 16). */
    fun emissiveCoverage(uvs: FloatArray): Float {
        val atlas = emissionAtlas
        if (atlas.width == 0) return 0f
        fun texels(a: Int, b: Int) = maxOf(abs(uvs[b * 2] - uvs[a * 2]) * atlas.width,
            abs(uvs[b * 2 + 1] - uvs[a * 2 + 1]) * atlas.height)
        val ns = ceil(texels(0, 1)).toInt().coerceIn(1, 16)
        val nt = ceil(texels(0, 3)).toInt().coerceIn(1, 16)
        var sum = 0
        for (j in 0..<nt) for (i in 0..<ns) {
            val s = (i + 0.5f) / ns
            val t = (j + 0.5f) / nt
            // Bilinear over the quad's corners 0, 1, 2, 3.
            val u = (uvs[0] + (uvs[2] - uvs[0]) * s) * (1f - t) + (uvs[6] + (uvs[4] - uvs[6]) * s) * t
            val v = (uvs[1] + (uvs[3] - uvs[1]) * s) * (1f - t) + (uvs[7] + (uvs[5] - uvs[7]) * s) * t
            sum += atlas.sample(u, v) and 127
        }
        return sum / (127f * ns * nt)
    }

    private fun areAllFramesIdentical(
        image: NativeImage,
        frameWidth: Int,
        frameHeight: Int,
        frameCount: Int,
    ): Boolean {
        if (frameCount <= 1) return true
        for (frame in 1 until frameCount) {
            val yOffset = frame * frameHeight
            for (y in 0 until frameHeight) {
                for (x in 0 until frameWidth) {
                    if (image.getPixel(x, yOffset + y) != image.getPixel(x, y)) {
                        return false
                    }
                }
            }
        }
        return true
    }

    private fun translateSprite(
        resources: ResourceManager,
        id: Identifier,
        baseSprite: TextureAtlasSprite,
    ): TranslatedSprite {
        val frameWidth = baseSprite.contents().width()
        val frameHeight = baseSprite.contents().height()
        val original = (baseSprite.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`()

        val width: Int
        val height: Int
        val basePixels: IntArray
        val normalImage: NativeImage
        if (original != null) {
            width = original.width
            height = original.height
            basePixels = IntArray(width * height) { index -> original.getPixel(index % width, index / width) }
            normalImage = NativeImage(width, height, true)
        } else {
            val resource = resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)
            val img = resource?.let { res ->
                runCatching { res.open().use(NativeImage::read) }.getOrNull()
            } ?: NativeImage(frameWidth, frameHeight, true)
            width = img.width
            height = img.height
            basePixels = IntArray(width * height) { index -> img.getPixel(index % width, index / width) }
            normalImage = img
        }

        val frameCount = if (frameHeight > 0) height / frameHeight else 1
        val specularImage = NativeImage(width, height, true)
        val propertiesImage = NativeImage(width, height, true)
        val images = arrayOf(normalImage, specularImage, propertiesImage)

        val animMetadata = runCatching {
            val fileId = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)
            resources.getResource(fileId).orElse(null)?.metadata()?.getSection(AnimationMetadataSection.TYPE)?.orElse(null)
        }.getOrNull()

        val nonInterpolatedAnim = if (animMetadata != null && animMetadata.interpolatedFrames()) {
            AnimationMetadataSection(
                animMetadata.frames(),
                animMetadata.frameWidth(),
                animMetadata.frameHeight(),
                animMetadata.defaultFrameTime(),
                false, // Step 3: eliminate inter-frame interpolation for PBR materials
            )
        } else {
            animMetadata
        }

        var maxEmission = 0
        val pbrWeights = FloatArray(basePixels.size)
        val vanillaWeights = FloatArray(basePixels.size)
        val normalSource = loadCompanion(resources, id, "_n", width, height, frameWidth, frameHeight)
        val specularSource = loadCompanion(resources, id, "_s", width, height, frameWidth, frameHeight)
        val isWater = id.namespace == "minecraft" && (id.path.contains("water_still") || id.path.contains("water_flow"))

        val defaultSss = if (specularSource == null && isFoliageSprite(id)) 0.40f else 0f
        val isTranslucent = isWater || id.path.contains("glass") || id.path.contains("ice")

        try {
            for (index in basePixels.indices) {
                val x = index % width
                val y = index / width
                val rawSample = LabPbr13Adapter.translate(
                    LabPbr13Sample(
                        baseColor = linearRgb(basePixels[index]),
                        normalTexel = normalSource?.rgba8(x, y),
                        specularTexel = specularSource?.rgba8(x, y),
                    )
                )
                val sample = when {
                    isWater -> rawSample.copy(ior = 1.333f, transmissionWeight = 1f, diffuseWeight = 0f, subsurface = 0f)
                    defaultSss > 0f -> rawSample.copy(subsurface = defaultSss)
                    else -> rawSample
                }
                images[0].setPixel(x, y, normalAoPixel(sample))
                images[1].setPixel(x, y, specularRoughnessPixel(sample))
                images[2].setPixel(x, y, propertiesPixel(sample, isTranslucent))
                maxEmission = maxOf(maxEmission, byte(sample.emissionStrength))
                pbrWeights[index] = sample.emissionStrength
                vanillaWeights[index] = vanillaEmissionWeight(basePixels[index])
            }
            if (maxEmission > 0) markEmissionMapped(images[2])
            else for (index in basePixels.indices) {
                val x = index % width
                val y = index / width
                val pixel = images[2].getPixel(x, y)
                images[2].setPixel(x, y, (pixel and 0xFFFF00FF.toInt()) or (byte(vanillaWeights[index]) shl 8))
            }
        } finally {
            normalSource?.close()
            specularSource?.close()
        }

        val mapped = maxEmission > 0
        val weights = if (mapped) pbrWeights else vanillaWeights
        // CPU copy of frame 0: bit 7 LabPBR-mapped, bits 0-6 alpha x emission weight.
        val emission = ByteArray(frameWidth * frameHeight) { index ->
            val source = index % frameWidth + index / frameWidth * width
            ((weights[source] * (basePixels[source] ushr 24) / 255f * 127f).roundToInt() or
                if (mapped) 128 else 0).toByte()
        }

        val outputs = Array(3) { i ->
            val img = images[i]
            val isStatic = areAllFramesIdentical(img, frameWidth, frameHeight, frameCount)
            if (isStatic && frameCount > 1) {
                // Step 2: Identical frames collapsed to a single static frame without animation metadata
                val staticImage = NativeImage(frameWidth, frameHeight, true)
                for (y in 0 until frameHeight) {
                    for (x in 0 until frameWidth) {
                        staticImage.setPixel(x, y, img.getPixel(x, y))
                    }
                }
                img.close()
                SpriteContents(id, FrameSize(frameWidth, frameHeight), staticImage)
            } else if (frameCount > 1 && nonInterpolatedAnim != null) {
                // Step 3: Genuinely animated sprite with inter-frame interpolation disabled
                SpriteContents(
                    id,
                    FrameSize(frameWidth, frameHeight),
                    img,
                    Optional.of(nonInterpolatedAnim),
                    emptyList(),
                    Optional.empty(),
                )
            } else {
                // Single-frame static sprite
                SpriteContents(id, FrameSize(frameWidth, frameHeight), img)
            }
        }

        return TranslatedSprite(outputs[0], outputs[1], outputs[2], emission, nonInterpolatedAnim)
    }

    private fun loadCompanion(
        resources: ResourceManager,
        id: Identifier,
        suffix: String,
        width: Int,
        height: Int,
        frameWidth: Int,
        frameHeight: Int,
    ): NativeImage? {
        val file = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id.withSuffix(suffix))
        val resource = resources.getResource(file).orElse(null) ?: return null
        val image = resource.open().use(NativeImage::read)
        if (image.width == width && image.height == height) return image
        if (
            frameWidth % image.width == 0 && frameHeight % image.height == 0 &&
            width % frameWidth == 0 && height % frameHeight == 0
        ) {
            val repeated = NativeImage(width, height, true)
            for (y in 0..<height) for (x in 0..<width) {
                val frameX = x % frameWidth
                val frameY = y % frameHeight
                repeated.setPixel(
                    x,
                    y,
                    image.getPixel(frameX * image.width / frameWidth, frameY * image.height / frameHeight),
                )
            }
            image.close()
            return repeated
        }
        logger.warn("Ignoring LabPBR texture {}: expected {}x{}, got {}x{}", file, width, height, image.width, image.height)
        image.close()
        return null
    }

    private fun defaultSprite(id: Identifier, width: Int, height: Int): TranslatedSprite {
        fun image(pixel: Int) = NativeImage(width, height, true).also { output ->
            for (y in 0..<height) for (x in 0..<width) output.setPixel(x, y, pixel)
        }
        return TranslatedSprite(
            SpriteContents(id, FrameSize(width, height), image(argb(255, 128, 128, 255))),
            SpriteContents(id, FrameSize(width, height), image(argb(255, 0, 0, 255))),
            SpriteContents(
                id,
                FrameSize(width, height),
                image(argb(packMaterialIor(1.5f, false), 255, 0, 255)),
            ),
            ByteArray(0),
        )
    }

    private fun sprite(
        atlas: Identifier,
        contents: SpriteContents,
        blocks: SpriteLoader.Preparations,
        base: TextureAtlasSprite,
        padding: Int,
    ): TextureAtlasSprite = TextureAtlasSpriteInvoker.`lumina$create`(
        atlas, contents, blocks.width(), blocks.height(), base.x, base.y, padding
    )

    private fun generateMaterialMips(contents: SpriteContents, maxLevel: Int, kind: MaterialMip) {
        val levels = arrayOfNulls<NativeImage>(maxLevel + 1)
        levels[0] = (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
        val id = contents.name()
        val water = kind == MaterialMip.NORMAL_AO && id.namespace == "minecraft" &&
            (id.path.contains("water_still") || id.path.contains("water_flow"))
        if (water) centerWaterNormalFrames(requireNotNull(levels[0]), contents.width(), contents.height())
        for (level in 1..maxLevel) {
            val source = requireNotNull(levels[level - 1])
            val output = NativeImage(source.width shr 1, source.height shr 1, true)
            for (y in 0..<output.height) for (x in 0..<output.width) {
                val pixels = IntArray(4) { sample ->
                    source.getPixel(x * 2 + sample.and(1), y * 2 + sample.shr(1))
                }
                output.setPixel(x, y, materialMipPixel(pixels, kind))
            }
            // Vector-normalized mip averages can introduce a new DC slope; center every level.
            if (water) centerWaterNormalFrames(output, contents.width() shr level, contents.height() shr level)
            levels[level] = output
        }
        contents.`lumina$setMipLevels`(levels.requireNoNulls())
    }

    private fun NativeImage.rgba8(x: Int, y: Int): Rgba8 {
        val pixel = getPixel(x, y)
        return Rgba8(pixel shr 16 and 255, pixel shr 8 and 255, pixel and 255, pixel ushr 24)
    }

    private fun linearRgb(pixel: Int) = Rgb(
        srgb(pixel shr 16 and 255),
        srgb(pixel shr 8 and 255),
        srgb(pixel and 255),
    )

    private fun normalAoPixel(sample: CanonicalMaterialSample) = argb(
        byte(sample.ambientOcclusion),
        byte(sample.tangentNormal.r * 0.5f + 0.5f),
        byte(sample.tangentNormal.g * 0.5f + 0.5f),
        byte(sample.height), // RG: canonical normal XY, B: height, A: AO; reconstruct positive normal Z.
    )

    private fun specularRoughnessPixel(sample: CanonicalMaterialSample) = argb(
        byte(sample.linearRoughness),
        byte(sample.specularF0.r),
        byte(sample.specularF0.g),
        byte(sample.specularF0.b),
    )

    internal fun isFoliageSprite(id: Identifier): Boolean {
        if (id.namespace != "minecraft") return false
        val path = id.path
        if (path.contains("grass_block")) return false
        val keywords = arrayOf(
            "leaves", "short_grass", "tall_grass", "fern", "large_fern", "seagrass", "kelp",
            "sapling", "vine", "lily_pad", "moss_carpet", "pink_petals", "spore_blossom",
            "bamboo", "sugar_cane", "roots", "sprouts", "wheat", "carrots", "potatoes",
            "beetroots", "sweet_berry_bush", "cave_vines", "glow_lichen", "hanging_roots",
            "big_dripleaf", "small_dripleaf", "azalea", "propagule", "pitcher_crop",
            "torchflower", "dandelion", "poppy", "blue_orchid", "allium", "azure_bluet",
            "tulip", "oxeye_daisy", "cornflower", "lily_of_the_valley", "wither_rose",
            "sunflower", "lilac", "rose_bush", "peony", "pitcher_plant", "dead_bush"
        )
        return keywords.any { path.contains(it) }
    }

    private fun propertiesPixel(sample: CanonicalMaterialSample, isTranslucent: Boolean = false) = argb(
        packMaterialIor(sample.ior, false),
        byte(sample.diffuseWeight),
        byte(sample.emissionStrength),
        byte(if (isTranslucent || sample.ior < 1.38f) sample.transmissionWeight else sample.subsurface),
    )

    /** CPU emission atlas for capture-time admission and flux; shaders evaluate radiance from the GPU atlas. */
    private fun copyEmission(
        translated: TranslatedSprite,
        base: TextureAtlasSprite,
        atlasWidth: Int,
        atlasHeight: Int,
        destination: ByteArray,
    ) {
        if (translated.emission.isEmpty()) return
        val frameWidth = base.contents().width()
        val frameHeight = base.contents().height()
        val x0 = (base.u0 * atlasWidth).roundToInt()
        val y0 = (base.v0 * atlasHeight).roundToInt()
        for (y in 0..<frameHeight) for (x in 0..<frameWidth) {
            val destinationX = x0 + x
            val destinationY = y0 + y
            if (destinationX in 0..<atlasWidth && destinationY in 0..<atlasHeight) {
                destination[destinationX + destinationY * atlasWidth] = translated.emission[x + y * frameWidth]
            }
        }
    }

    private fun markEmissionMapped(image: NativeImage) {
        for (y in 0..<image.height) for (x in 0..<image.width) {
            image.setPixel(x, y, image.getPixel(x, y) or (128 shl 24))
        }
    }

    private fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    private fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b

    private data class TranslatedSprite(
        val normalAo: SpriteContents,
        val specularRoughness: SpriteContents,
        val properties: SpriteContents,
        /** Frame 0, see [translateSprite]; empty when nothing emits. */
        val emission: ByteArray,
        val animation: AnimationMetadataSection? = null,
    )

    private data class EmissionAtlas(val width: Int, val height: Int, val pixels: ByteArray) {
        fun sample(u: Float, v: Float): Int {
            if (width == 0 || height == 0) return 0
            val x = (u * width).toInt().coerceIn(0, width - 1)
            val y = (v * height).toInt().coerceIn(0, height - 1)
            return pixels[x + y * width].toInt() and 0xFF
        }

        companion object { val EMPTY = EmissionAtlas(0, 0, ByteArray(0)) }
    }
}
