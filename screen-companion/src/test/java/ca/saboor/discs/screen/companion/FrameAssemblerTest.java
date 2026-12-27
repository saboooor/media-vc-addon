package ca.saboor.discs.screen.companion;

import org.junit.jupiter.api.Test;
import java.nio.ByteBuffer;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

class FrameAssemblerTest {
    private static byte[] metadata(int columns, int rows, int... maps) {
        var packet = ByteBuffer.allocate(16 + maps.length * 4);
        packet.putInt(maps[0]).putInt(columns).putInt(rows).putInt(maps.length);
        for (int id : maps) packet.putInt(id);
        return packet.array();
    }

    private static byte[] body(int columns, int rows, byte[] jpeg) {
        ByteBuffer body = ByteBuffer.allocate(36 + jpeg.length);
        body.putInt(columns).putInt(rows);
        for (int i = 0; i < 7; i++) body.putInt(0);
        return body.put(jpeg).array();
    }
    private static byte[] chunk(int sequence, byte[] body, int offset, int length) {
        return ByteBuffer.allocate(16 + length).putInt(10).putInt(sequence).putInt(body.length)
                .putInt(offset).put(body, offset, length).array();
    }

    @Test void reassemblesOneWholeScreenWithoutExposingPartialFrames() {
        var assembler = new FrameAssembler();
        byte[] jpeg = new byte[90000];
        Arrays.fill(jpeg, (byte) 123);
        byte[] body = body(3, 2, jpeg);
        assembler.metadata(metadata(3, 2, 10, 11, 12, 13, 14, 15));
        for (int offset = 0; offset < body.length; offset += 32748) {
            int size = Math.min(32748, body.length - offset);
            byte[] packet = chunk(1, body, offset, size);
            assertTrue(packet.length <= 32764);
            var frame = assembler.accept(packet);
            if (offset + size < body.length) assertNull(frame);
            else {
                assertNotNull(frame);
                assertEquals(3, frame.columns());
                assertEquals(2, frame.rows());
                assertArrayEquals(new int[]{10, 11, 12, 13, 14, 15}, frame.maps());
                assertArrayEquals(jpeg, frame.jpeg());
            }
        }
    }

    @Test void rejectsMissingMixedAndClearedFragments() {
        var assembler = new FrameAssembler();
        byte[] body = body(2, 2, new byte[40000]);
        assembler.metadata(metadata(2, 2, 10, 11, 12, 13));
        assertNull(assembler.accept(chunk(1, body, 20000, body.length - 20000)));
        assertNull(assembler.accept(chunk(1, body, 0, 20000)));
        assertNull(assembler.accept(chunk(2, body, 20000, body.length - 20000)));
        assembler.clear(10);
        assertNull(assembler.accept(chunk(1, body, 20000, body.length - 20000)));
        assertNull(assembler.accept(chunk(2, body, 0, 20000)));
        assertNull(assembler.accept(chunk(2, body, 20000, body.length - 20000)));
        assembler.metadata(metadata(2, 2, 10, 11, 12, 13));
        assertNull(assembler.accept(chunk(2, body, 0, 20000)));
        assertNotNull(assembler.accept(chunk(2, body, 20000, body.length - 20000)));
    }

    @Test void rejectsOversizedBodiesInvalidLayoutsAndDuplicateMaps() {
        var assembler = new FrameAssembler();
        byte[] duplicate = body(2, 1, new byte[]{1});
        for (var invalid : new byte[][]{
                metadata(2, 1, 10, 10), metadata(2, 1, 10, -1), metadata(1, 1, 10, 11),
                ByteBuffer.wrap(metadata(2, 1, 10, 11)).putInt(0, 11).array(),
                ByteBuffer.wrap(metadata(2, 1, 10, 11)).putInt(12, Integer.MAX_VALUE).array()
        }) {
            assembler.metadata(invalid);
            assertNull(assembler.accept(chunk(1, duplicate, 0, duplicate.length)));
        }
        assembler.metadata(metadata(1, 1, 10));
        byte[] invalid = body(1, 1, new byte[]{1});
        ByteBuffer.wrap(invalid).putInt(0, Integer.MAX_VALUE);
        assertNull(assembler.accept(chunk(2, invalid, 0, invalid.length)));
    }

    @Test void aTooLargeFrameCannotReplaceAValidMaximumSizePicture() {
        var assembler = new FrameAssembler();
        assembler.metadata(metadata(1, 1, 10));
        byte[] payload = new byte[4 * 1024 * 1024];
        payload[payload.length - 1] = 42;
        byte[] valid = body(1, 1, payload);
        assertNull(assembler.accept(chunk(2, valid, 0, 1)));
        for (int total : new int[]{36, valid.length + 1, Integer.MAX_VALUE}) {
            byte[] huge = ByteBuffer.allocate(17).putInt(10).putInt(1).putInt(total).putInt(0).put((byte) 0).array();
            assertNull(assembler.accept(huge));
        }
        for (int offset = 1; offset < valid.length; offset += 32748) {
            int length = Math.min(32748, valid.length - offset);
            var frame = assembler.accept(chunk(2, valid, offset, length));
            if (offset + length == valid.length) assertArrayEquals(payload, frame.jpeg());
            else assertNull(frame);
        }
    }

    @Test void resetAndLayoutChangesDiscardPartialFrames() {
        var assembler = new FrameAssembler();
        byte[] body = body(2, 1, new byte[100]);
        byte[] start = chunk(1, body, 0, 50);
        byte[] end = chunk(1, body, 50, body.length - 50);
        assembler.metadata(metadata(2, 1, 10, 11));
        assertNull(assembler.accept(start));
        assembler.reset();
        assertNull(assembler.accept(chunk(1, body, 0, body.length)));
        assembler.metadata(metadata(2, 1, 10, 11));
        assertNull(assembler.accept(end));
        assertNull(assembler.accept(start));
        assembler.metadata(metadata(2, 1, 10, 12));
        assertNull(assembler.accept(end));
        assertArrayEquals(new int[]{10, 12}, assembler.accept(chunk(2, body, 0, body.length)).maps());
    }

    @Test void abandonedFragmentsDoNotBlockNewScreens() {
        var assembler = new FrameAssembler();
        byte[] body = body(1, 1, new byte[]{1, 2, 3});
        for (int id = 1; id <= 8; id++) {
            assembler.metadata(metadata(1, 1, id));
            byte[] packet = chunk(1, body, 0, 8);
            ByteBuffer.wrap(packet).putInt(id);
            assertNull(assembler.accept(packet));
        }
        assembler.metadata(metadata(1, 1, 10));
        assertNull(assembler.accept(chunk(1, body, 0, 7)));
        assertNotNull(assembler.accept(chunk(1, body, 7, body.length - 7)));
        byte[] old = chunk(1, body, 8, body.length - 8);
        assertNull(assembler.accept(ByteBuffer.wrap(old).putInt(1).array()));
        assertNotNull(assembler.accept(ByteBuffer.wrap(old).putInt(2).array()));
    }

    @Test void h264HeaderCanSplitAtEveryByteAndPayloadStaysIndependent() {
        var assembler = new FrameAssembler();
        byte[] layout = metadata(1, 1, 10);
        assembler.metadata(layout);
        Arrays.fill(layout, (byte) 0);
        byte[] video = {1, 2, 3, 4, 5};
        byte[] body = body(1, 1, video);
        ByteBuffer.wrap(body).position(8).putInt(1).putInt(1280).putInt(720).putInt(7).putInt(3).putInt(1);
        for (int split = 1; split < body.length; split++) {
            assertNull(assembler.accept(chunk(3, body, 0, split)));
            byte[] end = chunk(3, body, split, body.length - split);
            var frame = assembler.accept(end);
            Arrays.fill(end, (byte) 0);
            assertArrayEquals(video, frame.jpeg());
            assertArrayEquals(new int[]{10}, frame.maps());
            assertEquals(1, frame.codec());
            assertEquals(1280, frame.width());
            assertEquals(720, frame.height());
            assertTrue(frame.keyframe());
            assertEquals(7, frame.stream());
            assertEquals(3, frame.number());
        }
        ByteBuffer.wrap(body).putInt(12, 0);
        assertNull(assembler.accept(chunk(4, body, 0, body.length)));
    }
}
