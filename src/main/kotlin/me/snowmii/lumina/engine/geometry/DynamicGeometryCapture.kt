package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.SectionBuildPacket
import me.snowmii.lumina.engine.accel.compensateSmallEmitters
import me.snowmii.lumina.engine.accel.packHwSectionAccel
import me.snowmii.lumina.engine.accel.prepareBlas
import me.snowmii.lumina.engine.material.DynamicRayMaterial
import me.snowmii.lumina.engine.material.DynamicRayTextures
import me.snowmii.lumina.mixin.RenderSetupAccessor
import me.snowmii.lumina.mixin.RenderTypeAccessor
import me.snowmii.lumina.mixin.TextureBindingAccessor
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer
import net.minecraft.client.renderer.feature.ItemFeatureRenderer
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.resources.Identifier
import net.minecraft.world.phys.Vec3
import net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey
import net.minecraft.client.renderer.entity.state.AvatarRenderState
import org.joml.Matrix4f
import org.joml.Matrix4fc
import kotlin.math.floor

/** Posed, camera-relative world submits only. Publication replaces the complete previous frame. */
object DynamicGeometryCapture {
    // Published caps. Objects past the previous frame's cutoff are not captured at all; the rest run to
    // CAPTURE_SCALE times the caps, then the nearest batches are kept, so block entities submitted first
    // cannot crowd out mobs and the player's body near the camera.
    // ponytail: first-come past the capture ceiling; raise CAPTURE_SCALE if crowded scenes still drop nearby objects.
    internal const val MAX_BATCHES = 256
    internal const val MAX_TRIANGLES = 32_768
    private const val CAPTURE_SCALE = 4
    private const val CUTOFF_MARGIN_SQ = 1.5f * 1.5f
    private const val CUTOFF_GROWTH_SQ = 1.25f * 1.25f
    private const val MIN_CUTOFF_SQ = 16f * 16f
    private var active = false
    private var camera = Vec3.ZERO
    private var triangleCount = 0
    private val consumers = ArrayList<DynamicVertexConsumer>()
    private val batches = LinkedHashMap<BatchKey, CaptureBatch>()
    private val builderPool = ArrayDeque<PackedTrianglesBuilder>()
    private val rigidCache = RigidGeometryCache()
    private val rigidPackets = HashMap<Long, SectionBuildPacket>()
    private val occurrences = java.util.IdentityHashMap<Any, Int>()
    private var rigidScope: RigidScope? = null
    /** Squared camera distance past which models and items are skipped; derived from the last trim. */
    private var cutoffSq = Float.POSITIVE_INFINITY
    private var skipObject = false
    // This only skips a repeated map-key lookup after the current primitive's UVs
    // have resolved to the same material and section as the previous static batch.
    private var lastStaticMaterial: DynamicRayMaterial? = null
    private var lastStaticBatch: CaptureBatch? = null
    internal var frame: List<SectionBuildPacket> = emptyList()
        private set

    @JvmStatic fun begin(cameraPosition: Vec3) {
        clearFrame()
        camera = cameraPosition
        occurrences.clear()
        active = LuminaConfig.enabled && LuminaConfig.dynamicGeometryTracing
    }

    @JvmStatic fun clearFrame() {
        active = false
        consumers.clear()
        recycleBatches()
        frame = emptyList()
        triangleCount = 0
        rigidScope = null
    }

    @JvmStatic fun end() {
        active = false
        consumers.clear()
        recycleBatches()
        rigidScope = null
        captureOnly = false
        captureOnlySubmits.clear()
        captureOnlyState = null
        objectEmission = 0
        submitEmission.clear()
    }

    @JvmStatic fun beginModel(source: Any, state: Any?, pose: Matrix4fc) {
        if (DynamicEntityClassifier.isRigidCandidate(state)) beginRigid(source, pose) else {
            endObject()
            skipObject = beyondCutoff(pose)
        }
        avatar = state is AvatarRenderState
    }

    private fun recycleBatches() {
        lastStaticMaterial = null
        lastStaticBatch = null
        for (batch in batches.values) {
            val builder = batch.builder
            // Bound retained CPU storage; an unusually large object must not enlarge
            // all 64 reusable builders permanently. Published packets own copies.
            if (builder.retainedBytes <= 64 * 1024 && builderPool.size < MAX_BATCHES) {
                builder.clear()
                builderPool.addLast(builder)
            }
        }
        batches.clear()
    }

    @JvmStatic fun beginRigid(source: Any, pose: Matrix4fc) {
        finishConsumers()
        rigidScope = null
        skipObject = beyondCutoff(pose)
        if (skipObject || !active || !pose.isFinite || !pose.isAffine || kotlin.math.abs(pose.determinant()) < 1e-8f) return
        val occurrence = occurrences[source] ?: 0
        occurrences[source] = occurrence + 1
        rigidScope = RigidScope(source, occurrence, Matrix4f(pose), Matrix4f(pose).invert())
    }

    @JvmStatic fun endObject() {
        finishConsumers()
        rigidScope = null
        skipObject = false
        captureOnly = false
        avatar = false
        objectEmission = 0
    }

    /** The first-person camera entity's render state, extracted for the ray scene only (never rasterized). */
    @JvmStatic var captureOnlyState: Any? = null
    private var submittingCaptureOnly = false
    private val captureOnlySubmits: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    private var captureOnly = false
    /** A player model, which draws with entityTranslucent; its transparent skin texels are cut out by coverage. */
    private var avatar = false

    @JvmStatic fun submittingCaptureOnly(value: Boolean) { submittingCaptureOnly = value }

    /** Block light level of the item stack being submitted (a held or dropped torch); 0 for none. */
    @JvmField val ITEM_EMISSION: RenderStateDataKey<Int> = RenderStateDataKey.create { "lumina:item_emission" }
    private var submittingEmission = 0
    private val submitEmission = java.util.IdentityHashMap<Any, Int>()
    private var objectEmission = 0

    @JvmStatic fun submittingEmission(level: Int) { submittingEmission = level }

    /** Feature submits created while the capture-only state is submitted. */
    @JvmStatic fun tagSubmit(submit: Any) {
        if (submittingCaptureOnly) captureOnlySubmits.add(submit)
        if (submittingEmission > 0) submitEmission[submit] = submittingEmission
    }

    /** Call after beginModel/beginRigid: applies the submit's tags (capture-only, item emission) to the object. */
    @JvmStatic fun markSubmit(submit: Any) {
        captureOnly = captureOnlySubmits.contains(submit)
        objectEmission = submitEmission[submit] ?: 0
    }

    @JvmStatic fun wrap(renderer: Any, type: RenderType, delegate: VertexConsumer): VertexConsumer {
        val wrapped = wrapCaptured(renderer, type, delegate)
        // Parts the TLAS skips (outlines, translucent layers) of a capture-only body are dropped, as vanilla does.
        return if (captureOnly && wrapped === delegate) newConsumer(delegate, 4, true) { _, _, _, _, _ -> } else wrapped
    }

    private fun wrapCaptured(renderer: Any, type: RenderType, delegate: VertexConsumer): VertexConsumer {
        if (!active || skipObject || type.isOutline || (type.hasBlending() && !captureOnly && !avatar)) return delegate
        if (renderer !is ModelFeatureRenderer && renderer !is ItemFeatureRenderer &&
            renderer !is BlockModelFeatureRenderer && renderer !is MovingBlockFeatureRenderer) return delegate
        val topology = type.primitiveTopology()
        if (topology != PrimitiveTopology.QUADS && topology != PrimitiveTopology.TRIANGLES) return delegate
        val state: Any = (type as RenderTypeAccessor).`lumina$getState`()
        val binding = (state as RenderSetupAccessor).`lumina$getTextures`()["Sampler0"] as? TextureBindingAccessor
            ?: return delegate
        return wrapTexture(delegate, binding.`lumina$getLocation`(), topology == PrimitiveTopology.QUADS)
    }

    @JvmStatic fun wrapTexture(delegate: VertexConsumer, texture: Identifier, quads: Boolean): VertexConsumer {
        if (!active) return delegate
        val scope = rigidScope
        val primitiveSize = if (quads) 4 else 3
        val emit = { positions: FloatArray, uvs: FloatArray, colors: FloatArray, alpha: FloatArray, lights: IntArray ->
            append(texture, positions, uvs, colors, alpha, lights, scope)
        }
        return newConsumer(delegate, primitiveSize, captureOnly, emit)
    }

    private fun newConsumer(delegate: VertexConsumer, primitiveSize: Int, captureOnly: Boolean,
                            emit: (FloatArray, FloatArray, FloatArray, FloatArray, IntArray) -> Unit): VertexConsumer {
        val consumer = if (me.snowmii.lumina.Lumina.sodiumLoaded) {
            me.snowmii.lumina.compat.sodium.SodiumVertexConsumerFactory.create(delegate, primitiveSize, captureOnly, emit)
        } else {
            DynamicVertexConsumer(delegate, primitiveSize, captureOnly, emit)
        }
        return consumer.also(consumers::add)
    }

    @JvmStatic fun wrapParticleTexture(delegate: VertexConsumer, texture: Identifier, translucent: Boolean): VertexConsumer {
        if (!active) return delegate
        val primitiveSize = 4
        val emit = { positions: FloatArray, uvs: FloatArray, colors: FloatArray, alpha: FloatArray, lights: IntArray ->
            appendParticle(texture, positions, uvs, colors, alpha, lights, translucent)
        }
        val consumer = DynamicVertexConsumer(delegate, primitiveSize, emit = emit)
        return consumer.also(consumers::add)
    }

    @JvmStatic fun finishConsumers() {
        consumers.forEach(DynamicVertexConsumer::finish)
        consumers.clear()
    }

    @JvmStatic fun finish() {
        finishConsumers()
        if (!active) return
        val epoch = GeometryStore.epoch()
        val geometry = SectionGeometry.EMPTY
        frame = publishedBatches().mapNotNull { (key, batch) ->
            if (batch.builder.count == 0) return@mapNotNull null
            // Deforming captures still run every frame. Reuse only exact section-local
            // content; the small positional tolerance is exclusive to inverted rigid poses.
            val cached = rigidCache.resolve(key, batch.builder, epoch, positionTolerance = 5e-4f)
            val packed = cached.triangles
            val previous = rigidPackets[cached.key]
            if (previous != null && previous.epoch == epoch && previous.revision == cached.revision) {
                val sameSection = previous.sectionX == batch.x && previous.sectionY == batch.y &&
                    previous.sectionZ == batch.z
                if (sameSection && sameTransform(previous.dynamicTransform, batch.transform)
                ) return@mapNotNull previous
                return@mapNotNull previous.copy(sectionX = batch.x, sectionY = batch.y, sectionZ = batch.z,
                    dynamicTransform = batch.transform)
            }
            val accel = packHwSectionAccel(packed)
            compensateSmallEmitters(accel.vertices, accel.attrs, accel.triangleCount)
            // Dynamic captures are all non-opaque, so packHwSectionAccel preserves primitive order.
            // The otherwise unused tint alpha byte carries average vertex coverage.
            for (i in 0..<packed.count) {
                val tint = i * TriangleRecord.UINTS + TriangleRecord.UINTS - 1
                accel.attrs[tint] = (accel.attrs[tint] and 0x00FFFFFF) or (PackedTriangles.cellIndex(packed.meta[i]) shl 24)
            }
            val prepared = prepareBlas(accel)
            val sizing = BlasSizer.queryDynamicSizing(prepared.triangleCount)
            val textureWords = key.material.texture?.words
            val baseCost = BlasSizer.computeCost(prepared, accel.attrs.size, sizing)
            val textureBytes = textureWords?.size?.toLong()?.times(4) ?: 0L
            val packet = SectionBuildPacket(
                key = cached.key, epoch = epoch, sectionX = batch.x, sectionY = batch.y, sectionZ = batch.z,
                accel = accel, prepared = prepared, sourceRevision = cached.revision.toLong(),
                revision = cached.revision,
                sizing = sizing, cost = baseCost.copy(
                    stagingBytes = baseCost.stagingBytes + textureBytes,
                    metadataBytes = baseCost.metadataBytes + textureBytes,
                ), dynamic = true, textureWords = textureWords, dynamicRigid = !batch.isParticle,
                dynamicTransform = batch.transform,
                particle = batch.isParticle,
                player = key.player,
            )
            rigidPackets[cached.key] = packet
            packet
        }
        val liveRigidKeys = frame.asSequence().filter { it.dynamicRigid }.map { it.key }.toSet()
        rigidPackets.keys.retainAll(liveRigidKeys)
        active = false
    }

    private fun sameTransform(a: FloatArray?, b: FloatArray?, tolerance: Float = 5e-4f): Boolean {
        if (a === b) return true
        if (a == null || b == null || a.size != b.size) return false
        for (i in a.indices) {
            if (kotlin.math.abs(a[i] - b[i]) > tolerance) return false
        }
        return true
    }

    private fun append(texture: Identifier, positions: FloatArray, uvs: FloatArray, colors: FloatArray,
                       alpha: FloatArray, lights: IntArray, scope: RigidScope?) {
        val vertices = positions.size / 3
        val count = if (vertices == 4) 2 else 1
        if (triangleCount + count > MAX_TRIANGLES * CAPTURE_SCALE || positions.any { !it.isFinite() } || uvs.any { !it.isFinite() }) return
        var u = 0f
        var v = 0f
        for (i in 0..<vertices) { u += uvs[i * 2]; v += uvs[i * 2 + 1] }
        u /= vertices
        v /= vertices
        val material = DynamicRayTextures.resolve(texture, u, v) ?: return
        val camSecX = floor(camera.x / 16.0).toInt()
        val camSecY = floor(camera.y / 16.0).toInt()
        val camSecZ = floor(camera.z / 16.0).toInt()
        val x = if (scope == null) camSecX else floor((camera.x + scope.pose.m30()) / 16.0).toInt()
        val y = if (scope == null) camSecY else floor((camera.y + scope.pose.m31()) / 16.0).toInt()
        val z = if (scope == null) camSecZ else floor((camera.z + scope.pose.m32()) / 16.0).toInt()
        val previousBatch = scope?.lastBatch
        val previousStaticBatch = lastStaticBatch
        val batch = when {
            scope == null && previousStaticBatch != null &&
                previousStaticBatch.x == x && previousStaticBatch.y == y && previousStaticBatch.z == z &&
                lastStaticMaterial === material -> previousStaticBatch
            previousBatch != null && scope.lastMaterial === material -> previousBatch
            else -> run {
                val key = if (scope == null) BatchKey(x, y, z, material, player = avatar) else
                    BatchKey(0, 0, 0, material, scope.source, scope.occurrence, player = avatar)
                batches[key] ?: run {
                    if (batches.size >= MAX_BATCHES * CAPTURE_SCALE) return
                    val transform = scope?.pose?.let { pose ->
                        rigidSectionTransform(pose, camera.x, camera.y, camera.z, x, y, z)
                    }
                    val builder = builderPool.removeLastOrNull() ?: PackedTrianglesBuilder(128)
                    CaptureBatch(x, y, z, transform, builder, distanceSq(positions)).also { batches[key] = it }
                }
            }
        }
        if (scope != null) {
            scope.lastMaterial = material
            scope.lastBatch = batch
        } else {
            lastStaticMaterial = material
            lastStaticBatch = batch
        }
        val builder = batch.builder
        scope?.inverse?.let { normalizeRigidPositions(positions, it) }
        for (i in 0..<vertices) {
            if (scope == null) {
                positions[i * 3] += (camera.x - x * 16.0).toFloat()
                positions[i * 3 + 1] += (camera.y - y * 16.0).toFloat()
                positions[i * 3 + 2] += (camera.z - z * 16.0).toFloat()
            }
            uvs[i * 2] = (uvs[i * 2] - material.u0) * material.uScale
            uvs[i * 2 + 1] = (uvs[i * 2 + 1] - material.v0) * material.vScale
        }
        // Block quads (moving, falling and piston blocks) carry their emission in the light's low nibble.
        val emissionLevel = maxOf(lights[0] and 15, objectEmission) / 15f
        val cov0 = ((alpha[0] + alpha[1] + alpha[2]) * 85f).toInt().coerceIn(0, 255)
        if (cov0 >= 26) {
            builder.appendTri(positions, uvs, colors, 0, 1, 2,
                opaque = false, translucent = false, emissionLevel = emissionLevel, cellIndex = cov0, cutout = true)
        }
        if (vertices == 4) {
            val cov1 = ((alpha[2] + alpha[3] + alpha[0]) * 85f).toInt().coerceIn(0, 255)
            if (cov1 >= 26) {
                builder.appendTri(positions, uvs, colors, 2, 3, 0,
                    opaque = false, translucent = false, emissionLevel = emissionLevel, cellIndex = cov1, cutout = true)
            }
        }
        triangleCount += count
    }

    private fun appendParticle(
        texture: Identifier,
        positions: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
        alpha: FloatArray,
        lights: IntArray,
        translucent: Boolean,
    ) {
        val vertices = positions.size / 3
        val count = if (vertices == 4) 2 else 1
        if (triangleCount + count > MAX_TRIANGLES * CAPTURE_SCALE || positions.any { !it.isFinite() } || uvs.any { !it.isFinite() }) return
        var u = 0f
        var v = 0f
        for (i in 0..<vertices) { u += uvs[i * 2]; v += uvs[i * 2 + 1] }
        u /= vertices
        v /= vertices
        val material = DynamicRayTextures.resolve(texture, u, v) ?: return
        val camSecX = floor(camera.x / 16.0).toInt()
        val camSecY = floor(camera.y / 16.0).toInt()
        val camSecZ = floor(camera.z / 16.0).toInt()
        val key = BatchKey(camSecX, camSecY, camSecZ, material, isParticle = true)
        val batch = batches.getOrPut(key) {
            if (batches.size >= MAX_BATCHES * CAPTURE_SCALE) return
            val builder = builderPool.removeLastOrNull() ?: PackedTrianglesBuilder(128)
            CaptureBatch(camSecX, camSecY, camSecZ, transform = null, builder, distanceSq(positions), isParticle = true)
        }
        val builder = batch.builder
        for (i in 0..<vertices) {
            positions[i * 3] += (camera.x - camSecX * 16.0).toFloat()
            positions[i * 3 + 1] += (camera.y - camSecY * 16.0).toFloat()
            positions[i * 3 + 2] += (camera.z - camSecZ * 16.0).toFloat()
            uvs[i * 2] = (uvs[i * 2] - material.u0) * material.uScale
            uvs[i * 2 + 1] = (uvs[i * 2 + 1] - material.v0) * material.vScale
        }
        val emissionLevel = ((lights[0] and 15) / 15f).coerceIn(0f, 1f)
        val minCov = if (translucent) 3 else 26
        val cov0 = ((alpha[0] + alpha[1] + alpha[2]) * 85f).toInt().coerceIn(0, 255)
        if (cov0 >= minCov) {
            builder.appendTri(positions, uvs, colors, 0, 1, 2,
                opaque = false, translucent = false, emissionLevel = emissionLevel, cellIndex = cov0, cutout = true)
        }
        if (vertices == 4) {
            val cov1 = ((alpha[2] + alpha[3] + alpha[0]) * 85f).toInt().coerceIn(0, 255)
            if (cov1 >= minCov) {
                builder.appendTri(positions, uvs, colors, 2, 3, 0,
                    opaque = false, translucent = false, emissionLevel = emissionLevel, cellIndex = cov1, cutout = true)
            }
        }
        triangleCount += count
    }

    internal class BatchKey(val x: Int, val y: Int, val z: Int, val material: DynamicRayMaterial,
                            val source: Any? = null, val occurrence: Int = 0, val isParticle: Boolean = false,
                            val player: Boolean = false) {
        // Sources include lists of quad records. Structural hashing walks every quad for
        // every emitted primitive; renderer identity plus occurrence identifies this object.
        override fun hashCode(): Int {
            var hash = 31 * (31 * x + y) + z
            hash = 31 * hash + System.identityHashCode(material)
            hash = 31 * hash + System.identityHashCode(source)
            hash = 31 * hash + occurrence
            hash = 31 * hash + if (player) 1 else 0
            return 31 * hash + if (isParticle) 1 else 0
        }

        override fun equals(other: Any?): Boolean = other is BatchKey &&
            x == other.x && y == other.y && z == other.z && material === other.material &&
            source === other.source && occurrence == other.occurrence && isParticle == other.isParticle &&
            player == other.player
    }
    /** Camera-relative positions: the first vertex stands for the batch. */
    private fun distanceSq(positions: FloatArray): Float =
        positions[0] * positions[0] + positions[1] * positions[1] + positions[2] * positions[2]

    /** Capture-only bodies are the camera entity, never past the cutoff. Pose translation is camera-relative. */
    private fun beyondCutoff(pose: Matrix4fc): Boolean =
        pose.m30() * pose.m30() + pose.m31() * pose.m31() + pose.m32() * pose.m32() > cutoffSq

    /**
     * All batches when they fit the published caps, else the nearest that do. A trim sets the next frame's
     * cutoff a margin past the farthest kept batch; without one it widens gradually, so the captured set
     * does not alternate between full and cut frames.
     */
    private fun publishedBatches(): Collection<Map.Entry<BatchKey, CaptureBatch>> {
        if (batches.size <= MAX_BATCHES && triangleCount <= MAX_TRIANGLES) {
            cutoffSq *= CUTOFF_GROWTH_SQ
            return batches.entries
        }
        val kept = ArrayList<Map.Entry<BatchKey, CaptureBatch>>(MAX_BATCHES)
        var triangles = 0
        for (entry in batches.entries.sortedBy { it.value.distanceSq }) {
            val count = entry.value.builder.count
            if (triangles + count > MAX_TRIANGLES) continue
            kept += entry
            triangles += count
            if (kept.size == MAX_BATCHES) break
        }
        cutoffSq = maxOf((kept.lastOrNull()?.value?.distanceSq ?: 0f) * CUTOFF_MARGIN_SQ, MIN_CUTOFF_SQ)
        return kept
    }

    private class CaptureBatch(val x: Int, val y: Int, val z: Int, val transform: FloatArray?,
                               val builder: PackedTrianglesBuilder, val distanceSq: Float,
                               val isParticle: Boolean = false)
    private class RigidScope(val source: Any, val occurrence: Int, val pose: Matrix4f, val inverse: Matrix4f) {
        var lastMaterial: DynamicRayMaterial? = null
        var lastBatch: CaptureBatch? = null
    }
}

/** Tee below UV wrappers; fluent setters stay on this consumer and the last vertex is explicitly flushed. */
internal open class DynamicVertexConsumer(
    val delegate: VertexConsumer,
    val primitiveSize: Int,
    captureOnly: Boolean = false,
    val emit: (FloatArray, FloatArray, FloatArray, FloatArray, IntArray) -> Unit,
) : VertexConsumer {
    /** Null for capture-only objects, which reach the TLAS but not the raster target. */
    protected val sink: VertexConsumer? = if (captureOnly) null else delegate
    protected val positions = FloatArray(primitiveSize * 3)
    protected val uvs = FloatArray(primitiveSize * 2)
    protected val colors = FloatArray(primitiveSize * 3)
    protected val alpha = FloatArray(primitiveSize)
    protected val lights = IntArray(primitiveSize)
    protected var vertex = -1

    override fun addVertex(x: Float, y: Float, z: Float, color: Int, u: Float, v: Float,
                           overlayCoords: Int, lightCoords: Int, nx: Float, ny: Float, nz: Float) {
        flushPrimitive()
        vertex++
        val positionOffset = vertex * 3
        positions[positionOffset] = x
        positions[positionOffset + 1] = y
        positions[positionOffset + 2] = z
        uvs[vertex * 2] = u
        uvs[vertex * 2 + 1] = v
        colors[positionOffset] = ((color ushr 16) and 255) / 255f
        colors[positionOffset + 1] = ((color ushr 8) and 255) / 255f
        colors[positionOffset + 2] = (color and 255) / 255f
        alpha[vertex] = (color ushr 24) / 255f
        lights[vertex] = lightCoords
        // Preserve the delegate's bulk path instead of replaying all fluent setters.
        sink?.addVertex(x, y, z, color, u, v, overlayCoords, lightCoords, nx, ny, nz)
    }

    override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer {
        flushPrimitive()
        vertex++
        positions[vertex * 3] = x
        positions[vertex * 3 + 1] = y
        positions[vertex * 3 + 2] = z
        uvs[vertex * 2] = 0f
        uvs[vertex * 2 + 1] = 0f
        for (i in 0..2) colors[vertex * 3 + i] = 1f
        alpha[vertex] = 1f
        lights[vertex] = 0
        sink?.addVertex(x, y, z)
        return this
    }

    protected fun flushPrimitive() {
        if (vertex != primitiveSize - 1) return
        emit(positions, uvs, colors, alpha, lights)
        vertex = -1
    }

    open fun finish() {
        flushPrimitive()
        vertex = -1
    }

    override fun setColor(r: Int, g: Int, b: Int, a: Int): VertexConsumer {
        if (vertex >= 0) {
            colors[vertex * 3] = r / 255f
            colors[vertex * 3 + 1] = g / 255f
            colors[vertex * 3 + 2] = b / 255f
            alpha[vertex] = a / 255f
        }
        sink?.setColor(r, g, b, a)
        return this
    }
    override fun setColor(color: Int): VertexConsumer =
        setColor((color ushr 16) and 255, (color ushr 8) and 255, color and 255, color ushr 24)
    override fun setUv(u: Float, v: Float): VertexConsumer {
        if (vertex >= 0) { uvs[vertex * 2] = u; uvs[vertex * 2 + 1] = v }
        sink?.setUv(u, v)
        return this
    }
    override fun setUv1(u: Int, v: Int): VertexConsumer { sink?.setUv1(u, v); return this }
    override fun setUv2(u: Int, v: Int): VertexConsumer {
        if (vertex >= 0) { lights[vertex] = (u and 0xFFFF) or ((v and 0xFFFF) shl 16) }
        sink?.setUv2(u, v)
        return this
    }
    override fun setLight(light: Int): VertexConsumer {
        if (vertex >= 0) { lights[vertex] = light }
        sink?.setLight(light)
        return this
    }
    override fun setUv3(u: Float, v: Float): VertexConsumer { sink?.setUv3(u, v); return this }
    override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer { sink?.setNormal(x, y, z); return this }
    override fun setLineWidth(width: Float): VertexConsumer { sink?.setLineWidth(width); return this }
}
