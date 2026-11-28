package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.geometry.appendChestModel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FeatureSceneTest {
    private val origin = SectionPos.asLong(BlockPos.ZERO)
    private val chestTexture = 2
    private val replacementTexture = 3

    @Test
    fun identicalFrameKeepsTheBuiltWorldAndAChangedFrameReplacesIt() {
        val scene = FeatureScene()
        val chests = listOf(BlockPos.ZERO, BlockPos(SectionPos.SECTION_SIZE, 0, 0))
        fun frame(openness: Float) = scene.record(origin) { stream, _ ->
            for (pos in chests) appendChestModel(stream, pos, chestTexture, openness)
        }

        frame(0f)
        val settled = scene.worldRevision
        val closed = vertices(assertNotNull(worldPacket(scene)))
        frame(0f)
        assertEquals(settled, scene.worldRevision)

        frame(1f)
        assertTrue(scene.worldRevision > settled)
        assertTrue(!closed.contentEquals(vertices(assertNotNull(worldPacket(scene)))))
    }

    @Test
    fun closedTextureDropsOnlyGeometryThatSamplesIt() {
        val scene = FeatureScene()
        scene.record(origin) { stream, _ -> appendChestModel(stream, BlockPos.ZERO, chestTexture) }
        scene.invalidateTextures(intArrayOf(replacementTexture))
        assertEquals(chestTexture, stagedTexture(assertNotNull(worldPacket(scene))))

        val before = scene.worldRevision
        scene.invalidateTextures(intArrayOf(chestTexture))
        assertTrue(scene.worldRevision > before)
        assertNull(worldPacket(scene))
    }

    private fun worldPacket(scene: FeatureScene): FeatureBuildPacket? =
        FeatureGeometryGroups().also(scene::appendWorld).pack(origin)

    private fun vertices(packet: FeatureBuildPacket): FloatArray =
        java.nio.FloatBuffer.allocate((packet.vertexBytes / Float.SIZE_BYTES).toInt())
            .also(packet::writeVertices).array()

    private fun stagedTexture(packet: FeatureBuildPacket): Int {
        val records = java.nio.IntBuffer.allocate(Math.toIntExact(packet.recordBytes / Int.SIZE_BYTES))
        packet.writeRecords(records)
        return records.get(TriangleRecord.TANGENT_WORD) and DirectFeatureSink.MATERIAL_INDEX_MASK
    }
}
