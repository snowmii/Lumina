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
import me.snowmii.vklib.api.VulkanContextRegistry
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

/** Owns engine-format atlases. LabPBR channel layouts stop at reload-time translation here. */
object PbrMaterialAtlases {
    private const val SETTINGS_BYTES = 16
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val materials = PbrAtlas(Lumina.id("textures/atlas/materials"))
    @Volatile private var emissionAtlas = EmissionAtlas.EMPTY
    /** Immutable first-frame proposal snapshot; actual ray-hit emission remains authoritative. */
    @Volatile internal var surfaceEmissionAtlas = SurfaceEmissionAtlas.EMPTY
        private set
    @JvmStatic var alphaMask: AtlasAlphaMask
        get() = AtlasAlphaMask.current
        private set(value) { AtlasAlphaMask.current = value }
    private val waterBounds = ArrayList<FloatArray>()
    var settingsBuffer: GpuBuffer? = null
        private set
    private var uploadedDepthMultiplier = Float.NaN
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
        depthMultiplier: Float, transparentIor: Float,
        dynamicTracing: Boolean = LuminaConfig.dynamicGeometryTracing, mipBias: Float = 0f,
    ) {
        val buffer = settingsBuffer ?: RenderSystem.getDevice().createBuffer(
            { "Lumina material settings" }, GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST, SETTINGS_BYTES.toLong()
        ).also { settingsBuffer = it }
        val dynamicFlag = if (dynamicTracing) 1f else 0f
        if (uploadedDepthMultiplier == depthMultiplier && uploadedTransparentIor == transparentIor &&
            uploadedDynamicTracing == dynamicFlag && uploadedMipBias == mipBias) return
        MemoryStack.stackPush().use { stack ->
            val data = Std140Builder.onStack(stack, SETTINGS_BYTES).putVec4(depthMultiplier, transparentIor, dynamicFlag, mipBias).get()
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(), data)
        }
        uploadedDepthMultiplier = depthMultiplier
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
        val surfacePixels = ByteArray(emissionPixels.size)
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
            val image = (translated.properties as SpriteContentsAccessor).`lumina$getOriginalImage`()
            for (y in 0..<baseSprite.contents().height()) for (x in 0..<baseSprite.contents().width()) {
                val dx = (baseSprite.u0 * blocks.width()).roundToInt() + x
                val dy = (baseSprite.v0 * blocks.height()).roundToInt() + y
                if (dx in 0..<blocks.width() && dy in 0..<blocks.height()) {
                    surfacePixels[dx + dy * blocks.width()] = (image.getPixel(x, y) shr 8).toByte()
                }
            }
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
        surfaceEmissionAtlas = SurfaceEmissionAtlas(blocks.width(), blocks.height(), surfacePixels)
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
        uploadedDepthMultiplier = Float.NaN
        materials.close()
        emissionAtlas = EmissionAtlas.EMPTY
        surfaceEmissionAtlas = SurfaceEmissionAtlas.EMPTY
        alphaMask = AtlasAlphaMask.EMPTY
        waterBounds.clear()
    }

    /** Sprite-level maximum used only to admit triangles; shaders resolve actual emission per texel. */
    fun emissionCandidateStrength(uvs: FloatArray): Float {
        val atlas = emissionAtlas
        var result = 0
        for (vertex in 0..<uvs.size / 2) {
            result = maxOf(result, atlas.sample(uvs[vertex * 2], uvs[vertex * 2 + 1]))
        }
        if (uvs.size >= 6) {
            result = maxOf(
                result,
                atlas.sample(
                    (uvs[0] + uvs[2] + uvs[4]) / 3f,
                    (uvs[1] + uvs[3] + uvs[5]) / 3f,
                ),
            )
        }
        return result / 255f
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
        val normalSource = loadCompanion(resources, id, "_n", width, height, frameWidth, frameHeight)
        val specularSource = loadCompanion(resources, id, "_s", width, height, frameWidth, frameHeight)
        val isWater = id.namespace == "minecraft" && (id.path.contains("water_still") || id.path.contains("water_flow"))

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
                val sample = if (isWater) rawSample.copy(ior = 1.333f, transmissionWeight = 1f, diffuseWeight = 0f) else rawSample
                // ponytail: a one-texel raised rim seals atlas sprites and animation frames.
                // Carry explicit sprite bounds if relief must continue all the way to their edges.
                val rim = x % frameWidth == 0 || x % frameWidth == frameWidth - 1 ||
                    y % frameHeight == 0 || y % frameHeight == frameHeight - 1 || basePixels[index] ushr 24 < 255
                images[0].setPixel(x, y, normalAoPixel(if (rim) sample.copy(height = 1f) else sample))
                images[1].setPixel(x, y, specularRoughnessPixel(sample))
                images[2].setPixel(x, y, propertiesPixel(sample))
                maxEmission = maxOf(maxEmission, byte(sample.emissionStrength))
            }
            if (maxEmission > 0) markEmissionMapped(images[2])
        } finally {
            normalSource?.close()
            specularSource?.close()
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

        return TranslatedSprite(outputs[0], outputs[1], outputs[2], maxEmission, nonInterpolatedAnim)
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
            0,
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
        for (level in 1..maxLevel) {
            val source = requireNotNull(levels[level - 1])
            val output = NativeImage(source.width shr 1, source.height shr 1, true)
            for (y in 0..<output.height) for (x in 0..<output.width) {
                val pixels = IntArray(4) { sample ->
                    source.getPixel(x * 2 + sample.and(1), y * 2 + sample.shr(1))
                }
                output.setPixel(x, y, materialMipPixel(pixels, kind))
            }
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

    private fun srgb(channel: Int): Float {
        val value = channel / 255f
        return if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
    }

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

    private fun propertiesPixel(sample: CanonicalMaterialSample) = argb(
        packMaterialIor(sample.ior, false),
        byte(sample.diffuseWeight),
        byte(sample.emissionStrength),
        byte(sample.transmissionWeight),
    )

    /** Mark whole sprite as a candidate; this atlas must never drive final radiance. */
    private fun copyEmission(
        translated: TranslatedSprite,
        base: TextureAtlasSprite,
        atlasWidth: Int,
        atlasHeight: Int,
        destination: ByteArray,
    ) {
        if (translated.maxEmission == 0) return
        val frameWidth = base.contents().width()
        val frameHeight = base.contents().height()
        val x0 = (base.u0 * atlasWidth).roundToInt()
        val y0 = (base.v0 * atlasHeight).roundToInt()
        for (y in 0..<frameHeight) for (x in 0..<frameWidth) {
            val destinationX = x0 + x
            val destinationY = y0 + y
            if (destinationX in 0..<atlasWidth && destinationY in 0..<atlasHeight) {
                destination[destinationX + destinationY * atlasWidth] = translated.maxEmission.toByte()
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
        val maxEmission: Int,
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
