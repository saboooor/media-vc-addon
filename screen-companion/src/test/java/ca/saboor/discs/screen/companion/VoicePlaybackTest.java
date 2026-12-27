package ca.saboor.discs.screen.companion;

import java.nio.ByteBuffer;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VoicePlaybackTest {
    private static final long MS = 1_000_000L;
    private final UUID left = UUID.randomUUID(), right = UUID.randomUUID();
    private final PresentationQueue<Integer> queue = new PresentationQueue<>();

    @AfterEach void reset() { VoicePlayback.reset(); }

    private VoicePlayback.Target target(int frame, long ms) {
        var payload = ByteBuffer.allocate(48).putInt(7).putInt(frame).putLong(ms);
        for (var id : new UUID[]{left, right}) payload.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        VoicePlayback.receive(payload.array());
        return VoicePlayback.target(7, frame);
    }

    private void play(UUID id, long sequence, int queued, int offset, long now) {
        var source = VoicePlayback.find(id);
        source.write(sequence, now);
        source.queued(queued, offset, true, now);
    }

    @Test void lateJoinUsesActualSequenceAndRemainingSamplesOnEitherSpeaker() {
        var timing = target(10, 80_000);
        assertNull(VoicePlayback.target(7, 11));
        assertNull(VoicePlayback.find(UUID.randomUUID()));
        play(right, 4000, 6, 480, 0);
        assertEquals(90, timing.leadMs(0));
        assertNull(queue.present(7, 1, timing, 100, 0));
        assertNull(queue.present(7, null, null, 0, 80 * MS));
        assertEquals(1, queue.present(7, null, null, 0, 90 * MS));
        assertNull(queue.present(7, null, null, 0, 110 * MS));
    }

    @Test void holdsEarlyPicturesAndPicksNewestDueAfterRenderStall() {
        var timing = target(10, 2000);
        play(left, 100, 4, 0, 0);
        assertNull(queue.present(7, 1, timing, 100, 0));
        assertNull(queue.present(7, 2, target(11, 2040), 100, 40 * MS));
        assertNull(queue.present(7, 3, target(12, 2080), 100, 50 * MS));
        assertEquals(2, queue.present(7, null, null, 0, 112 * MS));
        assertEquals(3, queue.present(7, null, null, 0, 140 * MS));
    }

    @Test void missingStoppedOrStaleVoiceNeverFreezesVideo() {
        var timing = target(10, 2000);
        assertEquals(1, queue.present(7, 1, timing, 100, 0));
        var source = VoicePlayback.find(left);
        source.write(99, 0);
        source.queued(4, 0, false, 0);
        assertEquals(2, queue.present(7, 2, timing, 100, 0));
        play(left, 100, 12, 0, 0);
        assertNull(queue.present(7, 3, timing, 100, 0));
        assertEquals(3, queue.present(7, null, null, 0, 170 * MS));
        assertEquals(4, queue.present(7, 4, null, 100, 200 * MS));
    }

    @Test void droppedAudioPacketsAndClearDoNotShiftTheTimeline() {
        var timing = target(10, 2000);
        play(left, 95, 3, 0, 0);
        play(left, 100, 3, 0, 20 * MS);
        assertEquals(40, timing.leadMs(20 * MS));
        assertNull(queue.present(7, 1, timing, 100, 20 * MS));
        VoicePlayback.clear(7);
        queue.clear(7);
        assertNull(VoicePlayback.find(left));
        assertNull(queue.present(7, null, null, 0, 75 * MS));
        assertEquals(2, queue.present(7, 2, target(11, 0), 100, 75 * MS));
    }

    @Test void stalledDecoderDoesNotAddDelayToLateVideo() {
        var timing = target(10, 2000);
        play(left, 110, 3, 0, 0);
        assertEquals(-160, timing.leadMs(0));
        assertEquals(1, queue.present(7, 1, timing, 100, 0));
    }
}
