package ca.saboor.discs.screen.companion;

import java.nio.ByteBuffer;
import java.util.*;
import org.jcodec.codecs.h264.H264Encoder;
import org.jcodec.common.model.Picture;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class H264VideoDecoderTest {
    private List<FrameAssembler.Frame> frames() throws Exception {
        byte[] bytes;
        try (var input = getClass().getResourceAsStream("/baseline-64x48.h264")) { bytes = input.readAllBytes(); }
        var starts = new ArrayList<Integer>();
        for (int i = 0; i + 4 < bytes.length; i++)
            if (bytes[i] == 0 && bytes[i+1] == 0 && bytes[i+2] == 0 && bytes[i+3] == 1 && (bytes[i+4] & 31) == 9) starts.add(i);
        starts.add(bytes.length);
        var result = new ArrayList<FrameAssembler.Frame>();
        for (int n = 0; n + 1 < starts.size(); n++) {
            byte[] unit = Arrays.copyOfRange(bytes, starts.get(n), starts.get(n+1));
            result.add(new FrameAssembler.Frame(10, 1, 1, new int[]{10}, unit, 1, 64, 48, 1, n, n % 10 == 0, null));
        }
        return result;
    }
    @Test void decodesBaselineKeyframesAndDependentFrames() throws Exception {
        var decoder = new H264VideoDecoder();
        byte[] reference;
        try (var input = getClass().getResourceAsStream("/baseline-first.rgb")) { reference = input.readAllBytes(); }
        int count = 0;
        for (var frame : frames()) {
            var image = decoder.decode(frame);
            assertNotNull(image, "frame " + frame.number());
            assertEquals(64, image.width()); assertEquals(48, image.height());
            assertEquals(64 * 48, image.pixels().length);
            if (count == 0) {
                long error = 0;
                for (int i = 0; i < image.pixels().length; i++) for (int c = 0; c < 3; c++)
                    error += Math.abs(((image.pixels()[i] >> (16 - c * 8)) & 255) - (reference[i * 3 + c] & 255));
                assertTrue(error / (double) reference.length < 8.0, "RGB output differs from FFmpeg: " + error / (double) reference.length);
            }
            count++;
        }
        assertEquals(20, count);
    }
    @Test void laterKeyframesDoNotOverwritePixelsWaitingForUpload() throws Exception {
        var decoder = new H264VideoDecoder();
        var encoded = frames();
        var first = decoder.decode(encoded.get(0));
        assertNotNull(first);
        var original = first.pixels().clone();
        var next = decoder.decode(encoded.get(10));
        assertNotNull(next);
        assertNotNull(decoder.decode(encoded.get(11)));
        assertNotSame(first.pixels(), next.pixels());
        assertArrayEquals(original, first.pixels());
        assertArrayEquals(new H264VideoDecoder().decode(frames().get(10)).pixels(), next.pixels());
    }

    @Test void scratchPicturesFollowPaddedDimensionsAcrossStreamChanges() {
        var decoder = new H264VideoDecoder();
        int stream = 0;
        for (var size : new int[][] {{96, 64}, {94, 62}, {80, 64}, {80, 48}, {96, 48}}) {
            int width = size[0], height = size[1];
            var encoder = H264Encoder.createH264Encoder();
            var picture = Picture.create(width, height, encoder.getSupportedColorSpaces()[0]);
            var data = encoder.encodeIDRFrame(picture, ByteBuffer.allocate(encoder.estimateBufferSize(picture)));
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            var image = decoder.decode(new FrameAssembler.Frame(10, 1, 1, new int[]{10}, bytes,
                    1, width, height, ++stream, 0, true, null));
            assertNotNull(image);
            assertEquals(width, image.width());
            assertEquals(height, image.height());
            assertEquals(width * height, image.pixels().length);
        }
    }

    @Test void gapAndLateJoinWaitForNextKeyframe() throws Exception {
        var frames = frames(); var decoder = new H264VideoDecoder();
        assertNull(decoder.decode(frames.get(1)));
        assertNotNull(decoder.decode(frames.get(0)));
        assertNull(decoder.decode(frames.get(2)));
        assertNull(decoder.decode(frames.get(3)));
        assertNotNull(decoder.decode(frames.get(10)));
        assertNotNull(decoder.decode(frames.get(11)));
    }
    @Test void queueOverflowDropsDependenciesUntilAKeyframe() throws Exception {
        var frames = frames(); var decoder = new H264VideoDecoder();
        for (int n = 0; n < 8; n++) decoder.offer(frames.get(n));
        assertNull(decoder.poll());
        decoder.offer(frames.get(10)); decoder.offer(frames.get(11));
        assertEquals(10, decoder.poll().number()); assertEquals(11, decoder.poll().number());
        assertNull(decoder.poll());
    }

    @Test void newestIndependentPictureReplacesUndecodedKeyframes() throws Exception {
        var decoder = new H264VideoDecoder();
        var key = frames().getFirst();
        var latest = key;
        for (int number = 0; number < 4; number++) {
            latest = new FrameAssembler.Frame(key.anchor(), key.columns(), key.rows(), key.maps(), key.jpeg(),
                    key.codec(), key.width(), key.height(), key.stream(), number, true, null);
            decoder.offer(latest);
        }
        assertSame(latest, decoder.poll());
        assertFalse(decoder.hasFrames());
        assertNotNull(decoder.decode(latest));
    }

    @Test void keepDependenciesAfterTheMostRecentKeyframe() throws Exception {
        var decoder = new H264VideoDecoder();
        var encoded = frames();
        decoder.offer(encoded.get(0));
        decoder.offer(encoded.get(1));
        decoder.offer(encoded.get(2));
        for (int i = 0; i < 3; i++) {
            var frame = decoder.poll();
            assertSame(encoded.get(i), frame);
            assertNotNull(decoder.decode(frame));
        }
        assertNull(decoder.poll());
    }
}
