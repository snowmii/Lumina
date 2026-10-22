package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.mixin.DynamicTextureAtlasAccessor
import me.snowmii.lumina.mixin.SpriteContentsAccessor
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.resources.Identifier
import java.io.IOException
import java.util.IdentityHashMap

/** Owned RGBA8 texels, sampled through a device address without descriptor indexing. */
internal class DynamicRayTexture(val words: IntArray)

internal class DynamicRayMaterial(
    val texture: DynamicRayTexture?,
    val u0: Float = 0f,
    val v0: Float = 0f,
    val uScale: Float = 1f,
    val vScale: Float = 1f,
)

/** Static skin/sprite snapshots live for a resource epoch; no file reads occur after the first use. */
internal object DynamicRayTextures {
    private var epoch = Long.MIN_VALUE
    private val textures = IdentityHashMap<AbstractTexture, DynamicRayMaterial?>()
    private val sprites = IdentityHashMap<TextureAtlasSprite, DynamicRayMaterial?>()
    private val lastSprites = IdentityHashMap<TextureAtlas, TextureAtlasSprite>()
    private val blockMaterial = DynamicRayMaterial(null)
    private var cachedBytes = 0L
    private var lastLocation: Identifier? = null
    private var lastAbstractTexture: AbstractTexture? = null
    private var lastResolvedMaterial: DynamicRayMaterial? = null
    private var lastIsNonAtlas: Boolean = false

    fun clear() {
        textures.clear()
        sprites.clear()
        lastSprites.clear()
        cachedBytes = 0
        epoch = GeometryStore.epoch()
        lastLocation = null
        lastAbstractTexture = null
        lastResolvedMaterial = null
        lastIsNonAtlas = false
    }

    fun invalidate() = clear()

    fun resolve(location: Identifier, u: Float, v: Float): DynamicRayMaterial? {
        if (epoch != GeometryStore.epoch()) clear()
        if (location == TextureAtlas.LOCATION_BLOCKS) return blockMaterial
        val isSameLocation = location === lastLocation || location == lastLocation
        if (isSameLocation && lastIsNonAtlas) return lastResolvedMaterial
        val texture = if (isSameLocation) lastAbstractTexture else {
            val mc = Minecraft.getInstance()
            val tex = mc.textureManager.getTexture(location)
            lastLocation = location
            lastAbstractTexture = tex
            lastIsNonAtlas = false
            lastResolvedMaterial = null
            tex
        }
        if (texture is TextureAtlas) {
            val previous = lastSprites[texture]
            val sprite = if (previous != null && contains(previous, u, v)) previous else
                (texture as DynamicTextureAtlasAccessor).`lumina$getSprites`().firstOrNull { contains(it, u, v) }
                    ?: return null
            lastSprites[texture] = sprite
            if (!sprites.containsKey(sprite)) {
                val contents = sprite.contents()
                // Animated sheets require the live frame/interpolation state; keep those effects forward for now.
                // For animated sprites in particles.png, snapshot frame 0.
                sprites[sprite] = if (sprite.isAnimated && location != TextureAtlas.LOCATION_PARTICLES) null else {
                    val image = (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
                    copy(image, contents.width(), contents.height())?.let {
                        DynamicRayMaterial(it, sprite.u0, sprite.v0, 1f / (sprite.u1 - sprite.u0), 1f / (sprite.v1 - sprite.v0))
                    }
                }
            }
            return sprites[sprite]
        }
        if (!textures.containsKey(texture)) {
            val mc = Minecraft.getInstance()
            val snapshot = if (texture is DynamicTexture) {
                val image = texture.pixels
                if (image.isClosed) null else copy(image, image.width, image.height)
            } else {
                try {
                    mc.resourceManager.getResource(location).orElse(null)?.open()?.use { stream ->
                        NativeImage.read(stream).use { copy(it, it.width, it.height) }
                    }
                } catch (_: IOException) {
                    null
                }
            }
            textures[texture] = snapshot?.let { DynamicRayMaterial(it) }
        }
        val material = textures[texture]
        lastIsNonAtlas = true
        lastResolvedMaterial = material
        return material
    }

    private fun contains(sprite: TextureAtlasSprite, u: Float, v: Float): Boolean =
        u >= sprite.u0 && u <= sprite.u1 && v >= sprite.v0 && v <= sprite.v1

    private fun copy(image: NativeImage, width: Int, height: Int): DynamicRayTexture? {
        val bytes = 8L + width.toLong() * height * 4L
        if (width <= 0 || height <= 0 || bytes > 4L * 1024 * 1024 || cachedBytes + bytes > 32L * 1024 * 1024) return null
        val words = IntArray(2 + width * height)
        words[0] = width
        words[1] = height
        for (y in 0..<height) for (x in 0..<width) {
            val argb = image.getPixel(x, y)
            words[2 + y * width + x] = (argb and -0x1000000) or
                ((argb ushr 16) and 255) or (argb and 0xFF00) or ((argb and 255) shl 16)
        }
        cachedBytes += bytes
        return DynamicRayTexture(words)
    }
}
