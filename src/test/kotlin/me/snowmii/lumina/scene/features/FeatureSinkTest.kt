package me.snowmii.lumina.scene.features

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.scene.EmitterCollector
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.TriangleRecord
import net.minecraft.core.BlockPos
import net.minecraft.util.LightCoordsUtil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeatureSinkTest {
    private companion object {
        const val FLOATS = 9
    }

    private val corners = listOf(1f to 0f, 1f to 1f, 0f to 1f, 0f to 0f)
    private val torchlight = LightCoordsUtil.pack(15, 0)

    private fun capture(submit: FeatureSink.() -> Unit): MeshBucket {
        val stream = FeatureStream(posesOnGpu = false)
        FeatureSink().apply { begin(stream); submit(); finish() }
        return stream.builder.build()
    }

    private fun FeatureSink.quad(argb: Int, light: Int = 0, z: Float = 0f) {
        for ((x, y) in corners) addVertex(x, y, z).setColor(argb).setUv(x, 1f - y).setLight(light)
    }

    private fun MeshBucket.tint(record: Int) = TriangleRecord.tint(records, record * TriangleRecord.INTS)
    private fun MeshBucket.emission(record: Int) = TriangleRecord.emission(records, record * TriangleRecord.INTS)

    @Test
    fun everyQuadKeepsItsOwnColour() {
        val mesh = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT))
            quad(0xFFFF0000.toInt()); quad(0xFF0000FF.toInt(), z = 1f)
        }
        assertEquals(2, mesh.recordCount)
        assertEquals(0xFF, mesh.tint(0) and 0xFFFFFF)
        assertEquals(0xFF0000, mesh.tint(1) and 0xFFFFFF)
    }

    @Test
    fun torchlightOnAMobDoesNotMakeItGlow() {
        val mesh = capture { select(FeatureMaterial(1, TriangleRecord.LAYER_SOLID)); quad(-1, torchlight) }
        assertEquals(0f, mesh.emission(0))
    }

    @Test
    fun onlyFullBrightTextGlows() {
        val mesh = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT, text = true), direct = true, fullBrightGlows = true)
            quad(-1, torchlight); quad(-1, LightCoordsUtil.FULL_BRIGHT, z = 1f)
        }
        assertEquals(0f, mesh.emission(0))
        assertTrue(mesh.emission(1) > 0f)
    }

    @Test
    fun aStripKeepsOneFacingAndEveryTriangle() {
        val mesh = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_SOLID, topology = PrimitiveTopology.TRIANGLE_STRIP))
            for (i in 0..<6) addVertex((i / 2).toFloat(), (i % 2).toFloat(), 0f).setColor(-1)
        }
        assertEquals(4, mesh.triangleCount)
        val facings = (0..<4).map { t ->
            val v = mesh.vertices.copyOfRange(t * FLOATS, (t + 1) * FLOATS)
            val normal = FloatArray(3)
            TriangleRecord.geometricNormal(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], normal)
            normal[2]
        }
        assertEquals(1, facings.distinct().size)
    }

    @Test
    fun glowSeenOnlyDirectlyIsNotListedAsALight() {
        fun lights(direct: Boolean): Int {
            val mesh = capture { select(FeatureMaterial(1, TriangleRecord.LAYER_SOLID), emission = 5f, direct = direct); quad(-1) }
            return EmitterCollector(BlockPos.ZERO, feature = true).apply { add(mesh) }.finish { i, _ -> i }.size
        }
        assertEquals(1, lights(direct = false))
        assertEquals(0, lights(direct = true))
    }
}
