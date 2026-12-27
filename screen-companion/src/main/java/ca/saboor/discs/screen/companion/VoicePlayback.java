package ca.saboor.discs.screen.companion;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Only observe the channel IDs attached to active screens. Never store audio samples. */
final class VoicePlayback {
    static final boolean ENABLED = !Boolean.getBoolean("vcb.screen.disableVoiceSync");
    static final boolean DEBUG = Boolean.getBoolean("vcb.screen.debugSync");
    static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("vcb_screens");
    private static final Map<Integer, Target> screens = new ConcurrentHashMap<>();
    static volatile boolean installed;

    record Target(int frame, long targetMs, List<Source> sources, int fallbackMs, long receivedNs) {
        boolean buffered() { return fallbackMs >= 0; }

        long remainingMs(long now) {
            long lead = leadMs(now);
            if (!buffered() || lead != Long.MIN_VALUE) return lead;
            // Late joins and temporarily inaudible screens still respect the server's advance.
            return Math.max(0, fallbackMs - 40) - (now - receivedNs) / 1_000_000L;
        }

        // Prefer a stable channel order over switching between the two speakers each frame.
        long leadMs(long now) {
            for (var source : sources) {
                var sample = source.playback;
                if (sample == null || now - sample.observedNs > 160_000_000L) continue;
                long lead = targetMs - sample.positionMs - (now - sample.observedNs) / 1_000_000L;
                if (lead >= -2000 && lead <= (buffered() ? 1000 : 250)) return lead;
            }
            return Long.MIN_VALUE;
        }
    }

    private record Sample(long positionMs, long observedNs) {}
    private record Write(long sequence, long timeNs) {}

    static final class Source {
        final UUID id;
        volatile Object device;
        private final ArrayDeque<Write> writes = new ArrayDeque<>();
        private volatile Sample playback;
        private long lastSequence = -1;

        Source(UUID id) { this.id = id; }

        synchronized void write(long sequence, long now) {
            if (sequence < 0 || sequence <= lastSequence) return;
            if (sequence != lastSequence + 1 || writes.size() >= 8) writes.clear();
            lastSequence = sequence;
            writes.addLast(new Write(sequence, now));
        }

        // Called on the voice mod's device thread immediately after a buffer is queued.
        synchronized void queued(int buffers, int sampleOffset, boolean playing, long now) {
            while (!writes.isEmpty() && now - writes.peekFirst().timeNs > 100_000_000L) writes.removeFirst();
            if (writes.isEmpty()) return;
            var write = writes.removeFirst();
            // Startup may enqueue silence before the device actually starts.
            if (!playing || buffers < 1 || buffers > 13 || sampleOffset < 0 || sampleOffset > buffers * 960) return;
            long position = (write.sequence - buffers + 1) * 20 + sampleOffset / 48;
            playback = new Sample(position, now);
        }
    }

    static Source find(UUID id) {
        for (var screen : screens.values()) for (var source : screen.sources)
            if (source.id.equals(id)) return source;
        return null;
    }

    static Source device(Object device) {
        for (var screen : screens.values()) for (var source : screen.sources)
            if (source.device == device) return source;
        return null;
    }

    static void receive(byte[] bytes) {
        boolean buffered = bytes.length % 16 == 4;
        if (!ENABLED || bytes.length < 32 || bytes.length > 84 || (!buffered && bytes.length % 16 != 0)) return;
        var in = ByteBuffer.wrap(bytes);
        int anchor = in.getInt(), frame = in.getInt();
        long target = in.getLong();
        if (anchor < 0 || target < -1000 || target > Long.MAX_VALUE / 2
                || (!screens.containsKey(anchor) && screens.size() >= FrameAssembler.LIMIT)) return;
        int fallback = buffered ? in.getInt() : -1;
        if (buffered && (fallback < 0 || fallback > 500)) return;
        var sources = new ArrayList<Source>(4);
        while (in.hasRemaining()) {
            var id = new UUID(in.getLong(), in.getLong());
            var source = find(id);
            sources.add(source == null ? new Source(id) : source);
        }
        screens.put(anchor, new Target(frame, target, sources, fallback, System.nanoTime()));
    }

    static Target target(int anchor, int frame) {
        var value = screens.get(anchor);
        return value != null && value.frame == frame ? value : null;
    }

    static void clear(int anchor) { screens.remove(anchor); }
    static void reset() { screens.clear(); }
}
