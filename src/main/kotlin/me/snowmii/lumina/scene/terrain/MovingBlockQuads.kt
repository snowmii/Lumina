package me.snowmii.lumina.scene.terrain

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.QuadInstance
import com.mojang.blaze3d.vertex.VertexConsumer
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.setting.ReliefMode
import net.minecraft.client.renderer.block.MovingBlockRenderState
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.BlockPos
import net.minecraft.util.ARGB
import org.joml.Matrix4f
import org.joml.Matrix4fc

/** A pushed or falling block, captured where it rests by the rules of still blocks and then moved to where it is. */
internal class MovingBlockQuads : VertexConsumer {
    private val scratch = CaptureScratch()
    private val pose = Matrix4f()
    private lateinit var block: MovingBlockRenderState
    private lateinit var target: MeshBucketBuilder
    private var relief = ReliefMode.OFF
    private var layer = ChunkSectionLayer.SOLID
    private var corner = 0
    private var color = -1
    private var light = 0
    private var glow = 0

    fun begin(state: MovingBlockRenderState, pose: Matrix4fc, relief: ReliefMode, target: MeshBucketBuilder) {
        block = state; this.pose.set(pose); this.relief = relief; this.target = target
        corner = 0
    }

    fun on(layer: ChunkSectionLayer): VertexConsumer {
        this.layer = if (layer == ChunkSectionLayer.TRANSLUCENT && !TerrainBlockRules.keepsTranslucent(block.blockState)) ChunkSectionLayer.CUTOUT else layer
        return this
    }

    override fun putBakedQuad(pose: PoseStack.Pose, quad: BakedQuad, instance: QuadInstance) =
        pose.pose().let { putBlockBakedQuad(it.m30(), it.m31(), it.m32(), quad, instance) }

    override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer {
        if (corner == 0) glow = 0
        scratch.verts[corner * 3] = x; scratch.verts[corner * 3 + 1] = y; scratch.verts[corner * 3 + 2] = z
        return this
    }

    override fun setColor(r: Int, g: Int, b: Int, a: Int): VertexConsumer = setColor(ARGB.color(a, r, g, b))
    override fun setColor(color: Int): VertexConsumer {
        this.color = color
        return this
    }

    override fun setUv(u: Float, v: Float): VertexConsumer {
        scratch.uvs[corner * 2] = u; scratch.uvs[corner * 2 + 1] = v
        return this
    }

    override fun setUv2(u: Int, v: Int): VertexConsumer {
        light = u or (v shl Short.SIZE_BITS)
        glow = maxOf(glow, Emission.unpackVertexLight(u.toShort()))
        return this
    }

    override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer {
        if (++corner == CORNERS) {
            corner = 0
            SectionCapture.addQuad(
                target, scratch, block, DRY, block.blockPos, relief, layer,
                ARGB.redFloat(color), ARGB.greenFloat(color), ARGB.blueFloat(color), light, glow, pose,
            )
        }
        return this
    }

    override fun setUv1(u: Int, v: Int): VertexConsumer = this
    override fun setUv3(u: Float, v: Float): VertexConsumer = this
    override fun setLineWidth(width: Float): VertexConsumer = this

    private companion object {
        const val CORNERS = 4
        val DRY = object : RainProbe {
            override fun rainsAt(pos: BlockPos) = false
            override fun lowestOpenY(x: Int, z: Int) = Int.MAX_VALUE
        }
    }
}
