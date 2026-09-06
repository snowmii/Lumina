package me.snowmii.lumina.engine.accel

import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import java.util.ArrayDeque
import java.util.HashMap
import java.util.HashSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import kotlin.math.abs

private const val CAMERA_ENTRY_FACE = -1
private const val UNKNOWN_CONNECTIVITY = -1L
private const val FULL_FACE_CONNECTIVITY = (1L shl 36) - 1L
internal const val ALL_SECTION_FACES = 63
internal const val AIR_SECTION_SIZE = 16
private const val AIR_SECTION_VOLUME = AIR_SECTION_SIZE * AIR_SECTION_SIZE * AIR_SECTION_SIZE

internal fun cameraAirFaceMask(solidCells: ByteArray, startX: Int, startY: Int, startZ: Int): Int {
    require(solidCells.size == AIR_SECTION_VOLUME) { "section solid mask must have 4096 cells" }
    fun index(x: Int, y: Int, z: Int) = x + y * AIR_SECTION_SIZE + z * AIR_SECTION_SIZE * AIR_SECTION_SIZE
    val start = index(startX, startY, startZ)
    if (solidCells[start].toInt() != 0) return ALL_SECTION_FACES

    val visited = BooleanArray(AIR_SECTION_VOLUME)
    val queue = IntArray(AIR_SECTION_VOLUME)
    var read = 0
    var write = 0
    var faces = 0
    visited[start] = true
    queue[write++] = start
    while (read < write) {
        val cell = queue[read++]
        val x = cell % AIR_SECTION_SIZE
        val y = cell / AIR_SECTION_SIZE % AIR_SECTION_SIZE
        val z = cell / (AIR_SECTION_SIZE * AIR_SECTION_SIZE)
        for (direction in Direction.entries) {
            val nx = x + direction.stepX
            val ny = y + direction.stepY
            val nz = z + direction.stepZ
            if (nx !in 0..<AIR_SECTION_SIZE || ny !in 0..<AIR_SECTION_SIZE || nz !in 0..<AIR_SECTION_SIZE) {
                faces = faces or (1 shl direction.ordinal)
                continue
            }
            val neighbor = index(nx, ny, nz)
            if (!visited[neighbor] && solidCells[neighbor].toInt() == 0) {
                visited[neighbor] = true
                queue[write++] = neighbor
            }
        }
    }
    return faces
}

private val DIRECTIONS = Direction.entries.toTypedArray()

internal fun reachableSectionKeys(
    cameraX: Int,
    cameraY: Int,
    cameraZ: Int,
    radius: Int,
    cameraExitMask: Int = ALL_SECTION_FACES,
    connectivity: (Long) -> Long?,
): Set<Long> {
    data class State(val key: Long, val incomingFace: Int)

    val cameraKey = SectionPos.asLong(cameraX, cameraY, cameraZ)
    val diameter = radius * 2 + 1
    val expectedCount = minOf(diameter * diameter * diameter, 65536)
    val reachable = HashSet<Long>(expectedCount)
    val openVisited = HashSet<Long>(expectedCount)
    val faceVisited = HashSet<State>()
    val queue = ArrayDeque<State>(expectedCount)
    val connectivityCache = HashMap<Long, Long>(expectedCount)

    fun facePairs(key: Long): Long? {
        val packed = connectivityCache.getOrPut(key) { connectivity(key) ?: UNKNOWN_CONNECTIVITY }
        return packed.takeUnless { it == UNKNOWN_CONNECTIVITY }
    }

    queue += State(cameraKey, CAMERA_ENTRY_FACE)
    openVisited += cameraKey
    reachable += cameraKey

    while (queue.isNotEmpty()) {
        val state = queue.removeFirst()
        val x = SectionPos.x(state.key)
        val y = SectionPos.y(state.key)
        val z = SectionPos.z(state.key)
        val facePairs = facePairs(state.key)
        for (outgoing in DIRECTIONS) {
            if (state.incomingFace == CAMERA_ENTRY_FACE && state.key == cameraKey &&
                cameraExitMask and (1 shl outgoing.ordinal) == 0
            ) continue
            if (state.incomingFace != CAMERA_ENTRY_FACE && facePairs != null) {
                val bit = state.incomingFace * DIRECTIONS.size + outgoing.ordinal
                if (facePairs and (1L shl bit) == 0L) continue
            }
            val nx = x + outgoing.stepX
            val ny = y + outgoing.stepY
            val nz = z + outgoing.stepZ
            if (
                abs(nx - cameraX) > radius ||
                abs(ny - cameraY) > radius ||
                abs(nz - cameraZ) > radius
            ) continue
            val neighbor = SectionPos.asLong(nx, ny, nz)
            reachable += neighbor
            if (neighbor in openVisited) continue
            val neighborConnectivity = facePairs(neighbor)
            if (neighborConnectivity == null || neighborConnectivity == FULL_FACE_CONNECTIVITY) {
                if (openVisited.add(neighbor)) queue += State(neighbor, CAMERA_ENTRY_FACE)
            } else {
                val next = State(neighbor, outgoing.opposite.ordinal)
                if (faceVisited.add(next)) queue += next
            }
        }
    }
    return reachable
}

internal class ReachabilityCache(private val executor: Executor = ForkJoinPool.commonPool()) {
    private data class Key(val cameraKey: Long, val cameraCell: Int, val radius: Int, val connectivityRevision: Long)
    private data class Result(val key: Key, val reachable: Set<Long>)

    private var current: Result? = null
    private var pending: CompletableFuture<Result>? = null

    /** Returns matching published topology, or null while one worker computation is in flight. */
    @Synchronized
    fun getOrSchedule(
        cameraKey: Long,
        cameraCell: Int,
        radius: Int,
        connectivityRevision: Long,
        compute: () -> Set<Long>,
    ): Set<Long>? {
        val key = Key(cameraKey, cameraCell, radius, connectivityRevision)
        pending?.takeIf(CompletableFuture<Result>::isDone)?.let { completed ->
            runCatching { completed.getNow(null) }.getOrNull()?.let { current = it }
            pending = null
        }
        current?.takeIf { it.key == key }?.let { return it.reachable }
        if (pending == null) {
            pending = CompletableFuture.supplyAsync({ Result(key, compute()) }, executor)
        }
        return null
    }

    @Synchronized
    fun clear() {
        current = null
        pending = null
    }
}
