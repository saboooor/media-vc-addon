package ca.saboor.discs.screen.companion;

import java.util.LinkedHashMap;
import java.util.function.IntConsumer;

/** Only evict quiet streams. Cycling a ninth active stream through all decoders is expensive. */
final class ScreenSlots {
    private static final long QUIET_NS = 3_000_000_000L; // Allow the two-second JPEG refresh.
    private final int limit;
    private final LinkedHashMap<Integer, Long> arrivals = new LinkedHashMap<>(16, .75f, true);

    ScreenSlots(int limit) { this.limit = limit; }

    boolean admit(int anchor, long now, IntConsumer retire) {
        if (arrivals.size() >= limit && !arrivals.containsKey(anchor)) {
            var oldest = arrivals.entrySet().iterator().next();
            if (now - oldest.getValue() < QUIET_NS) return false;
            int previous = oldest.getKey();
            arrivals.remove(previous);
            retire.accept(previous);
        }
        arrivals.put(anchor, now);
        return true;
    }

    void remove(int anchor) { arrivals.remove(anchor); }
    void clear() { arrivals.clear(); }
}
