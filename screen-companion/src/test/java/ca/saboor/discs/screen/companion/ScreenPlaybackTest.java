package ca.saboor.discs.screen.companion;

import com.mojang.blaze3d.platform.NativeImage;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ScreenPlaybackTest {
    @Test void writesOpaqueArgbInRowOrderOnCreationAndReuse() {
        try (var image = new NativeImage(3, 2, false)) {
            ScreenPlayback.writePixels(image, new int[]{0x00ff0000, 0x8000ff00, 0x000000ff, 0, 1, 0x12345678});
            assertEquals(0xffff0000, image.getPixel(0, 0));
            assertEquals(0xff00ff00, image.getPixel(1, 0));
            assertEquals(0xff0000ff, image.getPixel(2, 0));
            assertEquals(0xff000000, image.getPixel(0, 1));
            assertEquals(0xff345678, image.getPixel(2, 1));

            ScreenPlayback.writePixels(image, new int[]{0, 0, 0, 0, 0, 0xffffff});
            assertEquals(0xff000000, image.getPixel(0, 0));
            assertEquals(0xffffffff, image.getPixel(2, 1));
        }
    }
}
