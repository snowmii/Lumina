package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.Screenshot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

@Mixin(Screenshot.class)
public abstract class ScreenshotHdrMixin {
    @Inject(
        method = "takeScreenshot(Lcom/mojang/blaze3d/pipeline/RenderTarget;ILjava/util/function/Consumer;)V",
        at = @At("HEAD"),
        cancellable = true
    )
    private static void lumina$takeRgba16fScreenshot(
        RenderTarget target,
        int downscale,
        Consumer<NativeImage> callback,
        CallbackInfo ci
    ) {
        GpuTexture color = target.getColorTexture();
        if (color == null || color.getFormat() != GpuFormat.RGBA16_FLOAT) return;

        int width = target.width;
        int height = target.height;
        if (width % downscale != 0 || height % downscale != 0) {
            throw new IllegalArgumentException("Image size is not divisible by downscale factor");
        }
        GpuBuffer staging = RenderSystem.getDevice().createBuffer(
            () -> "Lumina HDR screenshot buffer",
            GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ,
            (long) width * height * color.getFormat().blockSize()
        );
        RenderSystem.getDevice().createCommandEncoder().copyTextureToBuffer(color, staging, 0L, () -> {
            try (GpuBufferSlice.MappedView view = staging.map(true, false)) {
                ByteBuffer data = view.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
                int outWidth = width / downscale;
                int outHeight = height / downscale;
                NativeImage image = new NativeImage(outWidth, outHeight, false);
                float invSamples = 1.0f / (downscale * downscale);
                for (int y = 0; y < outHeight; y++) {
                    for (int x = 0; x < outWidth; x++) {
                        float r = 0f;
                        float g = 0f;
                        float b = 0f;
                        for (int dy = 0; dy < downscale; dy++) {
                            for (int dx = 0; dx < downscale; dx++) {
                                int offset = ((y * downscale + dy) * width + (x * downscale + dx)) * 8;
                                r += lumina$clamp01(Float.float16ToFloat(data.getShort(offset)));
                                g += lumina$clamp01(Float.float16ToFloat(data.getShort(offset + 2)));
                                b += lumina$clamp01(Float.float16ToFloat(data.getShort(offset + 4)));
                            }
                        }
                        int rb = Math.round(r * invSamples * 255f);
                        int gb = Math.round(g * invSamples * 255f);
                        int bb = Math.round(b * invSamples * 255f);
                        image.setPixelABGR(x, outHeight - y - 1, 0xFF000000 | (bb << 16) | (gb << 8) | rb);
                    }
                }
                callback.accept(image);
            } finally {
                staging.close();
            }
        }, 0);
        ci.cancel();
    }

    @Unique
    private static float lumina$clamp01(float v) {
        if (!Float.isFinite(v) || v <= 0f) return 0f;
        return Math.min(v, 1f);
    }
}
