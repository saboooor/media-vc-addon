package ca.saboor.discs.screen.companion;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScreenDecoderTest {
    private FrameAssembler.Frame jpeg(int width) throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, 2, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
        return new FrameAssembler.Frame(10, 1, 1, new int[]{10}, bytes.toByteArray(), 0, 0, 0, 0, 0, true, null);
    }

    @Test void retiredDecoderCannotPublishToReplacementAtSameAnchor() throws Exception {
        var old = new ScreenDecoder(0);
        old.offer(jpeg(4));
        var current = new ScreenDecoder(0);
        current.offer(jpeg(8));
        assertTrue(current.decodeNext());
        assertTrue(old.decodeNext());
        assertEquals(8, current.take().width());
        assertNull(current.take());
        assertFalse(current.hasPending());
    }

    @Test void unprocessedJpegsCoalesceAndCorruptionKeepsLastGoodPicture() throws Exception {
        var stream = new ScreenDecoder(0);
        stream.offer(jpeg(5));
        stream.offer(jpeg(7));
        assertTrue(stream.decodeNext());
        assertFalse(stream.decodeNext());
        stream.offer(new FrameAssembler.Frame(10, 1, 1, new int[]{10}, new byte[]{1}, 0, 0, 0, 0, 0, true, null));
        assertTrue(stream.decodeNext());
        assertEquals(7, stream.take().width());
    }
}
