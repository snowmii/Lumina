package me.snowmii.lumina.session

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.display.ExposureState
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.terrain.TerrainBlockRules
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.SelfMode
import net.minecraft.SharedConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Pose
import net.minecraft.world.level.MoonPhase
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector3fc
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

internal fun effectiveEyeInView(
    baseProjection: Matrix4f,
    renderedProjection: Matrix4f,
    target: Vector3f = Vector3f(),
    scratch: Matrix4f = Matrix4f(),
): Vector3f = scratch.set(baseProjection).invert().mul(renderedProjection).invert().transformPosition(target.set(0f, 0f, 0f))

object LuminaRenderState {
    private class State {
        var buildingForRays = false
        var blockState: BlockState? = null
        var lightEmission = 0
        var quadEmission = 0
    }

    private val state = ThreadLocal.withInitial(::State)
    @Volatile
    private var ownLightThread: Thread? = null

    /** While a thing is captured the world gives it no light, so any light it is still drawn with is its own. */
    @JvmStatic
    fun seesOnlyOwnLight(): Boolean = ownLightThread === Thread.currentThread()

    @JvmStatic
    fun <T> withOwnLightOnly(only: Boolean, action: () -> T): T = runWithOwnLightOnly(only, action)

    @PublishedApi
    internal fun enterOwnLightOnly(only: Boolean): Thread? {
        val before = ownLightThread
        ownLightThread = if (only) Thread.currentThread() else null
        return before
    }

    @PublishedApi
    internal fun exitOwnLightOnly(before: Thread?) {
        ownLightThread = before
    }

    inline fun <T> runWithOwnLightOnly(only: Boolean, action: () -> T): T {
        val before = enterOwnLightOnly(only)
        return try {
            action()
        } finally {
            exitOwnLightOnly(before)
        }
    }

    @JvmStatic
    fun buildingForRays(): Boolean = state.get().buildingForRays
    @JvmStatic
    fun buildingWater(): Boolean = state.get().blockState?.let(TerrainBlockRules::isWater) == true
    @JvmStatic
    fun lightEmission(): Int = state.get().lightEmission
    @JvmStatic
    fun quadEmission(): Int = state.get().quadEmission

    fun <T> buildForRays(build: () -> T): T {
        val current = state.get()
        val prev = current.buildingForRays
        current.buildingForRays = true
        return try {
            build()
        } finally {
            current.buildingForRays = prev
        }
    }

    @JvmStatic
    fun setBlockState(blockState: BlockState) = state.get().let {
        it.blockState = blockState
        it.lightEmission = blockState.lightEmission
        it.quadEmission = it.lightEmission
    }

    @JvmStatic
    fun clearBlockState() = state.get().let {
        it.blockState = null; it.lightEmission = 0; it.quadEmission = 0
    }

    @JvmStatic
    fun setQuad(quad: BakedQuad?) = state.get().let {
        it.quadEmission =
            if (quad == null) it.lightEmission else Emission.blockSpriteEmission(it.blockState, quad.materialInfo().sprite())
    }

    @JvmStatic
    fun clearQuad() = state.get().let { it.quadEmission = it.lightEmission }
}

data class SkylightFrame(val sunDirection: Vector3f, val sunIntensity: Float, val moonIntensity: Float)

object Skylight {
    val NO_SKYLIGHT = SkylightFrame(Vector3f(0f, 1f, 0f), 0f, 0f)
    val SUN_ANGULAR_RADIUS = asin(SUN_RADIUS_KM / EARTH_SUN_DISTANCE_KM).toFloat()
    private val FULL_MOON_SHARE = MOON_GEOMETRIC_ALBEDO * solidAngle(asin(MOON_RADIUS_KM / EARTH_MOON_DISTANCE_KM)) / PI
    private val SUNLIT_GREY_NITS = SUN_ILLUMINANCE_LUX * ExposureState.MIDDLE_GREY / PI

    fun at(sunAngleRadians: Float, moonPhase: MoonPhase): SkylightFrame {
        val az = Math.toRadians(LuminaConfig.sunAzimuthOffsetDegrees)
        val height = cos(sunAngleRadians)
        val horiz = -sin(sunAngleRadians)
        val mult = LuminaConfig.sunIntensityMultiplier.toFloat()
        return SkylightFrame(
            Vector3f((horiz * cos(az)).toFloat(), height, (horiz * sin(az)).toFloat()),
            twilight(height) * mult,
            twilight(-height) * mult * moonLightShare(moonPhase),
        )
    }

    fun moonShare(phase: MoonPhase): Float {
        val alpha = 360.0 * min(phase.index(), MoonPhase.COUNT - phase.index()) / MoonPhase.COUNT
        val mags = PHASE_LINEAR_MAG_PER_DEGREE * alpha + PHASE_QUARTIC_MAG * alpha.pow(4)
        return (FULL_MOON_SHARE * 10.0.pow(-0.4 * mags)).toFloat()
    }

    fun moonLightShare(phase: MoonPhase): Float =
        perceivedShare(moonShare(phase)).pow(1f / (1f - ExposureState.DARK_ADAPTATION_STRENGTH))

    private fun perceivedShare(share: Float) =
        (share * (threshold(SUNLIT_GREY_NITS) / threshold(SUNLIT_GREY_NITS * share)).pow(WARD_EXPONENT)).toFloat()

    private fun threshold(nits: Double) = WARD_THRESHOLD + nits.pow(WARD_ADAPTATION_EXPONENT)
    private fun solidAngle(radius: Double) = 2.0 * PI * (1.0 - cos(radius))
    private fun twilight(height: Float): Float =
        ((height + CIVIL_TWILIGHT_SIN) / CIVIL_TWILIGHT_SIN).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

    private val CIVIL_TWILIGHT_SIN = sin(Math.toRadians(6.0)).toFloat()

    private const val SUN_RADIUS_KM = 696_340.0
    private const val EARTH_SUN_DISTANCE_KM = 149_597_870.7
    private const val MOON_RADIUS_KM = 1_737.4
    private const val EARTH_MOON_DISTANCE_KM = 384_400.0
    private const val MOON_GEOMETRIC_ALBEDO = 0.12
    private const val PHASE_LINEAR_MAG_PER_DEGREE = 0.026
    private const val PHASE_QUARTIC_MAG = 4e-9
    private const val SUN_ILLUMINANCE_LUX = 128_000.0
    private const val WARD_THRESHOLD = 1.219
    private const val WARD_ADAPTATION_EXPONENT = 0.4
    private const val WARD_EXPONENT = 2.5
}

class RainWetness {
    private var value = 0f
    private var lastGameTick = Long.MIN_VALUE

    fun reset() {
        value = 0f; lastGameTick = Long.MIN_VALUE
    }

    fun update(rainLevel: Float, gameTick: Long, wettingSeconds: Float, dryingSeconds: Float): Float {
        val target = rainLevel.coerceIn(0f, 1f)
        val ticks = if (lastGameTick == Long.MIN_VALUE) 0L else (gameTick - lastGameTick).coerceAtLeast(0L)
        lastGameTick = gameTick
        val dt = ticks.toFloat() / SharedConstants.TICKS_PER_SECOND
        value = if (target > value) (value + dt / wettingSeconds.coerceAtLeast(1e-3f)).coerceAtMost(target)
        else (value - dt / dryingSeconds.coerceAtLeast(1e-3f)).coerceAtLeast(target)
        return value
    }
}

object FaceCamera {
    private const val PLAYER_PIXEL = 0.9375f / 16f
    private const val NECK_HEIGHT = 24f * PLAYER_PIXEL
    private const val FACE_DEPTH = (4f + 1f) * PLAYER_PIXEL

    @JvmStatic
    fun applies(entity: Entity): Boolean =
        Lumina.session.skipsWorldRaster() && LuminaConfig.selfMode == SelfMode.FULL && entity === Minecraft.getInstance().player

    @JvmStatic
    fun eye(entity: Entity, headCentreEye: Vec3, forwards: Vector3fc, up: Vector3fc): Vec3 {
        val scale = (entity as? LivingEntity)?.scale ?: 1f
        val eyeAboveNeck = entity.getDimensions(Pose.STANDING).eyeHeight() - NECK_HEIGHT * scale
        val depth = FACE_DEPTH * scale
        return headCentreEye.add(
            (up.x() * eyeAboveNeck + forwards.x() * depth).toDouble(),
            ((up.y() - 1f) * eyeAboveNeck + forwards.y() * depth).toDouble(),
            (up.z() * eyeAboveNeck + forwards.z() * depth).toDouble(),
        )
    }
}
