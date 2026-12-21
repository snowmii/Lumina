package me.snowmii.lumina.scene.terrain

import me.snowmii.lumina.materials.AtlasAlphaMask
import me.snowmii.lumina.scene.BlasGeometry
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.SectionEmitters

internal fun packSectionBuild(
    key: Long,
    mesh: MeshBucket,
    maxMicromapLevel: Int = 0,
    alphaMask: AtlasAlphaMask = AtlasAlphaMask.current,
): SectionBuildPacket {
    if (mesh.isEmpty) return SectionBuildPacket.empty(key)
    val opacity = if (maxMicromapLevel == 0) OpacityMicromapData.EMPTY
    else OpacityMicromapData.bake(mesh, alphaMask, maxMicromapLevel)
    return SectionBuildPacket.of(key, mesh, opacity, SectionEmitters.collect(key, mesh))
}

internal class SectionBuildPacket private constructor(
    val key: Long,
    mesh: MeshBucket,
    opacity: OpacityMicromapData,
    val lights: SectionEmitters,
) : AutoCloseable {
    var mesh: MeshBucket = mesh
        private set
    var opacity: OpacityMicromapData = opacity
        private set
    val geometries: List<BlasGeometry> = if (mesh.isEmpty) emptyList() else mesh.geometries
    val recordBytes: Long = mesh.recordBytes
    val vertexBytes: Long = mesh.vertexBytes
    val opacityLayout: OpacityLayout = opacity.layout
    var closed = false
        private set
    val empty: Boolean get() = mesh.isEmpty
    val stagedBytes: Long get() = if (empty) 0L else recordBytes + vertexBytes + opacityLayout.indexBytes

    override fun close() {
        closed = true
        mesh = MeshBucket.EMPTY
        opacity = OpacityMicromapData.EMPTY
    }

    companion object {
        fun empty(key: Long) = SectionBuildPacket(key, MeshBucket.EMPTY, OpacityMicromapData.EMPTY, SectionEmitters.EMPTY)

        fun of(key: Long, mesh: MeshBucket, opacity: OpacityMicromapData, lights: SectionEmitters): SectionBuildPacket =
            SectionBuildPacket(key, mesh, opacity, lights)
    }
}

