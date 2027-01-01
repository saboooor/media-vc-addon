package ca.saboor.discs.screen.companion;

import org.jcodec.codecs.h264.io.model.SliceHeader;

/** Limit the JCodec filter correction to this companion's own decoder. */
public final class VideoDecoderThread extends Thread {
    VideoDecoderThread(Runnable work) {
        super(work, "vcb-screen-decoder");
        setDaemon(true);
    }

    public static boolean skipDeblocking(SliceHeader[] headers) {
        if (!(Thread.currentThread() instanceof VideoDecoderThread) || headers.length == 0) return false;
        // H.264 idc 1 disables all filtering. Value 2 still filters inside a slice.
        for (var header : headers) {
            if (header == null || header.disableDeblockingFilterIdc != 1) return false;
        }
        return true;
    }
}
