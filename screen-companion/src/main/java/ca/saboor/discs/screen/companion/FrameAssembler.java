package ca.saboor.discs.screen.companion;

import java.nio.ByteBuffer;
import java.util.*;

/** Reassembles bounded, ordered transport fragments into a complete JPEG or H.264 picture. */
final class FrameAssembler {
    record Frame(int anchor, int columns, int rows, int[] maps, byte[] jpeg, int codec, int width, int height, int stream, int number, boolean keyframe, VoicePlayback.Target timing) {}
    private record Metadata(int columns, int rows, int[] maps) {}
    private static final int HEADER = 9 * Integer.BYTES;
    private static final int MAX_BYTES = 4 * 1024 * 1024 + HEADER;
    static final int LIMIT = 8;
    private final Map<Integer, Metadata> screens = new HashMap<>();
    private final LinkedHashMap<Integer, Assembly> assemblies = new LinkedHashMap<>(LIMIT, .75f, true);

    private static final class Assembly {
        final int sequence;
        final byte[] header = new byte[HEADER];
        final byte[] payload;
        int received;

        Assembly(int sequence, int total) {
            this.sequence = sequence;
            payload = new byte[total - HEADER];
        }
    }

    boolean known(int anchor) { return screens.containsKey(anchor); }
    void discardPartial(int anchor) { assemblies.remove(anchor); }

    void clear(int anchor) {
        screens.remove(anchor);
        assemblies.remove(anchor);
    }

    void reset() {
        screens.clear();
        assemblies.clear();
    }

    void metadata(byte[] bytes) {
        if (bytes.length < 16) return;
        var input = ByteBuffer.wrap(bytes);
        int anchor = input.getInt(), columns = input.getInt(), rows = input.getInt(), count = input.getInt();
        if (columns < 1 || rows < 1 || columns > 32 || rows > 32 || count != columns * rows
                || bytes.length != 16 + count * 4) return;
        int[] maps = new int[count];
        Set<Integer> unique = new HashSet<>();
        for (int i = 0; i < count; i++) {
            maps[i] = input.getInt();
            if (maps[i] < 0 || !unique.add(maps[i])) return;
        }
        if (maps[0] != anchor) return;
        screens.put(anchor, new Metadata(columns, rows, maps));
        assemblies.remove(anchor);
    }

    Frame accept(byte[] bytes) {
        if (bytes.length <= 16 || bytes.length > 32764) return null;
        ByteBuffer input = ByteBuffer.wrap(bytes);
        int id = input.getInt(), number = input.getInt(), total = input.getInt(), offset = input.getInt();
        int length = input.remaining();
        Metadata screen = screens.get(id);
        if (screen == null || total <= HEADER || total > MAX_BYTES || offset < 0 || offset > total - length) return null;
        Assembly current;
        if (offset == 0) {
            assemblies.remove(id);
            current = new Assembly(number, total);
            if (length < total) {
                // Keep a bounded set even when the sender abandons an incomplete picture.
                if (assemblies.size() >= LIMIT) assemblies.remove(assemblies.keySet().iterator().next());
                assemblies.put(id, current);
            }
        } else {
            current = assemblies.get(id);
            if (current == null || current.sequence != number || current.payload.length != total - HEADER
                    || current.received != offset) return null;
        }

        // Protocol offsets include the header, even when a fragment splits it.
        if (offset < HEADER) input.get(current.header, offset, Math.min(HEADER - offset, length));
        if (input.hasRemaining()) input.get(current.payload, Math.max(0, offset - HEADER), input.remaining());
        current.received += length;
        if (current.received < total) return null;
        assemblies.remove(id);
        ByteBuffer body = ByteBuffer.wrap(current.header);
        int columns = body.getInt(), rows = body.getInt();
        if (columns != screen.columns || rows != screen.rows) return null;
        int codec = body.getInt(), width = body.getInt(), height = body.getInt(), stream = body.getInt(), frameNumber = body.getInt(), key = body.getInt(), reserved = body.getInt();
        if (codec < 0 || codec > 1 || frameNumber < 0 || key < 0 || key > 1 || reserved != 0) return null;
        if (codec == 1 && !VideoDimensions.valid(width, height)) return null;
        return new Frame(id, columns, rows, screen.maps, current.payload, codec, width, height,
                stream, frameNumber, key == 1, VoicePlayback.target(id, number));
    }
}
