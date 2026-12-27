package ca.saboor.discs.screen

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MapFrameLayoutTest {
    @Test fun `large limited walls retain only content and partially covered tiles`() {
        val layout = MapFrameLayout(16, 9, 32, 32, CompanionResolution.MapSizeLimit(8, 5))
        assertEquals(1024, layout.width)
        assertEquals(768, layout.height)
        assertFalse(layout.contains(11, 13))
        assertTrue(layout.contains(12, 13))
        assertTrue(layout.contains(19, 18))
        assertFalse(layout.contains(19, 19))
        val scaler = RgbFrameScaler()
        val frame = layout.scale(ByteArray(16 * 9 * 3) { 1 }, scaler)
        assertEquals(0, frame.first().toInt())
        assertEquals(1, frame[96 * 1024 * 3].toInt())
        assertEquals(0, frame.last().toInt())
        val next = layout.scale(ByteArray(16 * 9 * 3) { 2 }, scaler)
        assertSame(frame, next)
        assertEquals(2, next[96 * 1024 * 3].toInt())
        assertEquals(0, next.last().toInt())
    }

    @Test fun `unlimited walls and aligned content avoid the padding copy`() {
        val source = ByteArray(256 * 128 * 3)
        for (layout in listOf(MapFrameLayout(256, 128, 2, 1, null),
            MapFrameLayout(256, 128, 4, 3, CompanionResolution.MapSizeLimit(2, 1)))) {
            assertSame(source, layout.scale(source, RgbFrameScaler()))
        }
    }
}
