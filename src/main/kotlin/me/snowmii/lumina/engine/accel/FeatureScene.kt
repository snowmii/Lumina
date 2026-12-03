package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.gi.DynamicEmitters
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.block.entity.BeaconBeamOwner
import net.minecraft.world.level.chunk.EmptyLevelChunk

internal class FeatureScene {
    private val stream = DirectFeatureStream()
    private val poses = GpuPoseStream()
    val viewerBody = DirectFeatureStream()
    val dynamicEmitters = DynamicEmitters()
    private var level: ClientLevel? = null
    var textureRevision = 0L
        private set
    var computePoseBounds = false
    val posedTriangles: Int get() = poses.triangleCount
    val isEmpty: Boolean get() = stream.triangleCount == 0 && poses.triangleCount == 0 &&
        viewerBody.triangleCount == 0

    fun onLevelChange(newLevel: ClientLevel?) {
        level = newLevel
        dynamicEmitters.clear()
    }

    fun retireTextures(closedIndices: IntArray) {
        if (closedIndices.isNotEmpty()) {
            textureRevision++
            dynamicEmitters.textureRevision++
        }
    }

    fun update(
        capture: FeatureCapture, origin: Long, captureViewer: Boolean, worldFeaturesVisible: Boolean,
        sections: TerrainSections,
    ) {
        record(origin) { captured, capturedPoses ->
            val current = level ?: return@record
            val ox = captured.originX
            val oy = captured.originY
            val oz = captured.originZ
            var stationary = DynamicEmitters.StationaryMark.ZERO
            capture.beginWorld(captured, capturedPoses)
            try {
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
                    val chunkSource = current.chunkSource
                    sections.forEachReachableColumn { cx, cz ->
                        val chunk = chunkSource.getChunk(cx, cz, false) ?: return@forEachReachableColumn
                        if (chunk is EmptyLevelChunk) return@forEachReachableColumn
                        val blockEntities = chunk.blockEntities
                        if (blockEntities.isEmpty()) return@forEachReachableColumn
                        for (entity in blockEntities.values) {
                            if (entity is BeaconBeamOwner) continue
                            val pos = entity.blockPos
                            if (!sections.isFeatureReachable(pos.x, pos.y, pos.z)) continue
                            capture.captureBlockEntity(entity, ox, oy, oz)
                        }
                    }
                    val globals = current.globallyRenderedBlockEntities.iterator()
                    while (globals.hasNext()) {
                        val entity = globals.next()
                        if (entity.isRemoved) {
                            globals.remove()
                        } else if (entity is BeaconBeamOwner) {
                            capture.captureBlockEntity(entity, ox, oy, oz)
                        }
                    }
                }
                stationary = DynamicEmitters.StationaryMark.of(captured, capturedPoses)
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
                    capture.forEachWorldEntity { state ->
                        capture.captureWorldEntity(state, ox, oy, oz)
                    }
                }
                LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.PARTICLE_CAPTURE).use {
                    capture.captureParticles(ox, oy, oz)
                }
            } finally {
                capture.endWorld()
            }
            if (captureViewer) {
                capture.viewerRenderState?.let { state ->
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
                        capture.captureViewer(state, ox, oy, oz, viewerBody)
                    }
                }
            }
            if (LuminaConfig.neeAt) {
                dynamicEmitters.capture(
                    worldStream = captured.takeIf { worldFeaturesVisible },
                    viewerStream = viewerBody.takeIf { captureViewer },
                    poses = capturedPoses.takeIf { worldFeaturesVisible },
                    stationary = stationary,
                    origin = origin,
                    textureSize = capture::textureSize,
                )
            }
            retireTextures(capture.retireUnusedComposites())
        }
    }

    fun record(origin: Long, fill: (DirectFeatureStream, GpuPoseStream) -> Unit) {
        clearGeometry(origin)
        fill(stream, poses)
        dynamicEmitters.finish()
    }

    fun clear(origin: Long) {
        dynamicEmitters.clear()
        clearGeometry(origin)
    }

    private fun clearGeometry(origin: Long) {
        stream.begin(origin)
        viewerBody.begin(origin)
        poses.clear()
    }

    fun appendWorld(groups: FeatureGeometryGroups) {
        groups.addStream(stream)
        groups.includePoses(poses, computeBounds = computePoseBounds)
    }

    fun appendViewer(groups: FeatureGeometryGroups) {
        groups.addStream(viewerBody)
    }
}
