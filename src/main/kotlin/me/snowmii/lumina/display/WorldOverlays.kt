package me.snowmii.lumina.display

import com.mojang.blaze3d.ProjectionType
import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import net.minecraft.client.renderer.SubmitNodeStorage
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.gizmos.SimpleGizmoCollector
import net.minecraft.util.Util
import java.util.Optional
import java.util.OptionalDouble
import java.util.function.BiConsumer
import java.util.function.BiPredicate
import java.util.function.BooleanSupplier

object WorldOverlays {
    private const val REVERSED_Z_FAR_DEPTH = 0.0

    @JvmStatic
    fun submitGizmos(
        gizmos: SimpleGizmoCollector,
        storage: SubmitNodeStorage,
        camera: CameraRenderState,
    ): Boolean {
        val standard = DrawableGizmoPrimitives()
        val onTop = DrawableGizmoPrimitives()
        val now = Util.getMillis()
        for (gizmo in gizmos.drainGizmos()) {
            gizmo.gizmo().emit(if (gizmo.isAlwaysOnTop) onTop else standard, gizmo.getAlphaMultiplier(now))
        }
        standard.submit(storage, camera, false)
        onTop.submit(storage, camera, true)
        return !onTop.isEmpty
    }

    @JvmStatic
    fun draw(
        frame: FeatureRenderDispatcher.PreparedFrame,
        target: RenderTarget,
        camera: CameraRenderState,
        fog: GpuBufferSlice,
        projection: GpuBufferSlice?,
        hasOnTopGizmos: Boolean,
        copyOverlayDepth: BooleanSupplier,
        renderNativeSeeThrough: BiPredicate<RenderTarget, FeatureRenderDispatcher.PreparedFrame>?,
        executeSeeThrough: BiConsumer<FeatureRenderDispatcher.PreparedFrame, RenderTarget>,
    ) {
        frame.use {
            val colorView = target.colorTextureView ?: return
            val depthView = target.depthTextureView ?: return
            if (!copyOverlayDepth.asBoolean) return
            val view = RenderSystem.getModelViewStack()
            val previousFog = RenderSystem.getShaderFog()
            val previousProjection = RenderSystem.getProjectionMatrixBuffer()
            val previousProjectionType = RenderSystem.getProjectionType()
            view.pushMatrix().mul(camera.viewRotationMatrix)
            RenderSystem.setShaderFog(fog)
            if (projection != null) RenderSystem.setProjectionMatrix(projection, ProjectionType.PERSPECTIVE)
            try {
                val encoder = RenderSystem.getDevice().createCommandEncoder()
                val descriptor = RenderPassDescriptor.builder { "Lumina world overlays" }
                    .withColorAttachment(colorView)
                    .withDepthAttachment(depthView)
                    .build()
                encoder.createRenderPass(descriptor).use { pass ->
                    RenderSystem.bindDefaultUniforms(pass)
                    frame.executeSolid(pass)
                    frame.executeTranslucent(pass)
                    frame.executeTranslucentAfterTerrain(pass)
                }
                if (frame.hasAnySeeThrough() && (renderNativeSeeThrough == null || !renderNativeSeeThrough.test(target, frame))) {
                    executeSeeThrough.accept(frame, target)
                }
                if (hasOnTopGizmos) {
                    encoder.createRenderPass(
                        { "Lumina always-on-top overlays" },
                        colorView,
                        Optional.empty(),
                        depthView,
                        OptionalDouble.of(REVERSED_Z_FAR_DEPTH),
                    ).use { pass ->
                        RenderSystem.bindDefaultUniforms(pass)
                        frame.executeAlwaysOnTop(pass)
                    }
                }
            } finally {
                if (projection != null && previousProjection != null) {
                    RenderSystem.setProjectionMatrix(previousProjection, previousProjectionType)
                }
                if (previousFog != null) RenderSystem.setShaderFog(previousFog)
                view.popMatrix()
            }
        }
    }
}
