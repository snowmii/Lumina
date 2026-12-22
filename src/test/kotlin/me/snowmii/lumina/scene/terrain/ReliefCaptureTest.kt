package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.materials.RELIEF_SHARP
import me.snowmii.lumina.materials.RELIEF_SMOOTH
import me.snowmii.lumina.materials.ReliefSprite
import me.snowmii.lumina.materials.ReliefSpriteTable
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.setting.ReliefMode
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.SlabBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.SlabType
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

class ReliefCaptureTest {
    companion object {
        init {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        const val NEG_U = 1
        const val POS_U = 2
        const val NEG_V = 4
        const val POS_V = 8
        const val ALL = 15
    }

    private val sprites = ReliefSpriteTable.of(256, 256, listOf(ReliefSprite(16, 16, 16, 16, RELIEF_SHARP)))
    private val owner = BlockPos(4, 4, 5)
    private val stone = Blocks.STONE.defaultBlockState()
    private val glass = Blocks.GLASS.defaultBlockState()
    private val slab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM)

    private val southFace = floatArrayOf(0f, 1f, 1f, 0f, 0f, 1f, 1f, 0f, 1f, 1f, 1f, 1f)
    private val upFace = floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 0f)
    private val uvs = uv(0f to 0f, 0f to 1f, 1f to 1f, 1f to 0f)
    private val turnedUvs = uv(0f to 1f, 1f to 1f, 1f to 0f, 0f to 0f)

    private fun uv(vararg corners: Pair<Float, Float>) =
        corners.flatMap { (u, v) -> listOf((16f + 16f * u) / 256f, (16f + 16f * v) / 256f) }.toFloatArray()

    private fun flags(
        states: Map<BlockPos, BlockState>, verts: FloatArray = southFace, uvs: FloatArray = this.uvs,
        face: Direction = Direction.SOUTH, mode: ReliefMode = ReliefMode.AUTO,
    ): Int {
        val region = Proxy.newProxyInstance(
            BlockGetter::class.java.classLoader, arrayOf(BlockGetter::class.java),
        ) { _, method, args ->
            check(method.name == "getBlockState") { "unexpected ${method.name}" }
            states[(args[0] as BlockPos).immutable()] ?: Blocks.AIR.defaultBlockState()
        } as BlockGetter
        return ReliefCapture.flags(region, owner, face, verts, uvs, mode, sprites)
    }

    private fun open(flags: Int) = (flags and TriangleRecord.RELIEF_OPEN_MASK) ushr TriangleRecord.RELIEF_OPEN_SHIFT

    @Test
    fun loneCubeOpensEveryEdgeOnEveryFaceOrientation() {
        assertEquals(ALL, open(flags(mapOf(owner to stone))))
        assertEquals(ALL, open(flags(mapOf(owner to stone), upFace, face = Direction.UP)))
    }

    @Test
    fun occludingNeighboursCloseTheirEdgeAndGlassLeavesItOpen() {
        val states = mapOf(
            owner to stone, owner.west() to stone, owner.east() to glass, owner.above() to slab, owner.below() to stone,
        )
        assertEquals(POS_U, open(flags(states)))
    }

    @Test
    fun edgesFollowTheTextureWhenItIsTurned() {
        val states = mapOf(owner to stone, owner.east() to stone)
        assertEquals(ALL - POS_U, open(flags(states)))
        assertEquals(ALL - NEG_V, open(flags(states, uvs = turnedUvs)))
    }

    @Test
    fun topFaceLooksAtItsOwnSidesNotTheBlockBelow() {
        val states = mapOf(owner to stone, owner.south() to stone, owner.below() to stone)
        assertEquals(ALL - POS_V, open(flags(states, upFace, face = Direction.UP)))
    }

    @Test
    fun blockInFrontKeepsTheEdgeClosedSoRaysCannotCarveBehindIt() {
        assertEquals(ALL - NEG_V, open(flags(mapOf(owner to stone, owner.above().south() to stone))))
    }

    @Test
    fun partialBlocksInsetFacesAndPartialSpritesAreFlat() {
        assertEquals(0, flags(mapOf(owner to slab)))
        val inset = southFace.copyOf().also { for (i in 2..11 step 3) it[i] = 0.75f }
        assertEquals(0, flags(mapOf(owner to stone), inset))
        assertEquals(0, flags(mapOf(owner to stone), uvs = uv(0f to 0f, 0f to 0.5f, 1f to 0.5f, 1f to 0f)))
        assertEquals(0, flags(mapOf(owner to stone), mode = ReliefMode.OFF))
    }

    @Test
    fun chosenModeOverridesTheSpritesOwn() {
        assertEquals(RELIEF_SHARP, TriangleRecord.reliefMode(flags(mapOf(owner to stone))))
        assertEquals(RELIEF_SMOOTH, TriangleRecord.reliefMode(flags(mapOf(owner to stone), mode = ReliefMode.SMOOTH)))
    }
}
