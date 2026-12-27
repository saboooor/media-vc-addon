package ca.saboor.discs.screen.companion;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** Render-thread only. Hold early pictures, never hold up the decoder or the audio thread. */
final class PresentationQueue<T> {
    private record Picture<T>(T value, VoicePlayback.Target timing, long received, int bytes) {}
    private static final int BUDGET = 64 * 1024 * 1024;
    private final Map<Integer, ArrayDeque<Picture<T>>> waiting = new HashMap<>();
    private int bytes;
    private long nextLog;
    private int timed, held, fallback, skipped, uploaded;
    private long initialError, finalError;

    T present(int anchor, T incoming, VoicePlayback.Target timing, int size, long now) {
        var queue = waiting.get(anchor);
        if (incoming == null && queue == null) return null;
        if (incoming != null) {
            long lead = timing == null ? Long.MIN_VALUE : timing.remainingMs(now);
            if (lead == Long.MIN_VALUE) {
                clear(anchor);
                if (timing != null) fallback++;
                report(now);
                return incoming;
            }
            if (timing.leadMs(now) == Long.MIN_VALUE) {
                fallback++;
            } else {
                timed++;
                initialError += Math.abs(lead);
            }
            if (queue == null) {
                queue = new ArrayDeque<>();
                waiting.put(anchor, queue);
            } else if (!queue.getLast().timing.sources().equals(timing.sources())
                    || timing.targetMs() < queue.getLast().timing.targetMs()) {
                clear(anchor);
                waiting.put(anchor, queue);
            }
            queue.addLast(new Picture<>(incoming, timing, now, size));
            bytes += size;
            if (lead > 5) held++;
        }
        T result = null;
        long error = Long.MIN_VALUE;
        while (!queue.isEmpty()) {
            var picture = queue.getFirst();
            long lead = picture.timing.remainingMs(now);
            if (lead > 5 && now - picture.received < (picture.timing.buffered() ? 800_000_000L : 250_000_000L)) break;
            bytes -= queue.removeFirst().bytes;
            if (result != null) skipped++;
            result = picture.value;
            error = picture.timing.leadMs(now);
        }
        // Shed intermediate pictures under pressure, retaining the next due picture.
        while (queue.size() > 4 || (bytes > BUDGET && !queue.isEmpty())) {
            var dropped = queue.removeLast();
            bytes -= dropped.bytes;
            if (queue.isEmpty() && result == null) result = dropped.value;
            else skipped++;
        }
        if (queue.isEmpty()) waiting.remove(anchor);
        if (result != null && error != Long.MIN_VALUE) {
            uploaded++;
            finalError += Math.abs(error);
        }
        report(now);
        return result;
    }

    private void report(long now) {
        if (!VoicePlayback.DEBUG) return;
        if (nextLog == 0) nextLog = now + 5_000_000_000L;
        if (now < nextLog || timed + fallback + uploaded == 0) return;
        VoicePlayback.LOG.info("Screen sync: timed={} held={} fallback={} skipped={} uploaded={} mean absolute offset before={} after={}",
                timed, held, fallback, skipped, uploaded,
                timed == 0 ? "n/a" : (initialError / timed) + "ms", uploaded == 0 ? "n/a" : (finalError / uploaded) + "ms");
        nextLog = now + 5_000_000_000L;
        timed = held = fallback = skipped = uploaded = 0;
        initialError = finalError = 0;
    }

    void clear(int anchor) {
        var queue = waiting.remove(anchor);
        if (queue != null) while (!queue.isEmpty()) bytes -= queue.removeFirst().bytes;
    }

    void reset() {
        waiting.clear();
        bytes = timed = held = fallback = skipped = uploaded = 0;
        initialError = finalError = nextLog = 0;
    }
}
