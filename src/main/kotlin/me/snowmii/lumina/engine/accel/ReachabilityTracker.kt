package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.Long2IntMap
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.level.BlockGetter
import java.util.BitSet

/**
 * Target root for reachability analysis.
 */
internal sealed interface ReachRoot {
    data class Camera(val key: Long, val exits: Int) : ReachRoot
    data object Sky : ReachRoot
    data object Void : ReachRoot
}

/**
 * Immutable result of reachability analysis.
 * Exposes reachable sections and hop distances through zero-overhead dense adapters.
 */
internal class ReachabilityResult(
    val domain: LoadedSectionDomain,
    val root: ReachRoot,
    val inputVersion: Long,
    val visitedFaces: ByteArray,
    val hops: ShortArray,
    val inclusionBits: BitSet,
) {
    val sections: Set<Long> = DenseAirReachabilitySet(domain, inclusionBits)
    val distances: Long2IntMap = DenseAirDistancesMap(domain, inclusionBits, hops)

    fun distance(key: Long): Int = distances.get(key)

    fun visitedFaces(key: Long): Int {
        val x = SectionPos.x(key)
        val y = SectionPos.y(key)
        val z = SectionPos.z(key)
        val idx = domain.indexOf(x, y, z)
        return if (idx >= 0) visitedFaces[idx].toInt() and 0x3F else 0
    }

    fun validFor(target: ReachRoot): Boolean =
        root == target ||
            (target is ReachRoot.Camera && (visitedFaces(target.key) and target.exits) != 0)
}

/**
 * Resumable graph BFS pass.
 * Pack queue state as `(domainIndex shl 6) or newExits`.
 * Connectivity is read once per section per pass via stamped memoization.
 */
internal class ReachabilityPass(
    val domain: LoadedSectionDomain,
    val root: ReachRoot,
    val inputVersion: Long,
    val passId: Int,
    private val queue: IntArray,
    private val queueHops: ShortArray,
    private val memoStamps: IntArray,
    private val memoConn: LongArray,
    private val faces: ByteArray,
    private val hops: ShortArray,
    private val inclusionBits: BitSet,
) {
    private var head = 0
    private var tail = 0
    private var connectivityIndexRef: SectionConnectivityIndex? = null

    private val width = domain.width
    private val height = domain.height
    private val strideX = height
    private val strideZ = width * height

    fun seed(index: SectionConnectivityIndex) {
        connectivityIndexRef = index
        when (root) {
            is ReachRoot.Camera -> {
                val sx = SectionPos.x(root.key)
                val sy = SectionPos.y(root.key)
                val sz = SectionPos.z(root.key)
                val cameraIndex = domain.indexOf(sx, sy, sz)
                if (cameraIndex >= 0) {
                    inclusionBits.set(cameraIndex)
                    hops[cameraIndex] = 0
                    val exits = root.exits and 0x3F
                    faces[cameraIndex] = exits.toByte()

                    for (dir in Direction.entries) {
                        if ((exits and (1 shl dir.ordinal)) == 0) continue
                        val nx = sx + dir.stepX
                        val ny = sy + dir.stepY
                        val nz = sz + dir.stepZ
                        val nextIndex = domain.indexOf(nx, ny, nz)
                        if (nextIndex >= 0) {
                            visit(nextIndex, dir.opposite.ordinal, 1)
                        }
                    }
                }
            }
            is ReachRoot.Sky -> {
                val topLocalY = height - 1
                for (col in 0 until width * width) {
                    if (domain.columnLoaded(col)) {
                        val topIndex = col * height + topLocalY
                        visit(topIndex, entryFace = 1 /* UP */, hop = 1)
                    }
                }
            }
            is ReachRoot.Void -> {
                val bottomLocalY = 0
                for (col in 0 until width * width) {
                    if (domain.columnLoaded(col)) {
                        val bottomIndex = col * height + bottomLocalY
                        visit(bottomIndex, entryFace = 0 /* DOWN */, hop = 1)
                    }
                }
            }
        }
        connectivityIndexRef = null
    }

    private fun visit(nextIndex: Int, entryFace: Int, hop: Int) {
        val alreadyPropagated = faces[nextIndex].toInt() and 0x3F
        if (alreadyPropagated == 0x3F) return

        val hopShort = minOf(hop, 32767).toShort()
        if (!inclusionBits.get(nextIndex)) {
            inclusionBits.set(nextIndex)
            hops[nextIndex] = hopShort
        } else {
            val existing = hops[nextIndex].toInt() and 0xFFFF
            if (hop < existing) {
                hops[nextIndex] = hopShort
            }
        }

        val conn = connectivity(nextIndex)
        val exits = ((conn ushr (entryFace * 6)) and 0x3FL).toInt()
        val newExits = exits and alreadyPropagated.inv()
        if (newExits != 0) {
            faces[nextIndex] = (alreadyPropagated or newExits).toByte()
            queue[tail] = (nextIndex shl 6) or newExits
            queueHops[tail] = hopShort
            tail++
        }
    }

    private fun connectivity(index: Int): Long {
        if (memoStamps[index] == passId) {
            return memoConn[index]
        }
        val conn = connectivityIndexRef!!.connectivity(domain.keyAt(index))
        memoStamps[index] = passId
        memoConn[index] = conn
        return conn
    }

    fun step(index: SectionConnectivityIndex, deadlineNanos: Long, clock: () -> Long): Boolean {
        connectivityIndexRef = index
        var chunk = 0
        while (head < tail) {
            val state = queue[head]
            val hop = queueHops[head].toInt() and 0xFFFF
            head++
            val secIndex = state ushr 6
            val exits = state and 0x3F

            val col = secIndex / height
            val localY = secIndex - col * height
            val localX = col % width
            val localZ = col / width
            val nextHop = minOf(hop + 1, 32767)

            // DOWN (dir 0, opposite UP 1)
            if ((exits and (1 shl 0)) != 0 && localY > 0) {
                val nextIndex = secIndex - 1
                if ((faces[nextIndex].toInt() and 0x3F) != 0x3F) {
                    visit(nextIndex, 1, nextHop)
                }
            }
            // UP (dir 1, opposite DOWN 0)
            if ((exits and (1 shl 1)) != 0 && localY < height - 1) {
                val nextIndex = secIndex + 1
                if ((faces[nextIndex].toInt() and 0x3F) != 0x3F) {
                    visit(nextIndex, 0, nextHop)
                }
            }
            // NORTH (dir 2, opposite SOUTH 3)
            if ((exits and (1 shl 2)) != 0 && localZ > 0) {
                val nextCol = col - width
                if (domain.columnLoaded(nextCol)) {
                    val nextIndex = secIndex - strideZ
                    if ((faces[nextIndex].toInt() and 0x3F) != 0x3F) {
                        visit(nextIndex, 3, nextHop)
                    }
                }
            }
            // SOUTH (dir 3, opposite NORTH 2)
            if ((exits and (1 shl 3)) != 0 && localZ < width - 1) {
                val nextCol = col + width
                if (domain.columnLoaded(nextCol)) {
                    val nextIndex = secIndex + strideZ
                    if ((faces[nextIndex].toInt() and 0x3F) != 0x3F) {
                        visit(nextIndex, 2, nextHop)
                    }
                }
            }
            // WEST (dir 4, opposite EAST 5)
            if ((exits and (1 shl 4)) != 0 && localX > 0) {
                val nextCol = col - 1
                if (domain.columnLoaded(nextCol)) {
                    val nextIndex = secIndex - strideX
                    if ((faces[nextIndex].toInt() and 0x3F) != 0x3F) {
                        visit(nextIndex, 5, nextHop)
                    }
                }
            }
            // EAST (dir 5, opposite WEST 4)
            if ((exits and (1 shl 5)) != 0 && localX < width - 1) {
                val nextCol = col + 1
                if (domain.columnLoaded(nextCol)) {
                    val nextIndex = secIndex + strideX
                    if ((faces[nextIndex].toInt() and 0x3F) != 0x3F) {
                        visit(nextIndex, 4, nextHop)
                    }
                }
            }

            chunk++
            if ((chunk and 63) == 0) {
                if (clock() >= deadlineNanos) {
                    connectivityIndexRef = null
                    return false
                }
            }
        }
        connectivityIndexRef = null
        return true
    }

    fun finish(): ReachabilityResult = ReachabilityResult(
        domain = domain,
        root = root,
        inputVersion = inputVersion,
        visitedFaces = faces,
        hops = hops,
        inclusionBits = inclusionBits,
    )
}

/**
 * Resumable render-thread reachability tracker.
 * Slices BFS traversal to `lumina.reachability.sliceMicros` (default 80 μs) per frame.
 * Preserves result continuity across connected section crossings without recomputing.
 */
internal class ReachabilityTracker(
    private val clock: () -> Long = System::nanoTime,
    private val sliceNanos: Long = (System.getProperty("lumina.reachability.sliceMicros")?.toLongOrNull() ?: 80L) * 1000L,
) {
    internal val pocket = CameraAirPocket()
    internal var latest: ReachabilityResult? = null
        private set
    internal var pass: ReachabilityPass? = null
        private set

    private var scratchCapacity = 0
    private var memoStamps = IntArray(0)
    private var memoConn = LongArray(0)
    private var queue = IntArray(0)
    private var queueHops = ShortArray(0)
    private var passGeneration = 0

    fun invalidateCamera() {
        pocket.invalidate()
    }

    fun onSectionPublished(key: Long) {
        pocket.onSectionPublished(key)
    }

    fun clear() {
        latest = null
        pass = null
        pocket.invalidate()
    }

    private fun nextPassId(): Int {
        passGeneration++
        if (passGeneration == 0) {
            memoStamps.fill(0)
            passGeneration = 1
        }
        return passGeneration
    }

    private fun ensureScratchCapacity(capacity: Int) {
        if (scratchCapacity >= capacity) return
        scratchCapacity = capacity
        memoStamps = IntArray(capacity)
        memoConn = LongArray(capacity)
        queue = IntArray(capacity * 6)
        queueHops = ShortArray(capacity * 6)
    }

    internal fun start(
        domain: LoadedSectionDomain,
        root: ReachRoot,
        inputVersion: Long,
        index: SectionConnectivityIndex,
    ): ReachabilityPass {
        ensureScratchCapacity(domain.capacity)
        val passId = nextPassId()
        val faces = ByteArray(domain.capacity)
        val hops = ShortArray(domain.capacity)
        val inclusionBits = BitSet(domain.capacity)
        val newPass = ReachabilityPass(
            domain = domain,
            root = root,
            inputVersion = inputVersion,
            passId = passId,
            queue = queue,
            queueHops = queueHops,
            memoStamps = memoStamps,
            memoConn = memoConn,
            faces = faces,
            hops = hops,
            inclusionBits = inclusionBits,
        )
        newPass.seed(index)
        return newPass
    }

    fun view(
        level: BlockGetter,
        camX: Double,
        camY: Double,
        camZ: Double,
        cameraKey: Long,
        domain: LoadedSectionDomain,
        index: SectionConnectivityIndex,
    ): ReachabilityResult? {
        val target = pocket.rootFor(level, camX, camY, camZ, cameraKey, domain)
        index.focus(domain)
        val deadline = clock() + sliceNanos
        while (true) {
            val latest = this.latest
            val stale = latest == null || latest.domain !== domain ||
                latest.inputVersion != index.relevantVersion || latest.root != target
            val running = pass
            when {
                running == null && !stale -> break
                running == null -> pass = start(domain, target, index.relevantVersion, index)
                running.domain !== domain -> pass = start(domain, target, index.relevantVersion, index)
                latest?.validFor(target) != true && running.root != target ->
                    pass = start(domain, target, index.relevantVersion, index)
            }
            if (!pass!!.step(index, deadline, clock)) break // budget exhausted; resume next frame
            this.latest = pass!!.finish()
            pass = null // publish even if inputs moved (invariant 2)
            if (clock() >= deadline) break
        }
        return this.latest?.takeIf { it.validFor(target) }
    }
}
