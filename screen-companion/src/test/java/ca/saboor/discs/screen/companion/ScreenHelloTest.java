package ca.saboor.discs.screen.companion;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ScreenHelloTest {
    @Test void checksImmediatelyAndKeepsThePluginReloadInterval() {
        assertTrue(ScreensClient.helloDue());
        ScreensClient.channelsRegistered(List.of(ScreenPayload.FRAME.id()));
        for (int tick = 1; tick < 100; tick++) assertFalse(ScreensClient.helloDue());
        assertTrue(ScreensClient.helloDue());

        var hello = HelloPayload.TYPE.id();
        ScreensClient.channelsRegistered(List.of(ScreenPayload.FRAME.id(), hello));
        ScreensClient.channelsRegistered(List.of(hello));
        assertTrue(ScreensClient.helloDue());
        assertFalse(ScreensClient.helloDue());
    }
}
