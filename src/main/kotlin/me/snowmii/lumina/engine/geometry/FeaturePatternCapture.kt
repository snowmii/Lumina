package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.model.Model
import net.minecraft.client.model.`object`.banner.BannerFlagModel
import net.minecraft.client.model.`object`.equipment.ShieldModel
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import org.joml.Matrix4f

internal data class FeatureTextureLayer(
    val textureIndex: Int, val u0: Float, val v0: Float, val u1: Float, val v1: Float, val tint: Int,
)

internal data class FeatureTextureLayers(val substrate: FeatureTextureLayer?, val masks: List<FeatureTextureLayer>) {
    val count: Int get() = masks.size + if (substrate == null) 0 else 1
}

internal class FeaturePatternCapture(private val textureIndex: (RenderType) -> Int?) {
    private data class SurfaceKey(val model: Model<*>, val state: Any?, val pose: Matrix4f)

    private class Surface(var submit: ModelFeatureRenderer.Submit<*>) {
        var substrate: FeatureTextureLayer? = null
        val masks = ArrayList<FeatureTextureLayer>()
    }

    private val surfaces = LinkedHashMap<SurfaceKey, Surface>()
    private val pose = PoseStack()

    fun collect(submit: ModelFeatureRenderer.Submit<*>): Boolean {
        val type = submit.renderType()
        val pipeline = type.pipeline()
        val model = submit.model()
        val mask = pipeline === RenderPipelines.BANNER_PATTERN
        val substrate = pipeline === RenderPipelines.ENTITY_SOLID && (model is BannerFlagModel || model is ShieldModel)
        val sprite = if ((mask || substrate) && submit.sheetedDecalPose() == null) {
            submit.uvMapping() as? TextureAtlasSprite
        } else null
        val index = sprite?.let { textureIndex(type) }
        if (sprite == null || index == null) return false
        val layer = FeatureTextureLayer(index, sprite.u0, sprite.v0, sprite.u1, sprite.v1, submit.tintedColor())
        val key = SurfaceKey(model, submit.state(), submit.pose().pose())
        val surface = surfaces.getOrPut(key) { Surface(submit) }
        if (mask) {
            surface.masks.add(layer)
        } else {
            surface.substrate = layer
            surface.submit = submit
        }
        return true
    }

    fun emit(sink: DirectFeatureSink) {
        for (surface in surfaces.values) {
            val substrate = surface.substrate
            val firstLayer = substrate ?: surface.masks.first()
            val layers = if (surface.masks.isEmpty()) null else FeatureTextureLayers(substrate, surface.masks.toList())
            val material = FeatureMaterial(firstLayer.textureIndex, cutout = substrate == null, layers = layers)
            render(surface.submit, sink, material)
        }
    }

    fun clear() = surfaces.clear()

    private fun <S : Any> render(
        submit: ModelFeatureRenderer.Submit<S>, sink: DirectFeatureSink, material: FeatureMaterial,
    ) {
        pose.last().set(submit.pose())
        val model = submit.model()
        val consumer = sink.select(material)
        model.setupAnim(submit.state())
        if (material.layers == null) {
            model.renderToBuffer(pose, requireNotNull(submit.uvMapping()).wrap(consumer),
                submit.lightCoords(), submit.overlayCoords(), submit.tintedColor())
        } else {
            model.renderToBuffer(pose, consumer, submit.lightCoords(), submit.overlayCoords(), -1)
        }
    }
}
