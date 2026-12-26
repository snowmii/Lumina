package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.WeakHashMap;

@Mixin(ItemStackRenderState.class)
public abstract class ItemStackRenderStateMixin {
    @Unique
    private static final WeakHashMap<Vector3fc[], Vector3fc[]> LUMINA$AABB_EXTENTS = new WeakHashMap<>();

    @ModifyExpressionValue(
        method = "visitExtents",
        at = @At(value = "INVOKE", target = "Ljava/util/function/Supplier;get()Ljava/lang/Object;")
    )
    private Object lumina$useBoxExtentsWhenAxisAligned(Object original, @Local Matrix4f matrix) {
        Vector3fc[] verts = (Vector3fc[]) original;
        if (verts.length <= 2) return original;
        if (matrix.m01() != 0f || matrix.m02() != 0f || matrix.m10() != 0f ||
            matrix.m12() != 0f || matrix.m20() != 0f || matrix.m21() != 0f) {
            return original;
        }
        Vector3fc[] cached = LUMINA$AABB_EXTENTS.get(verts);
        if (cached != null) return cached;
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
        for (Vector3fc v : verts) {
            float x = v.x(), y = v.y(), z = v.z();
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
        }
        cached = new Vector3fc[] { new Vector3f(minX, minY, minZ), new Vector3f(maxX, maxY, maxZ) };
        LUMINA$AABB_EXTENTS.put(verts, cached);
        return cached;
    }
}
