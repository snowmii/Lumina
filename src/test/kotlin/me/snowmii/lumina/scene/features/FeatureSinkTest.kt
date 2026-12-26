package me.snowmii.lumina.scene.features

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLayers
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.quads
import net.minecraft.core.BlockPos
import net.minecraft.util.LightCoordsUtil
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FeatureSinkTest {
    private companion object {
        const val FLOATS = 9
    }

    private val corners = listOf(1f to 0f, 1f to 1f, 0f to 1f, 0f to 0f)
    private val beacon = LightOwner(LightOwner.Kind.BLOCK_ENTITY, 7L)
    private fun capture(submit: FeatureSink.() -> Unit): MeshBucket {
        val stream = FeatureStream(posesOnGpu = false).apply { startOwner(beacon.kind, beacon.id) }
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
    fun whatIsDrawnWithItsOwnLightGlowsByThatMuchAndIsALight() {
        val mesh = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT))
            quad(-1, 0); quad(-1, LightCoordsUtil.pack(5, 0), z = 1f); quad(-1, LightCoordsUtil.FULL_BRIGHT, z = 2f)
        }
        assertEquals(0f, mesh.emission(0))
        assertEquals(mesh.emission(2) / 3f, mesh.emission(1), mesh.emission(2) * 1e-3f)
        assertEquals(2, lightsOf(mesh).single().quads.size)
    }

    @Test
    fun onlyWhatVanillaDrawsWithoutWorldLightIsMarkedUnlit() {
        fun marked(material: FeatureMaterial, argb: Int): Boolean {
            val flags = TriangleRecord.flags(capture { select(material, emission = 1f); quad(argb) }.records, 0)
            return TriangleRecord.featureMaterialFlags(flags) and TerrainLayout.UNLIT_FLAG != 0
        }
        for (layer in listOf(TriangleRecord.LAYER_SOLID, TriangleRecord.LAYER_CUTOUT, TriangleRecord.LAYER_BLENDED)) {
            for (argb in listOf(-1, 0x80FFFFFF.toInt())) {
                val light = FeatureMaterial(1, layer, unlit = true)
                assertTrue(marked(light, argb))
                assertFalse(light.isOpaque(alpha = false))
                assertEquals(TriangleRecord.LAYER_BLENDED, light.flags(alpha = false, glows = true) and TriangleRecord.LAYER_MASK)
                assertFalse(marked(FeatureMaterial(1, layer), argb))
            }
        }
    }

    @Test
    fun nameTagsAreReadableWithoutGlowing() {
        val mesh = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT, text = true), lightGlows = false)
            quad(-1, LightCoordsUtil.FULL_BRIGHT)
        }
        assertEquals(0f, mesh.emission(0))
    }

    @Test
    fun cracksLieOnTopOfEverySurfaceTheBrokenBlockAlreadyHas() {
        val cracks = FeatureMaterial(1, TriangleRecord.LAYER_BLENDED, raised = true, darkens = true)
        fun face(sink: FeatureSink, z: Float = 0f) = with(sink) {
            for ((x, y) in corners) addVertex(x, y, z).setColor(-1).setUv(-x, y - 3f).setLight(0)
        }
        val mesh = capture {
            select(cracks)
            below { face(this); face(this) }
            face(this)
        }
        assertEquals(1, mesh.recordCount)
        assertTrue(mesh.vertices[2] > 2.5f * SurfaceLayers.STEP)
        assertEquals(setOf(0f, 1f), (0..2).flatMap { listOf(TriangleRecord.u(mesh.records[it]), TriangleRecord.v(mesh.records[it])) }.toSet())
    }

    @Test
    fun aSeeThroughSurfaceAddsItsLightOnlyWhenItGlows() {
        val mesh = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_TRANSLUCENT))
            quad(0x40FFFFFF); quad(0x40FFFFFF, LightCoordsUtil.FULL_BRIGHT, z = 1f)
        }
        fun layer(record: Int) = TriangleRecord.flags(mesh.records, record * TriangleRecord.INTS) and TriangleRecord.LAYER_MASK
        assertEquals(listOf(TriangleRecord.LAYER_TRANSLUCENT, TriangleRecord.LAYER_BLENDED), listOf(layer(0), layer(1)))
    }

    @Test
    fun whatIsPlacedFromTheCameraEndsUpWhereTheCameraIs() {
        val mesh = capture {
            origin.set(10f, 20f, 30f)
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT))
            quad(-1)
        }
        assertEquals(listOf(11f, 20f, 30f), mesh.vertices.take(3))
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

    private fun lightsOf(mesh: MeshBucket) =
        SectionEmitters.collect(BlockPos.ZERO) { add(mesh, feature = true) { beacon } }.lights

    @Test
    fun anOutlineLooksBrightWithoutBeingALight() {
        val mesh = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT, text = true), givesLight = false)
            quad(-1, LightCoordsUtil.FULL_BRIGHT)
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT, text = true, raised = true))
            quad(-1, LightCoordsUtil.FULL_BRIGHT, z = 1f)
        }
        assertEquals(listOf(true, true), listOf(0, 1).map { mesh.emission(it) > 0f })
        assertEquals(1, lightsOf(mesh).single().quads.size)
    }

    @Test
    fun aGlowingQuadIsOneFaceHoweverItIsTurnedAndTwoWhenItIsBent() {
        fun faces(turn: Quaternionf, bend: Float = 0f) = capture {
            select(FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT, text = true))
            for ((x, y) in corners) {
                val at = Vector3f(x + bend * x * y, y, 0f).mul(0.3f).rotate(turn).add(97.3f, -41.7f, 63.1f)
                addVertex(at.x, at.y, at.z).setColor(-1).setUv(x, 1f - y).setLight(LightCoordsUtil.FULL_BRIGHT)
            }
        }.let { lightsOf(it).single().quads }
        for (step in 0..<64) assertEquals(1, faces(Quaternionf().rotationXYZ(step * 0.37f, step * 0.71f, step * 0.13f)).size)
        assertEquals(2, faces(Quaternionf(), bend = 0.2f).size)
    }

    private fun beam(scroll: Float, height: Float = 40f, copiesPerBlock: Float = 2.5f): List<SurfaceLight> {
        val stream = FeatureStream(posesOnGpu = false).apply { startOwner(beacon.kind, beacon.id) }
        FeatureSink().apply {
            begin(stream)
            litBelow = 32f
            select(FeatureMaterial(1, TriangleRecord.LAYER_SOLID, wrapsV = true), emission = 5f)
            for ((x, y) in corners) addVertex(x, y * height, 0f).setColor(-1).setUv(x, y * height * copiesPerBlock - scroll)
            finish()
        }
        return lightsOf(stream.builder.build())
    }

    @Test
    fun aBeamLightsEveryHeightItPassesAndKeepsItsLightsWhileItScrolls() {
        val lights = beam(scroll = 0f)
        assertEquals(listOf(0, 1), lights.map { it.owner.part }.sorted())
        for (scroll in listOf(0.3f, 0.99f)) assertEquals(lights.map { it.owner }, beam(scroll).map { it.owner })
        for (light in lights) {
            val face = light.quads.single()
            val copies = abs(face.uvE1.x * face.uvE2.y - face.uvE1.y * face.uvE2.x)
            assertEquals(16 * 2.5f, copies, 1e-2f)
            assertTrue(face.tiles >= copies && face.tiles <= copies + 1)
        }
    }

    @Test
    fun gpuPosedGlowingShapeProducesSameLightAsCpuQuad() {
        val shape = checkNotNull(FeatureShape.of(1) { _, c, put ->
            val (x, y) = corners[c]
            put(x, y, 0f, x, 1f - y)
        })
        val m = Matrix4f().translation(3.25f, 1.5f, -2.75f).rotateXYZ(0.4f, 1.1f, -0.3f).scale(0.8f)
        val mat = FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT)
        val tint = 0xFF33AAEE.toInt()
        val cpuStream = FeatureStream(posesOnGpu = false).apply { startOwner(beacon.kind, beacon.id) }
        FeatureSink().apply {
            begin(cpuStream)
            select(mat, emission = 4f)
            face(shape, 0, m, 0, tint)
            finish()
        }
        val gpuStream = FeatureStream(posesOnGpu = true).apply { startOwner(beacon.kind, beacon.id) }
        FeatureSink().apply {
            begin(gpuStream)
            select(mat, emission = 4f)
            place(shape, m, tint)
            finish()
        }
        val anchor = BlockPos(10, 20, -5)
        val cpuLight = SectionEmitters.collect(anchor) {
            cpuStream.builder.collectEmitters(this, feature = true, cpuStream::ownerAt)
        }.lights.single()
        val gpuLight = SectionEmitters.collect(anchor) {
            addPlacements(gpuStream.nonOpaque, gpuStream::ownerAt)
        }.lights.single()
        assertEquals(cpuLight.owner, gpuLight.owner)
        assertEquals(cpuLight.origin, gpuLight.origin)
        assertEquals(cpuLight.faces.count, gpuLight.faces.count)
        assertTrue(cpuLight.faces.ints.contentEquals(gpuLight.faces.ints))
        for (i in cpuLight.faces.floats.indices) assertEquals(cpuLight.faces.floats[i], gpuLight.faces.floats[i], 1e-5f)
        assertEquals(1, gpuStream.nonOpaque.words[14] ushr 16)
    }

    @Test
    fun overlaidBoxesStayOnGpuPosingWithMatchingLayerLiftAndEmitterPosition() {
        val shape = checkNotNull(FeatureShape.of(1) { _, c, put ->
            val (x, y) = corners[c]
            put(x, y, 0f, x, 1f - y)
        })
        val m = Matrix4f().translation(2f, -1f, 3f).rotateZYX(0.3f, -0.7f, 0.5f)
        val expected = Matrix4f().translation(2f, -1f, 3f).rotate(Quaternionf().rotationZYX(0.3f, -0.7f, 0.5f))
        assertTrue(m.equals(expected, 1e-6f))

        val mat = FeatureMaterial(1, TriangleRecord.LAYER_CUTOUT)
        val boundsHash = SurfaceLayers.hashBounds(0f, 0f, 0f, 1f, 1f, 0f)
        val cpuStream = FeatureStream(posesOnGpu = false).apply { startOwner(beacon.kind, beacon.id) }
        FeatureSink().apply {
            begin(cpuStream)
            select(mat, emission = 4f)
            startBox(boundsHash, m); face(shape, 0, m, 0, -1)
            startBox(boundsHash, m); face(shape, 0, m, 0, -1)
            finish()
        }
        val gpuStream = FeatureStream(posesOnGpu = true).apply { startOwner(beacon.kind, beacon.id) }
        FeatureSink().apply {
            begin(gpuStream)
            select(mat, emission = 4f)
            startBox(boundsHash, m)
            assertTrue(posesOnGpu)
            place(shape, m, -1)
            startBox(boundsHash, m)
            assertTrue(posesOnGpu)
            place(shape, m, -1)
            finish()
        }
        assertEquals(0f, Float.fromBits(gpuStream.nonOpaque.words[15]))
        assertEquals(SurfaceLayers.STEP, Float.fromBits(gpuStream.nonOpaque.words[Placements.WORDS + 15]))

        val cpuLight = SectionEmitters.collect(BlockPos.ZERO) {
            cpuStream.builder.collectEmitters(this, feature = true, cpuStream::ownerAt)
        }.lights.single()
        val gpuLight = SectionEmitters.collect(BlockPos.ZERO) {
            addPlacements(gpuStream.nonOpaque, gpuStream::ownerAt)
        }.lights.single()
        assertEquals(cpuLight.faces.count, gpuLight.faces.count)
        for (i in cpuLight.faces.floats.indices) assertEquals(cpuLight.faces.floats[i], gpuLight.faces.floats[i], 1e-5f)
    }

    @Test
    fun emitterCollectorReusesUnchangedLightsAndPreservesAppendFromOrdinals() {
        val shape = checkNotNull(FeatureShape.of(1) { _, c, put ->
            val (x, y) = corners[c]
            put(x, y, 0f, x, 1f - y)
        })
        val mat = FeatureMaterial(1, TriangleRecord.LAYER_SOLID)
        val m = Matrix4f().translation(1f, 2f, 3f)

        val cached = FeatureStream(posesOnGpu = true).apply { startOwner(beacon.kind, beacon.id) }
        FeatureSink().apply {
            begin(cached)
            select(mat, emission = 0f)
            place(shape, m, -1)
            face(shape, 0, m, 0, -1)
            select(mat, emission = 3f)
            place(shape, m, -1)
            face(shape, 0, m, 0, -1)
            finish()
        }
        assertEquals(0, cached.opaque.words[14])
        assertEquals(0, cached.builder.build().records[TriangleRecord.EMISSION_WORD])

        val collector = me.snowmii.lumina.scene.EmitterCollector()
        fun collectFrame(prev: List<me.snowmii.lumina.scene.SurfaceLight>): Pair<FeatureStream, List<me.snowmii.lumina.scene.SurfaceLight>> {
            val frame = FeatureStream(posesOnGpu = true)
            frame.appendFrom(cached, beacon.kind, beacon.id)
            val lights = collector.collect(BlockPos.ZERO, prev) {
                frame.builder.collectEmitters(this, feature = true, frame::ownerAt)
                addPlacements(frame.opaque, frame::ownerAt)
            }.lights
            return frame to lights
        }

        val (frame1, lights1) = collectFrame(emptyList())
        val (frame2, lights2) = collectFrame(lights1)
        assertEquals(1, lights1.size)
        assertEquals(1, lights2.size)
        assertTrue(lights1[0] === lights2[0])
        assertEquals(0, frame2.opaque.words[14])
        assertEquals(1, frame2.opaque.words[Placements.WORDS + 14] ushr 16)
        val built2 = frame2.builder.build()
        assertEquals(0, built2.records[TriangleRecord.EMISSION_WORD])
        assertEquals(1, built2.records[TriangleRecord.INTS + TriangleRecord.EMISSION_WORD] ushr 16)
    }
}
