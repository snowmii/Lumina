package me.snowmii.lumina.frame

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.SelfMode
import net.minecraft.client.Minecraft
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Pose
import net.minecraft.world.phys.Vec3
import org.joml.Vector3fc

/**
 * In FULL self mode the camera looks out from the front of the player's face instead of vanilla's
 * head-centre eye, so the traced head and anything worn on it stay behind the camera.
 */
object FaceCamera {
    // AvatarRenderer.scale draws players at 0.9375; one model pixel is 1/16 block.
    private const val PLAYER_PIXEL = 0.9375f / 16f

    // PlayerModel's head is an 8 px cube pivoting at the neck, 24 px above the feet.
    private const val NECK_HEIGHT = 24f * PLAYER_PIXEL

    // Half the head's depth plus LayerDefinitions.OUTER_ARMOR_DEFORMATION (1 px), the deepest head gear:
    // CustomHeadLayer's 1.1875 skull reaches 4.75 px.
    private const val FACE_DEPTH = (4f + 1f) * PLAYER_PIXEL

    @JvmStatic
    fun applies(entity: Entity): Boolean =
        Lumina.skipsWorldRaster() && LuminaConfig.selfMode == SelfMode.FULL && entity === Minecraft.getInstance().player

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
