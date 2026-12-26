package ca.saboor.discs.screen

import java.nio.ByteBuffer

/** Protocol 5 offsets count the frame header, which appears only in the first fragment. */
internal object ScreenFramePackets {
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val FRAGMENT_HEADER = 4 * Int.SIZE_BYTES
    private const val FRAME_HEADER = 9 * Int.SIZE_BYTES
    private const val BODY_LIMIT = 32764 - FRAGMENT_HEADER

    inline fun emit(
        anchor: Int, number: Int, columns: Int, rows: Int, codec: Int, width: Int,
        height: Int, stream: Int, frame: Int, keyframe: Boolean, payload: ByteArray,
        send: (ByteArray) -> Unit
    ) {
        val total = FRAME_HEADER + payload.size
        var offset = 0
        var copied = 0
        while (offset < total) {
            val length = minOf(BODY_LIMIT, total - offset)
            val chunk = ByteBuffer.allocate(FRAGMENT_HEADER + length)
                .putInt(anchor).putInt(number).putInt(total).putInt(offset)
            if (offset == 0) {
                chunk.putInt(columns).putInt(rows).putInt(codec).putInt(width).putInt(height)
                    .putInt(stream).putInt(frame).putInt(if (keyframe) 1 else 0).putInt(0)
            }
            val count = chunk.remaining()
            chunk.put(payload, copied, count)
            send(chunk.array())
            copied += count
            offset += length
        }
    }
}
