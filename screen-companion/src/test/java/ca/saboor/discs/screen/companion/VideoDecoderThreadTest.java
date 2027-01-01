package ca.saboor.discs.screen.companion;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.jcodec.codecs.h264.io.model.SliceHeader;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VideoDecoderThreadTest {
    @Test void onlySkipExplicitlyDisabledFilteringOnOurOwnWorker() throws Exception {
        var disabled = new SliceHeader();
        disabled.disableDeblockingFilterIdc = 1;
        var enabled = new SliceHeader();
        var partial = new SliceHeader();
        partial.disableDeblockingFilterIdc = 2;
        var allDisabled = new SliceHeader[]{disabled, disabled};
        assertFalse(VideoDecoderThread.skipDeblocking(allDisabled));
        var checks = new FutureTask<Void>(() -> {
            assertTrue(VideoDecoderThread.skipDeblocking(allDisabled));
            assertFalse(VideoDecoderThread.skipDeblocking(new SliceHeader[]{disabled, enabled}));
            assertFalse(VideoDecoderThread.skipDeblocking(new SliceHeader[]{partial, disabled}));
            assertFalse(VideoDecoderThread.skipDeblocking(new SliceHeader[]{disabled, null}));
            assertFalse(VideoDecoderThread.skipDeblocking(new SliceHeader[0]));
            return null;
        });
        new VideoDecoderThread(checks).start();
        checks.get(5, TimeUnit.SECONDS);
    }
}
