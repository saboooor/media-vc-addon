package ca.saboor.discs.screen.companion;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

public class ScreensClient extends ScreenPlayback {
    public record Texture(Identifier id, NativeImage pixels, TextureResources image,
                          int columns, int rows, int[] maps) implements AutoCloseable {
        static Texture create(Identifier id, NativeImage pixels, int columns, int rows, int[] maps) {
            var resources = TextureResources.from2dImage(id::toString, pixels);
            try {
                Minecraft.getInstance().getTextureManager().registerProvider(id, new ExternalTextureProvider(resources));
                return new Texture(id, pixels, resources, columns, rows, maps);
            } catch (RuntimeException | Error failure) {
                resources.close();
                throw failure;
            }
        }

        void upload() {
            pixels.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(), image.texture());
        }

        public void submit(MapRenderer renderer, PoseStack pose, SubmitNodeCollector collector) {
            var map = new MapRenderState();
            map.texture = id;
            renderer.submit(map, pose, collector, true, 0xF000F0);
        }

        @Override public void close() {
            // External providers leave both the GPU texture and the native pixels with the owner.
            try (pixels) {
                try {
                    Minecraft.getInstance().getTextureManager().release(id);
                } finally {
                    image.close();
                }
            }
        }
    }
}
