package ca.saboor.discs.screen.companion;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/** Client-thread queue for complete, independently decodable pictures. */
final class AdaptiveBuffer {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_FRAMES = 32;
    private static final long INTERVAL = 2_000_000_000L;
    private final ArrayDeque<FrameAssembler.Frame> frames = new ArrayDeque<>();
    private final int[] margins = new int[128];
    private int bytes, samples, count, pressure, decoded, late;
    private long deadline;
    private boolean negotiated;

    /** Called when the last network fragment arrives, before intentional buffering. */
    boolean offer(FrameAssembler.Frame frame, long now) {
        var target = frame.timing();
        if (target == null) {
            clear();
            return false;
        }
        negotiated |= target.buffered();
        if (!negotiated) return false;
        if (deadline == 0) deadline = now + INTERVAL;
        long margin = target.leadMs(now);
        if (margin != Long.MIN_VALUE && samples < margins.length) margins[samples++] = (int) margin;
        count++;
        if (!target.buffered() || !frame.keyframe()) {
            clear();
            return false;
        }
        var previous = frames.peekLast();
        if (previous != null && (!previous.timing().sources().equals(target.sources())
                || previous.timing().targetMs() > target.targetMs() || previous.stream() != frame.stream())) clear();
        while (frames.size() >= MAX_FRAMES || bytes + frame.jpeg().length > MAX_BYTES) {
            bytes -= frames.removeFirst().jpeg().length;
            pressure++;
        }
        frames.addLast(frame);
        bytes += frame.jpeg().length;
        return true;
    }

    FrameAssembler.Frame poll(long now) {
        FrameAssembler.Frame due = null;
        while (!frames.isEmpty()) {
            var first = frames.getFirst();
            // Decode the opening picture immediately to warm the decoder. PresentationQueue
            // still holds it for voice. Keep the rest compressed until close to upload.
            long remaining = first.timing().remainingMs(now);
            if (first.timing().targetMs() != 0 && remaining > 55
                    && now - first.timing().receivedNs() < 800_000_000L) break;
            if (due != null) pressure++;
            due = frames.removeFirst();
            bytes -= due.jpeg().length;
            // A burst can bring two pictures into the decode window at once.
            // Keep the earlier one if it still has time to reach the screen.
            if (remaining > 0) break;
        }
        return due;
    }

    void decoded(VoicePlayback.Target timing, long now) {
        if (timing == null || !timing.buffered()) return;
        long lead = timing.leadMs(now);
        if (lead == Long.MIN_VALUE) return;
        decoded++;
        if (lead < -20) late++;
    }

    byte[] report(int anchor, long now) {
        if (count == 0 || now < deadline) return null;
        Arrays.sort(margins, 0, samples);
        int margin = samples == 0 ? Integer.MIN_VALUE : margins[samples / 10];
        boolean slow = count >= 5 && (pressure * 4 > count || (margin >= 45 && decoded > 0 && late * 4 > decoded));
        if (VoicePlayback.DEBUG) VoicePlayback.LOG.info("Screen {} arrival margin={}ms, samples={}, decoder pressure={}",
                anchor, samples == 0 ? "unknown" : margin, samples, slow);
        count = pressure = samples = late = decoded = 0;
        deadline = now + INTERVAL;
        return ByteBuffer.allocate(10).put((byte)2).putInt(anchor).putInt(margin).put((byte)(slow ? 1 : 0)).array();
    }

    private void clear() { frames.clear(); bytes = 0; }
}
