package me.snowmii.lumina.engine.geometry

import net.minecraft.client.renderer.entity.state.ArrowRenderState
import net.minecraft.client.renderer.entity.state.MinecartRenderState

/** Boats have articulated paddles; living models and unknown extension models rebuild by default. */
internal object DynamicEntityClassifier {
    fun isRigidCandidate(state: Any?): Boolean = state is ArrowRenderState || state is MinecartRenderState
}
