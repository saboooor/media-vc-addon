package ca.saboor.discs.screen.companion;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** One lifetime per anchor and codec. A retired worker can only publish to its own slot. */
final class ScreenDecoder {
    record Decoded(int[] pixels, int width, int height, int columns, int rows, int[] maps, VoicePlayback.Target timing) {}

    final int codec;
    final AdaptiveBuffer buffer = new AdaptiveBuffer();
    private final H264VideoDecoder video;
    private final AtomicReference<FrameAssembler.Frame> jpeg = new AtomicReference<>();
    private final AtomicReference<Decoded> decoded = new AtomicReference<>();

    ScreenDecoder(int codec) {
        this.codec = codec;
        video = codec == 1 ? new H264VideoDecoder() : null;
    }

    void offer(FrameAssembler.Frame frame) {
        if (video == null) jpeg.set(frame);
        else video.offer(frame);
    }

    boolean hasPending() { return video == null ? jpeg.get() != null : video.hasFrames(); }
    Decoded take() { return decoded.getAndSet(null); }

    /** The shared decoder thread processes one frame per active screen in each pass. */
    boolean decodeNext() {
        var frame = video == null ? jpeg.getAndSet(null) : video.poll();
        if (frame == null) return false;
        if (video != null) {
            var image = video.decode(frame);
            if (image != null) publish(frame, image.pixels(), image.width(), image.height());
        } else {
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(frame.jpeg()))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) return true;
                var reader = readers.next();
                try {
                    reader.setInput(input);
                    int width = reader.getWidth(0), height = reader.getHeight(0);
                    if (!VideoDimensions.valid(width, height)) return true;
                    var image = reader.read(0);
                    publish(frame, image.getRGB(0, 0, width, height, null, 0, width), width, height);
                } finally { reader.dispose(); }
            } catch (IOException | RuntimeException ignored) { /* Keep the last valid texture. */ }
        }
        return true;
    }

    private void publish(FrameAssembler.Frame frame, int[] pixels, int width, int height) {
        decoded.set(new Decoded(pixels, width, height, frame.columns(), frame.rows(), frame.maps(), frame.timing()));
    }
}
