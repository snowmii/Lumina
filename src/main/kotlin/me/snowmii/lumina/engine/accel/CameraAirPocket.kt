package me.snowmii.lumina.engine.accel

import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.level.BlockGetter
import java.util.BitSet
import kotlin.math.floor

/**
 * Local 16³ exact air flood for the camera pocket.
 * Validates whether camera is in SKY, VOID, or a world section air bubble.
 * Invalidated only by block changes affecting the camera section, republication of the camera's section,
 * or level changes.
 */
internal class CameraAirPocket {
    private var lastCameraLevel: BlockGetter? = null
    private var lastCameraKey = Long.MIN_VALUE
    private val lastAirComponent = BitSet(4096)
    private var lastCameraExits = 0x3F

    private val localQueue = IntArray(4096)
    private val localVisited = BitSet(4096)
    private val localTested = BitSet(4096)
    private val blockPos = BlockPos.MutableBlockPos()
    private val directions = Direction.entries

    fun invalidate() {
        lastCameraLevel = null
        lastCameraKey = Long.MIN_VALUE
        lastAirComponent.clear()
        lastCameraExits = 0x3F
    }

    fun onSectionPublished(key: Long) {
        if (key == lastCameraKey) {
            invalidate()
        }
    }

    fun rootFor(
        level: BlockGetter,
        camX: Double,
        camY: Double,
        camZ: Double,
        cameraKey: Long,
        domain: LoadedSectionDomain,
    ): ReachRoot {
        val secY = SectionPos.y(cameraKey)
        if (secY > domain.maxWorldSectionY) return ReachRoot.Sky
        if (secY < domain.minWorldSectionY) return ReachRoot.Void
        val exits = computeCameraExits(level, camX, camY, camZ, cameraKey, domain)
        return ReachRoot.Camera(cameraKey, exits)
    }

    fun computeCameraExits(
        level: BlockGetter,
        camX: Double,
        camY: Double,
        camZ: Double,
        cameraKey: Long,
        domain: LoadedSectionDomain,
    ): Int {
        val secX = SectionPos.x(cameraKey)
        val secY = SectionPos.y(cameraKey)
        val secZ = SectionPos.z(cameraKey)
        if (secY < domain.minWorldSectionY || secY > domain.maxWorldSectionY) return 0x3F

        if (level is net.minecraft.world.level.EmptyBlockGetter) {
            lastCameraLevel = level
            lastCameraKey = cameraKey
            lastAirComponent.set(0, 4096)
            lastCameraExits = 0x3F
            return 0x3F
        }

        val localX = Math.floorMod(floor(camX).toInt(), 16)
        val localY = Math.floorMod(floor(camY).toInt(), 16)
        val localZ = Math.floorMod(floor(camZ).toInt(), 16)
        val localCell = localX or (localY shl 4) or (localZ shl 8)

        if (level === lastCameraLevel && cameraKey == lastCameraKey && lastAirComponent.get(localCell)) {
            return lastCameraExits
        }

        val section = if (level is ClientLevel) {
            val chunk = level.chunkSource.getChunkNow(secX, secZ)
                ?: return 0x3F
            val sectionIndex = chunk.getSectionIndexFromSectionY(secY)
            chunk.sections.getOrNull(sectionIndex)
                ?: return 0x3F
        } else null

        if (section != null && section.hasOnlyAir()) {
            lastCameraLevel = level
            lastCameraKey = cameraKey
            lastAirComponent.set(0, 4096)
            lastCameraExits = 0x3F
            return 0x3F
        }

        val originX = secX shl 4
        val originY = secY shl 4
        val originZ = secZ shl 4
        fun isSolid(x: Int, y: Int, z: Int): Boolean {
            if (section != null) return section.getBlockState(x, y, z).isSolidRender
            blockPos.set(originX + x, originY + y, originZ + z)
            return level.getBlockState(blockPos).isSolidRender
        }

        if (isSolid(localX, localY, localZ)) return 0x3F

        localVisited.clear()
        localTested.clear()
        var read = 0
        var write = 1
        localQueue[0] = localCell
        localVisited.set(localCell)
        localTested.set(localCell)
        var exits = 0

        while (read < write) {
            val cell = localQueue[read++]
            val cx = cell and 15
            val cy = (cell ushr 4) and 15
            val cz = (cell ushr 8) and 15

            for (dir in directions) {
                val nx = cx + dir.stepX
                val ny = cy + dir.stepY
                val nz = cz + dir.stepZ
                if (nx !in 0..15 || ny !in 0..15 || nz !in 0..15) {
                    exits = exits or (1 shl dir.ordinal)
                    continue
                }
                val nextCell = nx or (ny shl 4) or (nz shl 8)
                if (localTested.get(nextCell)) continue
                localTested.set(nextCell)
                if (!isSolid(nx, ny, nz)) {
                    localVisited.set(nextCell)
                    localQueue[write++] = nextCell
                }
            }
        }

        lastCameraLevel = level
        lastCameraKey = cameraKey
        lastAirComponent.clear()
        lastAirComponent.or(localVisited)
        lastCameraExits = exits
        return exits
    }
}
