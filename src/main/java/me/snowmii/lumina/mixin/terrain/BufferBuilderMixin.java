package me.snowmii.lumina.mixin.terrain;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BufferBuilder.class)
public abstract class BufferBuilderMixin implements VertexConsumer {
    @Unique
    private Vector3f lumina$transformedPosition;

    @Shadow
    public abstract VertexConsumer addVertex(float x, float y, float z);

    @Override
    public VertexConsumer addVertex(Matrix4fc matrix, float x, float y, float z) {
        if (lumina$transformedPosition == null) {
            lumina$transformedPosition = new Vector3f();
        }
        Vector3f position = matrix.transformPosition(x, y, z, lumina$transformedPosition);
        return addVertex(position.x, position.y, position.z);
    }
}
