package ca.saboor.discs.screen.companion;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScreenSlotsTest {
    @Test void staleScreensYieldToNewArrivalsWithoutThrashingActiveScreens() {
        var slots = new ScreenSlots(8);
        var retired = new ArrayList<Integer>();
        for (int id = 1; id <= 8; id++) assertTrue(slots.admit(id, 0, retired::add));
        assertFalse(slots.admit(9, 1000, retired::add));
        slots.admit(1, 3_000_000_000L, retired::add);
        assertTrue(slots.admit(9, 3_000_000_001L, retired::add));
        assertEquals(List.of(2), retired);
        slots.remove(1);
        assertTrue(slots.admit(10, 3_000_000_002L, retired::add));
        assertEquals(List.of(2), retired);
    }
}
