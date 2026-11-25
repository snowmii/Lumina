package me.snowmii.lumina.engine.accel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotEquals
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.GeometryCapture
import me.snowmii.lumina.engine.geometry.CanonicalCapture
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.SectionCapture
import me.snowmii.lumina.engine.geometry.emptySectionCapture
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos

class OnDemandSectionStateTest {
    @Test
    fun requestsAndEmptyCapturesAreScopedToTheSectionIncarnation() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(2, 3, 4)
        val key = pos.asLong()
        assertNull(scene.sectionState(key))
        scene.registerNonAir(key)
        val first = scene.pendingProxies().single()
        scene.markRayRequested(listOf(first))
        assertEquals(OnDemandSectionState.REQUESTED, scene.sectionState(key))
        val oldRevision = GeometryCapture.reserveRevision()
        scene.markCaptureStarted(key, oldRevision)
        scene.markBlockChanged(BlockPos(32, 48, 64))
        val second = scene.pendingProxies().single { it.key == key }
        scene.capture(pos, emptySectionCapture(GeometryStore.epoch(), oldRevision))
        assertEquals(OnDemandSectionState.REQUESTED, scene.sectionState(key))
        scene.markRayRequested(listOf(first))
        scene.markCaptureStarted(key, oldRevision)
        scene.capture(pos, emptySectionCapture(GeometryStore.epoch(), oldRevision))
        assertEquals(OnDemandSectionState.REQUESTED, scene.sectionState(key))
        val currentRevision = GeometryCapture.reserveRevision()
        scene.markCaptureStarted(key, currentRevision)
        scene.capture(pos, emptySectionCapture(GeometryStore.epoch(), currentRevision))
        assertEquals(OnDemandSectionState.EMPTY_MESH, scene.sectionState(key))
        scene.markBlockChanged(BlockPos(33, 49, 65))
        assertEquals(OnDemandSectionState.PROXY, scene.sectionState(key))
        scene.markRayRequested(listOf(second))
        assertEquals(OnDemandSectionState.PROXY, scene.sectionState(key))
    }

    @Test
    fun worldTransitionRejectsOldFeedbackAndCapture() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(2, 3, 4)
        val key = pos.asLong()
        scene.registerNonAir(key)
        val old = scene.pendingProxies().single()
        scene.markRayRequested(listOf(old))
        scene.markCaptureStarted(key, 1)
        scene.onLevelChange(null)
        scene.registerNonAir(key)
        val replacement = scene.pendingProxies().single()
        assertNotEquals(old, replacement)
        scene.markRayRequested(listOf(old))
        scene.capture(pos, emptySectionCapture(GeometryStore.epoch(), 1))
        assertEquals(OnDemandSectionState.PROXY, scene.sectionState(key))
    }

    @Test
    fun residentEditKeepsIdentityAndRejectsAnOlderBuildAcknowledgement() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(2, 3, 4)
        val key = pos.asLong()
        scene.registerNonAir(key)
        val identity = scene.pendingProxies().single()
        scene.acknowledgeProxies(listOf(identity))
        scene.markRayRequested(listOf(identity))
        scene.markCaptureStarted(key, 1)
        val vertices = FloatArray(PackedTriangles.FLOATS_PER_TRI)
        vertices[3] = 1f
        vertices[7] = 1f
        val capture = SectionCapture(GeometryStore.epoch(), PackedTriangles(1, vertices, intArrayOf(PackedTriangles.META_OPAQUE)),
            CanonicalCapture(GeometryStore.epoch(), 1))
        scene.capture(pos, capture)
        val packet = scene.pendingBuilds().single()
        val revisionBeforeBuild = scene.sceneRevision
        scene.acknowledgeBuilds(listOf(packet))
        assertNotEquals(revisionBeforeBuild, scene.sceneRevision)
        assertEquals(OnDemandSectionState.BUILT, scene.sectionState(key))
        scene.markBlockChanged(BlockPos(33, 49, 65))
        assertEquals(OnDemandSectionState.REQUESTED, scene.sectionState(key))
        assertEquals(emptyList(), scene.pendingRetires())
        scene.acknowledgeBuilds(listOf(packet))
        assertEquals(OnDemandSectionState.REQUESTED, scene.sectionState(key))
    }

    @Test
    fun blockEditLandsOnlyWhenItsRebuildIsAcknowledged() {
        val scene = HardwareRayScene()
        val pos = SectionPos.of(2, 3, 4)
        val key = pos.asLong()
        scene.registerNonAir(key)
        val identity = scene.pendingProxies().single()
        scene.acknowledgeProxies(listOf(identity))
        scene.markRayRequested(listOf(identity))
        val vertices = FloatArray(PackedTriangles.FLOATS_PER_TRI)
        vertices[3] = 1f
        vertices[7] = 1f
        fun build(revision: Long) {
            scene.markCaptureStarted(key, revision)
            scene.capture(pos, SectionCapture(GeometryStore.epoch(), PackedTriangles(1, vertices, intArrayOf(PackedTriangles.META_OPAQUE)),
                CanonicalCapture(GeometryStore.epoch(), revision)))
            scene.acknowledgeBuilds(listOf(scene.pendingBuilds().single { it.key == key }))
        }
        build(GeometryCapture.reserveRevision())
        assertEquals(emptyList(), scene.takeLandedEdits())
        scene.markBlockChanged(BlockPos(40, 56, 72))
        assertEquals(emptyList(), scene.takeLandedEdits())
        build(GeometryCapture.reserveRevision())
        assertEquals(listOf(key), scene.takeLandedEdits())
        assertEquals(emptyList(), scene.takeLandedEdits())

        scene.markBlockChanged(BlockPos(40, 56, 72))
        scene.markAllAir(key)
        assertNull(scene.sectionState(key))
        assertEquals(listOf(identity), scene.pendingRetires())
        assertEquals(emptyList(), scene.takeLandedEdits())
        scene.registerNonAir(key)
        assertNotEquals(identity, scene.pendingProxies().single { it.key == key })
        scene.acknowledgeRetires(listOf(identity))
        assertEquals(listOf(key), scene.takeLandedEdits())
        assertEquals(OnDemandSectionState.PROXY, scene.sectionState(key))
        scene.acknowledgeRetires(listOf(identity))
        assertEquals(emptyList(), scene.takeLandedEdits())
    }
}
