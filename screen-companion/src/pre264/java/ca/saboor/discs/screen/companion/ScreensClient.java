package ca.saboor.discs.screen.companion;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

public class ScreensClient extends ScreenPlayback {
    public record Texture(Identifier id, DynamicTexture image, int columns, int rows, int[] maps) implements AutoCloseable {
        static Texture create(Identifier id, NativeImage pixels, int columns, int rows, int[] maps) {
            var image = new DynamicTexture(id::toString, pixels);
            try {
                Minecraft.getInstance().getTextureManager().register(id, image);
                return new Texture(id, image, columns, rows, maps);
            } catch (RuntimeException | Error failure) {
                image.close();
                throw failure;
            }
        }

        NativeImage pixels() { return image.getPixels(); }
        void upload() { image.upload(); }

        public void submit(MapRenderer renderer, PoseStack pose, SubmitNodeCollector collector) {
            var map = new MapRenderState();
            map.texture = id;
            renderer.render(map, pose, collector, true, 0xF000F0);
        }

        @Override public void close() {
            Minecraft.getInstance().getTextureManager().release(id);
        }
    }
}
