package me.snowmii.lumina.scene.features

import com.mojang.blaze3d.vertex.PoseStack
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import me.snowmii.lumina.materials.TextureMaterials
import me.snowmii.lumina.textures.CompositeTextureData
import net.minecraft.client.model.Model
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.ResourceManager
import kotlin.math.roundToInt

/** The layers vanilla draws on top of each other for one banner or shield, collected so they become one texture. */
internal class PatternedSurface(
    val model: Model<*>, val state: Any, val pose: PoseStack.Pose, val light: Int, val overlay: Int, val base: PatternLayer?,
) {
    val masks = ArrayList<PatternLayer>()

    fun matches(model: Model<*>, state: Any, pose: PoseStack.Pose) =
        this.model === model && this.state == state && this.pose.pose() == pose.pose()

    fun key(): Any = listOf(base?.key()) + masks.map(PatternLayer::key)

    /** Copies what the background thread needs; null when a sprite's pixels are gone. The cloth below gives the material. */
    fun composite(resources: ResourceManager): (() -> CompositeTextureData)? {
        val layers = listOfNotNull(base) + masks
        val cloth = layers.first().sprite.contents()
        val material = TextureMaterials.ofSprite(resources, cloth.name(), cloth.width(), cloth.height())
        val pixels = layers.map { (it.sprite.contents() as SpriteContentsAccessor).`lumina$getOriginalImage`()?.pixelsABGR ?: return null }
        val strides = layers.map { (it.sprite.contents() as SpriteContentsAccessor).`lumina$getOriginalImage`()!!.width }
        val widths = layers.map { it.sprite.contents().width() }
        val heights = layers.map { it.sprite.contents().height() }
        val hasBase = base != null
        return {
            val width = widths.max()
            val height = heights.max()
            val rgba = ByteArray(width * height * 4)
            val out = FloatArray(4)
            for (y in 0..<height) for (x in 0..<width) {
                out.fill(0f)
                for (i in layers.indices) {
                    val texel = pixels[i][y * heights[i] / height * strides[i] + x * widths[i] / width]
                    val tint = layers[i].tint
                    val alpha = if (hasBase && i == 0) 1f else channel(texel, 24) * channel(tint, 24)
                    for (c in 0..2) out[c] += (channel(texel, c * 8) * channel(tint, 16 - c * 8) - out[c]) * alpha
                    out[3] += (1f - out[3]) * alpha
                }
                if (out[3] > 0f) {
                    val o = (y * width + x) * 4
                    for (c in 0..2) rgba[o + c] = unorm8(out[c] / out[3])
                    rgba[o + 3] = unorm8(out[3])
                }
            }
            CompositeTextureData(width, height, rgba, material?.invoke().orEmpty())
        }
    }

    private fun channel(color: Int, shift: Int) = (color ushr shift and 0xFF) / 255f
    private fun unorm8(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
}

internal class PatternLayer(val sprite: TextureAtlasSprite, val material: FeatureMaterial, val tint: Int) {
    private data class Key(val sprite: Identifier, val u0: Float, val v0: Float, val tint: Int)

    fun key(): Any = Key(sprite.contents().name(), sprite.u0, sprite.v0, tint)
}
