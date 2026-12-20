package me.snowmii.lumina.engine.accel.features

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.vertex.PoseStack
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import net.minecraft.client.model.Model
import net.minecraft.client.model.`object`.banner.BannerFlagModel
import net.minecraft.client.model.`object`.equipment.ShieldModel
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.UvMapping
import net.minecraft.resources.Identifier
import org.joml.Matrix4f
import java.util.WeakHashMap
import kotlin.math.roundToInt

internal data class FeaturePatternLayerKey(
    val sprite: Identifier, val u0: Float, val v0: Float, val u1: Float, val v1: Float, val tint: Int,
)

internal data class FeaturePatternKey(val substrate: FeaturePatternLayerKey?, val masks: List<FeaturePatternLayerKey>)

internal class FeaturePatternLayer(val sprite: TextureAtlasSprite, val textureIndex: Int, val tint: Int) {
    fun key() = FeaturePatternLayerKey(sprite.contents().name(), sprite.u0, sprite.v0, sprite.u1, sprite.v1, tint)
}

private const val INV_CHANNEL_SQ = 1f / (255f * 255f)

internal fun spriteImage(contents: SpriteContents): NativeImage? = (contents as? SpriteContentsAccessor)?.`lumina$getOriginalImage`()

internal typealias PatternImage = Pair<Pair<Int, Int>, ByteArray>

private val spritePixelCache = WeakHashMap<NativeImage, IntArray>()

private fun cachedPixelsABGR(image: NativeImage): IntArray =
    spritePixelCache.getOrPut(image) { image.pixelsABGR }

internal fun snapshotFeaturePattern(
    substrate: FeaturePatternLayer?, masks: List<FeaturePatternLayer>, imageOf: (SpriteContents) -> NativeImage? = ::spriteImage,
): (() -> PatternImage)? {
    val ordered = buildList(masks.size + 1) {
        if (substrate != null) add(substrate to true)
        for (mask in masks) add(mask to false)
    }
    if (ordered.isEmpty()) return null
    var width = 0; var height = 0
    val pixels = arrayOfNulls<IntArray>(ordered.size)
    val strides = IntArray(ordered.size); val widths = IntArray(ordered.size); val heights = IntArray(ordered.size)
    for (i in ordered.indices) {
        val contents = ordered[i].first.sprite.contents()
        val image = imageOf(contents) ?: return null
        val w = contents.width().coerceAtMost(image.width)
        val h = contents.height().coerceAtMost(image.height)
        if (w <= 0 || h <= 0) return null
        pixels[i] = cachedPixelsABGR(image); strides[i] = image.width; widths[i] = w; heights[i] = h
        if (w > width) width = w; if (h > height) height = h
    }
    val tints = IntArray(ordered.size) { ordered[it].first.tint }
    val substrates = BooleanArray(ordered.size) { ordered[it].second }
    return {
        val rgba = ByteArray(width * height * 4)
        var out = 0
        for (y in 0..<height) for (x in 0..<width) {
            var r = 0f; var g = 0f; var b = 0f; var a = 0f
            for (i in ordered.indices) {
                val abgr = pixels[i]!![((y * heights[i]) / height) * strides[i] + (x * widths[i]) / width]
                val tint = tints[i]
                val alpha = if (substrates[i]) 1f else (abgr ushr 24) * (tint ushr 24) * INV_CHANNEL_SQ
                r += ((abgr and 255) * ((tint shr 16) and 255) * INV_CHANNEL_SQ - r) * alpha
                g += (((abgr shr 8) and 255) * ((tint shr 8) and 255) * INV_CHANNEL_SQ - g) * alpha
                b += (((abgr shr 16) and 255) * (tint and 255) * INV_CHANNEL_SQ - b) * alpha
                a += (1f - a) * alpha
            }
            if (a > 0f) {
                rgba[out++] = ((r / a).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                rgba[out++] = ((g / a).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                rgba[out++] = ((b / a).coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                rgba[out++] = (a.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
            } else out += 4
        }
        (width to height) to rgba
    }
}

internal class FeaturePatternCapture(
    private val textureIndex: (RenderType) -> Int?,
    private val compositeTexture: (FeaturePatternKey, () -> (() -> PatternImage)?) -> Int?,
    private val imageOf: (SpriteContents) -> NativeImage? = ::spriteImage,
) {
    private data class SurfaceKey(val model: Model<*>, val state: Any?, val pose: Matrix4f)
    private class Surface(
        var pose: PoseStack.Pose, val model: Model<*>, val state: Any?,
        var lightCoords: Int, var overlayCoords: Int, var tintedColor: Int, var uvMapping: UvMapping?,
    ) {
        var substrate: FeaturePatternLayer? = null
        val masks = ArrayList<FeaturePatternLayer>()
    }

    private val surfaces = LinkedHashMap<SurfaceKey, Surface>()
    private val pose = PoseStack()
    val isEmpty: Boolean get() = surfaces.isEmpty()

    fun collect(
        model: Model<*>, state: Any?, pose: PoseStack.Pose, type: RenderType,
        light: Int, overlay: Int, tint: Int, uvMapping: UvMapping?,
    ): Boolean {
        val pipeline = type.pipeline()
        val mask = pipeline === RenderPipelines.BANNER_PATTERN
        val substrate = !mask && pipeline === RenderPipelines.ENTITY_SOLID && (model is BannerFlagModel || model is ShieldModel)
        if (!mask && !substrate) return false
        val sprite = uvMapping as? TextureAtlasSprite ?: return false
        val index = textureIndex(type) ?: return false
        val layer = FeaturePatternLayer(sprite, index, tint)
        val existing = surfaces[SurfaceKey(model, state, pose.pose())]
        val surface = if (existing != null) {
            existing
        } else {
            val copied = pose.copy()
            Surface(copied, model, state, light, overlay, tint, uvMapping).also {
                surfaces[SurfaceKey(model, state, copied.pose())] = it
            }
        }
        if (mask) surface.masks.add(layer) else {
            surface.substrate = layer
            if (existing != null) surface.pose = pose.copy()
            surface.lightCoords = light; surface.overlayCoords = overlay
            surface.tintedColor = tint; surface.uvMapping = uvMapping
        }
        return true
    }

    @Suppress("UNCHECKED_CAST")
    fun emit(sink: DirectFeatureSink) {
        for (surface in surfaces.values) {
            val substrate = surface.substrate
            val firstLayer = substrate ?: surface.masks.first()
            val composited = if (surface.masks.isEmpty()) null else {
                compositeTexture(FeaturePatternKey(substrate?.key(), surface.masks.map(FeaturePatternLayer::key))) {
                    snapshotFeaturePattern(substrate, surface.masks, imageOf)
                }
            }
            val consumer = sink.select(FeatureMaterial(composited ?: firstLayer.textureIndex, cutout = substrate == null))
            val model = surface.model as Model<Any>
            pose.last().set(surface.pose)
            model.setupAnim(surface.state as Any)
            if (composited == null) {
                model.renderToBuffer(pose, requireNotNull(surface.uvMapping).wrap(consumer),
                    surface.lightCoords, surface.overlayCoords, surface.tintedColor)
            } else {
                model.renderToBuffer(pose, consumer, surface.lightCoords, surface.overlayCoords, -1)
            }
        }
    }

    fun clear() = surfaces.clear()
}
