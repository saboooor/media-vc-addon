package ca.saboor.discs.screen.companion;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AdaptiveBufferTest {
    private static final long MS = 1_000_000L;
    private final VoicePlayback.Source voice = new VoicePlayback.Source(UUID.randomUUID());
    private final AdaptiveBuffer buffer = new AdaptiveBuffer();

    @AfterEach void reset() { VoicePlayback.reset(); }

    private void play(long sequence, long now) {
        voice.write(sequence, now);
        voice.queued(1, 0, true, now);
    }

    private FrameAssembler.Frame frame(int number, int margin, int lead) {
        return frameAt(number, 2000 + margin, lead);
    }

    private FrameAssembler.Frame frameAt(int number, long targetMs, int lead) {
        var target = new VoicePlayback.Target(number, targetMs, List.of(voice), lead, 0);
        return new FrameAssembler.Frame(7, 1, 1, new int[]{7}, new byte[32], 1, 64, 48, 1, number, true, target);
    }

    @Test void decodesOpeningPictureBeforeVoiceStartsAndPresentsItOnTime() {
        var opening = frameAt(0, 0, 200);
        assertTrue(buffer.offer(opening, 0));
        assertTrue(buffer.offer(frameAt(1, 42, 200), 0));
        assertSame(opening, buffer.poll(0));
        assertNull(buffer.poll(0));

        var presentation = new PresentationQueue<Integer>();
        assertNull(presentation.present(7, 1, opening.timing(), 100, 40 * MS));
        play(0, 80 * MS);
        assertEquals(1, presentation.present(7, null, null, 0, 80 * MS));
    }

    @Test void keepsBothPicturesWhenABurstArrivesBeforeTheirDeadlines() {
        play(100, 0);
        var earlier = frame(1, 10, 140);
        var later = frame(2, 52, 140);
        assertTrue(buffer.offer(earlier, 0));
        assertTrue(buffer.offer(later, 0));

        assertSame(earlier, buffer.poll(0));
        assertSame(later, buffer.poll(16 * MS));
        assertNull(buffer.poll(32 * MS));
    }

    @Test void drainsStaleFramesUpToTheFirstPictureThatCanStillBeDisplayedOnTime() {
        play(100, 0);
        for (int i = 0; i < 4; i++) assertTrue(buffer.offer(frame(i, -75 + 42 * i, 140), 0));
        assertEquals(2, buffer.poll(0).number());
        assertEquals(3, buffer.poll(16 * MS).number());
    }

    @Test void holdsCompressedPicturesUntilDecodeWindowAndCatchesUp() {
        play(100, 0);
        assertTrue(buffer.offer(frame(1, 320, 200), 0));
        assertTrue(buffer.offer(frame(2, 360, 200), 0));
        assertNull(buffer.poll(0));
        play(113, 260 * MS);
        assertNull(buffer.poll(264 * MS));
        assertEquals(1, buffer.poll(265 * MS).number());
        assertTrue(buffer.offer(frame(3, 400, 200), 260 * MS));
        assertEquals(3, buffer.poll(360 * MS).number());
        assertNull(buffer.poll(361 * MS));
    }

    @Test void fallbackReportsLostAudioAndCanResumeUsingOrdinaryClocks() {
        assertFalse(buffer.offer(frame(1, 20, -1), 0));
        assertNull(buffer.report(7, 2000 * MS));
        assertTrue(buffer.offer(frame(2, 200, 200), 0));
        assertNull(buffer.poll(104 * MS));
        assertEquals(2, buffer.poll(105 * MS).number());
        assertEquals(Integer.MIN_VALUE, ByteBuffer.wrap(buffer.report(7, 2000 * MS)).getInt(5));
        play(100, 2100 * MS);
        assertFalse(buffer.offer(frame(3, 40, -1), 2100 * MS));
        assertEquals(40, ByteBuffer.wrap(buffer.report(7, 4000 * MS)).getInt(5));
    }

    @Test void boundedQueueReportsPressureAndLowerDecileOnlyOncePerWindow() {
        play(100, 0);
        for (int i = 0; i < 50; i++) assertTrue(buffer.offer(frame(i, i * 5 - 35, 200), 0));
        assertEquals(18, buffer.poll(0).number());
        assertNull(buffer.poll(0));
        assertNull(buffer.report(7, 1999 * MS));
        var report = ByteBuffer.wrap(buffer.report(7, 2000 * MS));
        assertEquals(2, report.get());
        assertEquals(7, report.getInt());
        assertEquals(-10, report.getInt());
        assertEquals(1, report.get());
        assertFalse(report.hasRemaining());
        assertNull(buffer.report(7, 4000 * MS));
    }

    @Test void rewindingRemovesFuturePictures() {
        play(100, 0);
        buffer.offer(frame(1, 300, 300), 0);
        buffer.offer(frame(2, 20, 200), 0);
        assertEquals(2, buffer.poll(0).number());
        assertNull(buffer.poll(900 * MS));
    }

    @Test void fourChannelTimingAndInvalidLead() {
        var bytes = ByteBuffer.allocate(84).putInt(7).putInt(3).putLong(2345).putInt(500);
        for (int i = 1; i <= 4; i++) bytes.putLong(0).putLong(i);
        VoicePlayback.receive(bytes.array());
        var target = VoicePlayback.target(7, 3);
        assertEquals(4, target.sources().size());
        assertEquals(500, target.fallbackMs());
        VoicePlayback.receive(bytes.putInt(4, 4).putInt(16, 501).array());
        assertNull(VoicePlayback.target(7, 4));
    }
}
