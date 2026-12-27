package ca.saboor.discs.screen.companion;

import net.fabricmc.fabric.api.client.networking.v1.C2SPlayChannelEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

final class VersionNetworking {
    static void register() {
        PayloadTypeRegistry.playS2C().register(ScreenPayload.FRAME, ScreenPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ScreenMetadataPayload.TYPE, ScreenMetadataPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ClearPayload.TYPE, ClearPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(HelloPayload.TYPE, HelloPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ClockPayload.TYPE, ClockPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(ClockPayload.TYPE, ClockPayload.CODEC);
        C2SPlayChannelEvents.REGISTER.register((handler, sender, client, channels) -> ScreensClient.channelsRegistered(channels));
    }
}
