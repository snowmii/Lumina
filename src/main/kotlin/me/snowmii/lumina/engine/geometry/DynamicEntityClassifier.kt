package me.snowmii.lumina.engine.geometry

import net.minecraft.client.renderer.entity.state.ArmorStandRenderState
import net.minecraft.client.renderer.entity.state.ArrowRenderState
import net.minecraft.client.renderer.entity.state.BoatRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.FallingBlockRenderState
import net.minecraft.client.renderer.entity.state.FireworkRocketRenderState
import net.minecraft.client.renderer.entity.state.ItemEntityRenderState
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState
import net.minecraft.client.renderer.entity.state.MinecartRenderState
import net.minecraft.client.renderer.entity.state.PaintingRenderState
import net.minecraft.client.renderer.entity.state.ThrownItemRenderState
import net.minecraft.client.renderer.entity.state.ThrownTridentRenderState
import net.minecraft.client.renderer.entity.state.TntRenderState

/** Boats have articulated paddles; living models and unknown extension models rebuild by default. */
internal object DynamicEntityClassifier {
    fun isRigidCandidate(state: Any?): Boolean =
        state !is EntityRenderState ||
            state is ArrowRenderState ||
            state is MinecartRenderState ||
            state is BoatRenderState ||
            state is ThrownTridentRenderState ||
            state is FallingBlockRenderState ||
            state is ItemEntityRenderState ||
            state is ItemFrameRenderState ||
            state is PaintingRenderState ||
            state is ArmorStandRenderState ||
            state is FireworkRocketRenderState ||
            state is ThrownItemRenderState ||
            state is TntRenderState
}
