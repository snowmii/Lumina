package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.engine.render.IndexedDrawCache;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererIndexedDrawMixin {
    @Unique
    private IndexedDrawCache lumina$indexedDrawCache;

    @WrapOperation(
        method = "extractSectionDrawGroups",
        at = @At(value = "NEW", target = "net/minecraft/client/renderer/DynamicGpuData$IndexedDraw")
    )
    private DynamicGpuData.IndexedDraw lumina$reuseIndexedDraw(
        int indexCount,
        int instanceCount,
        int firstIndex,
        int baseVertex,
        int baseInstance,
        Operation<DynamicGpuData.IndexedDraw> original
    ) {
        if (lumina$indexedDrawCache == null) {
            lumina$indexedDrawCache = new IndexedDrawCache();
        }
        DynamicGpuData.IndexedDraw cached = lumina$indexedDrawCache.find(
            indexCount, instanceCount, firstIndex, baseVertex, baseInstance
        );
        if (cached != null) {
            return cached;
        }
        DynamicGpuData.IndexedDraw created = original.call(indexCount, instanceCount, firstIndex, baseVertex, baseInstance);
        return lumina$indexedDrawCache.store(
            indexCount, instanceCount, firstIndex, baseVertex, baseInstance, created
        );
    }
}
